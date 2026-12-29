package dev.dictadolocal.android.core

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Motor local offline Sherpa-ONNX ejecutando NVIDIA Parakeet TDT 0.6B v3 int8 en ARM64.
 * - Carga perezosa (solo cuando el usuario dicta en modo local).
 * - Se descarga automáticamente de RAM tras 2 minutos de inactividad, al apagar pantalla
 *   o cuando Android notifica presión de memoria, siempre fuera del hilo principal.
 */
object SherpaOnnxParakeetEngine {
    internal const val SAMPLE_RATE = 16_000
    internal const val MAX_CHUNK_SAMPLES = 28 * SAMPLE_RATE
    internal const val MIN_CHUNK_SAMPLES = 20 * SAMPLE_RATE
    internal const val MIN_TAIL_SAMPLES = 2 * SAMPLE_RATE
    private const val SPLIT_WINDOW_SAMPLES = 512 // 32 ms @ 16 kHz
    private const val IDLE_UNLOAD_MS = 120_000L // 2 min caliente en reposo

    private val lock = Any()
    private val scheduleLock = Any()
    private val unloadScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dictado-parakeet-gc").apply { isDaemon = true }
    }
    private var pendingUnload: ScheduledFuture<*>? = null
    private val releaseGeneration = AtomicLong(0L)
    private var recognizer: OfflineRecognizer? = null

    private fun cancelScheduledUnload() {
        synchronized(scheduleLock) {
            pendingUnload?.cancel(false)
            pendingUnload = null
        }
    }

    private fun scheduleIdleUnload() {
        synchronized(scheduleLock) {
            pendingUnload?.cancel(false)
            pendingUnload = unloadScheduler.schedule({ release() }, IDLE_UNLOAD_MS, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Pre-carga Parakeet en segundo plano mientras el usuario está hablando para que
     * al pulsar ✓ la transcripción arranque sin espera de carga en frío.
     */
    fun warmup(context: Context) {
        if (!ParakeetModelManager.isInstalled(context)) return
        val gen = releaseGeneration.get()
        try {
            synchronized(lock) {
                if (gen != releaseGeneration.get() || Thread.currentThread().isInterrupted) return
                cancelScheduledUnload()
                getOrCreateRecognizer(context)
                scheduleIdleUnload()
            }
        } catch (_: Throwable) {
            // Si falla el warmup, el error detallado se mostrará al transcribir.
        }
    }

    fun transcribePcmFile(context: Context, pcmFile: File): TranscriptionResult {
        if (!ParakeetModelManager.isInstalled(context)) {
            throw ApiException("Descarga Parakeet v3 int8 en Ajustes", fatal = true)
        }
        val started = System.nanoTime()
        val rawBytes = pcmFile.readBytes()
        val numSamples = rawBytes.size / 2
        if (numSamples == 0) {
            return TranscriptionResult("", ParakeetModelManager.MODEL_ID, 0L)
        }
        val samples = FloatArray(numSamples)
        val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until numSamples) {
            samples[i] = bb.short / 32768f
        }

        val text = try {
            synchronized(lock) {
                cancelScheduledUnload()
                val rec = getOrCreateRecognizer(context)
                val pieces = ArrayList<String>()
                var offset = 0
                while (offset < samples.size) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedException("Transcripción local cancelada")
                    }
                    val end = findAudioChunkSplitIndex(samples, offset)
                    val chunk = if (offset == 0 && end == samples.size) {
                        samples
                    } else {
                        samples.copyOfRange(offset, end)
                    }
                    val stream = rec.createStream()
                    try {
                        stream.acceptWaveform(chunk, SAMPLE_RATE)
                        rec.decode(stream)
                        val part = rec.getResult(stream).text.trim()
                        if (part.isNotEmpty()) pieces.add(part)
                    } finally {
                        stream.release()
                    }
                    offset = end
                }
                scheduleIdleUnload()
                pieces.joinToString(" ").trim()
            }
        } catch (err: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ApiException("Transcripción cancelada", fatal = false)
        } catch (err: OutOfMemoryError) {
            release()
            throw ApiException("Modelo local: memoria insuficiente", fatal = true)
        } catch (err: Throwable) {
            release()
            val raw = err.message.orEmpty()
            val shortReason = when {
                raw.contains("External data path", ignoreCase = true) || raw.contains("does not exist", ignoreCase = true) ->
                    "Modelo local incompleto · vuelve a descargarlo"
                raw.contains("UnsatisfiedLink", ignoreCase = true) ->
                    "Modelo local: librería nativa no cargada"
                raw.isNotBlank() ->
                    "Modelo local: ${raw.lineSequence().first().take(48)}"
                else ->
                    "Fallo del modelo local (${err.javaClass.simpleName})"
            }
            throw ApiException(shortReason, fatal = true)
        }

        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        return TranscriptionResult(
            text = text,
            model = ParakeetModelManager.MODEL_ID,
            elapsedMs = elapsedMs,
        )
    }

    private fun getOrCreateRecognizer(context: Context): OfflineRecognizer {
        recognizer?.let { return it }
        val dir = ParakeetModelManager.modelDir(context)
        val transducer = OfflineTransducerModelConfig(
            encoder = File(dir, "encoder.int8.onnx").absolutePath,
            decoder = File(dir, "decoder.int8.onnx").absolutePath,
            joiner = File(dir, "joiner.int8.onnx").absolutePath,
        )
        val modelConfig = OfflineModelConfig(
            transducer = transducer,
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
            debug = false,
            provider = "cpu",
            modelType = "nemo_transducer",
        )
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 128),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )
        return OfflineRecognizer(assetManager = null, config = config).also {
            recognizer = it
        }
    }

    /**
     * Solicita la liberación en segundo plano sin bloquear el hilo principal e invalida
     * cualquier warmup en vuelo para que no resucite el reconocedor tras onDestroy/remove.
     */
    fun releaseAsync() {
        releaseGeneration.incrementAndGet()
        cancelScheduledUnload()
        unloadScheduler.execute { releaseInternal() }
    }

    fun release() {
        releaseGeneration.incrementAndGet()
        cancelScheduledUnload()
        releaseInternal()
    }

    private fun releaseInternal() {
        synchronized(lock) {
            try {
                recognizer?.release()
            } catch (_: Exception) {
            }
            recognizer = null
        }
    }
}

/**
 * Calcula el punto de corte del siguiente bloque para audios largos (>28 s) buscando
 * la ventana de 32 ms con menor energía entre [20 s, 28 s] para evitar cortar palabras
 * por la mitad o dejar colas diminutas (<2 s) sin contexto suficiente de idioma.
 */
internal fun findAudioChunkSplitIndex(
    samples: FloatArray,
    offset: Int,
    maxChunkSamples: Int = 28 * 16_000,
    minChunkSamples: Int = 20 * 16_000,
    minTailSamples: Int = 2 * 16_000,
    windowSamples: Int = 512,
): Int {
    val remaining = samples.size - offset
    if (remaining <= maxChunkSamples + minTailSamples) {
        return samples.size
    }
    val searchStart = (offset + minChunkSamples).coerceAtMost(samples.size)
    val searchEnd = (offset + maxChunkSamples).coerceAtMost(samples.size - minTailSamples)
    if (searchEnd <= searchStart + windowSamples) {
        return (offset + maxChunkSamples).coerceAtMost(samples.size)
    }
    var bestIdx = searchEnd
    var bestEnergy = Double.POSITIVE_INFINITY
    var pos = searchStart
    while (pos + windowSamples <= searchEnd) {
        var sumSq = 0.0
        for (i in pos until pos + windowSamples) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        if (sumSq < bestEnergy) {
            bestEnergy = sumSq
            bestIdx = pos + windowSamples / 2
        }
        pos += windowSamples
    }
    return bestIdx
}
