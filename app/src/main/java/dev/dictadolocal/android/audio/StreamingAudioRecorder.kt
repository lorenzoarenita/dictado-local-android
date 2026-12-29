package dev.dictadolocal.android.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class RecordingOutcome(
    val file: File?,
    val pcmFile: File?,
    val durationSec: Double,
    val peak: Float,
    val deadMic: Boolean,
    val tooShort: Boolean,
    val cancelled: Boolean,
)

/**
 * Grabador optimizado para latencia mínima y preparado para Sherpa-ONNX:
 * - Captura PCM 16 kHz mono con AudioRecord.
 * - Codifica en streaming al vuelo a M4A (AAC-LC 32 kbps) con MediaCodec + MediaMuxer.
 * - Recorta silencio inicial (con lookback de ~192 ms) y silencio final sobrante.
 * - Alimenta un buffer circular sin allocations para la onda real en Canvas.
 * - Gestiona Audio Focus transitorio (pausa multimedia) y micrófono Bluetooth.
 */
class StreamingAudioRecorder(private val context: Context) {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val AAC_BITRATE = 128_000
        const val MIN_DURATION_SEC = 0.2
        const val MAX_DURATION_SEC = 600.0
        const val DEAD_MIC_SEC = 2.5

        private const val LEVELS_CAPACITY = 96
        private const val VOICE_THRESHOLD = 0.006f
        private const val LOOKBACK_FRAMES = 10      // ~320 ms a 512 samples/frame
        private const val TRAILING_KEEP_SAMPLES = 5_120L // ~320 ms de margen final @ 16 kHz
    }

    private val sessionActive = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val focusLock = Any()

    // Ring buffer lock-free para niveles de envolvente (cero allocations en lectura)
    val levels = FloatArray(LEVELS_CAPACITY)
    @Volatile var levelsWritePos: Int = 0
        private set
    @Volatile var peakLevel: Float = 0f
        private set
    @Volatile var elapsedSec: Double = 0.0
        private set
    @Volatile var deadMicDetected: Boolean = false
        private set

    private var workerThread: Thread? = null
    private var outputFile: File? = null
    private var focusRequest: AudioFocusRequest? = null
    private var usedBtSco = false
    private var usedCommDevice = false

    @Volatile private var finalOutcome: RecordingOutcome? = null

    @SuppressLint("MissingPermission")
    fun start(
        targetFile: File,
        pcmOutFile: File? = null,
        onMaxDurationReached: (() -> Unit)? = null,
        onDeadMic: (() -> Unit)? = null,
        onCaptureError: ((String) -> Unit)? = null,
    ) {
        if (!sessionActive.compareAndSet(false, true)) return
        val prevThread = workerThread
        if (prevThread != null && prevThread.isAlive) {
            try { prevThread.join(500) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (prevThread.isAlive) {
                sessionActive.set(false)
                throw IllegalStateException("El grabador anterior sigue cerrándose")
            }
            workerThread = null
        }
        running.set(true)
        cancelled.set(false)
        finalOutcome = null
        outputFile = targetFile
        levels.fill(0f)
        levelsWritePos = 0
        peakLevel = 0f
        elapsedSec = 0.0
        deadMicDetected = false

        var record: AudioRecord? = null
        try {
            acquireAudioFocusAndBluetooth()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(SAMPLE_RATE / 5)

            record = createAudioRecord(minBuf * 2)
                ?: throw IllegalStateException("No se pudo inicializar el micrófono")

            val activeRecord = record
            val thread = Thread({
                runCaptureLoop(
                    activeRecord,
                    targetFile,
                    pcmOutFile,
                    onMaxDurationReached,
                    onDeadMic,
                    onCaptureError
                )
            }, "dictado-audio-capture").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            workerThread = thread
        } catch (err: Throwable) {
            try { record?.release() } catch (_: Exception) {}
            running.set(false)
            releaseAudioFocusAndBluetooth()
            sessionActive.set(false)
            throw err
        }
    }

    fun stop(cancel: Boolean = false): RecordingOutcome {
        cancelled.set(cancel)
        running.set(false)
        val thread = workerThread
        if (thread != null) {
            try {
                thread.join(2500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (thread.isAlive) {
                thread.interrupt()
                try {
                    thread.join(400)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (!thread.isAlive) {
                workerThread = null
            }
        }
        releaseAudioFocusAndBluetooth()
        sessionActive.set(false)
        return finalOutcome ?: RecordingOutcome(
            file = null,
            pcmFile = null,
            durationSec = elapsedSec,
            peak = peakLevel,
            deadMic = deadMicDetected,
            tooShort = elapsedSec < MIN_DURATION_SEC,
            cancelled = cancel
        )
    }

    fun isRecording(): Boolean = sessionActive.get()

    private fun runCaptureLoop(
        record: AudioRecord,
        targetFile: File,
        pcmOutFile: File?,
        onMaxDurationReached: (() -> Unit)?,
        onDeadMic: (() -> Unit)?,
        onCaptureError: ((String) -> Unit)?,
    ) {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var pcmStream: java.io.BufferedOutputStream? = null
        var muxerStarted = false
        var trackIndex = -1
        var totalSamples = 0L
        var encodedSamples = 0L
        var lastVoiceEncodedSamples = 0L
        var speechStarted = false
        var maxDurationHit = false
        var captureErrorReason: String? = null
        val startNs = System.nanoTime()

        try {
            if (pcmOutFile != null) {
                pcmStream = java.io.BufferedOutputStream(pcmOutFile.outputStream(), 16_384)
            } else {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                }
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
                muxer = MediaMuxer(targetFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            val bufferInfo = MediaCodec.BufferInfo()
            val frameSamples = 512 // 32 ms @ 16 kHz
            val pcmShort = ShortArray(frameSamples)
            val pcmBytes = ByteArray(frameSamples * 2)

            // Lookback para no cortar la primera sílaba al recortar silencio inicial.
            // Una vez iniciada la voz, se conserva el audio continuo sin recortar pausas
            // intermedias (evita cortes bruscos de consonantes y pérdida de contexto acústico).
            val lookback = ArrayDeque<ByteArray>(LOOKBACK_FRAMES + 1)

            record.startRecording()

            fun drainEncoder(endOfStream: Boolean) {
                val enc = codec ?: return
                val mux = muxer ?: return
                val eosDeadlineNs = if (endOfStream) System.nanoTime() + 1_500_000_000L else 0L
                while (true) {
                    if (Thread.currentThread().isInterrupted) return
                    val outIdx = enc.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream || cancelled.get() || System.nanoTime() >= eosDeadlineNs) return
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = mux.addTrack(enc.outputFormat)
                                mux.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = enc.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted
                            ) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                mux.writeSampleData(trackIndex, outBuf, bufferInfo)
                            }
                            val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            enc.releaseOutputBuffer(outIdx, false)
                            if (isEos) return
                        }
                    }
                }
            }

            fun feedPcm(bytes: ByteArray, length: Int) {
                val rawOut = pcmStream
                if (rawOut != null) {
                    rawOut.write(bytes, 0, length)
                    encodedSamples += (length / 2)
                    return
                }
                val enc = codec ?: return
                var offset = 0
                val feedDeadlineNs = System.nanoTime() + 1_000_000_000L
                while (offset < length) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted || System.nanoTime() >= feedDeadlineNs) {
                        return
                    }
                    val inIdx = enc.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = enc.getInputBuffer(inIdx) ?: break
                        inBuf.clear()
                        val chunk = minOf(inBuf.remaining(), length - offset)
                        inBuf.put(bytes, offset, chunk)
                        val ptsUs = (encodedSamples * 1_000_000L) / SAMPLE_RATE
                        enc.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                        encodedSamples += (chunk / 2)
                        offset += chunk
                    }
                    drainEncoder(false)
                }
            }

            while (running.get()) {
                val read = record.read(pcmShort, 0, frameSamples, AudioRecord.READ_BLOCKING)
                if (read < 0) {
                    // Micrófono o auricular Bluetooth desconectado: salir limpio y avisar al servicio
                    captureErrorReason = "Micrófono desconectado"
                    running.set(false)
                    break
                }
                if (read == 0) continue

                totalSamples += read
                elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0

                var sumSq = 0.0
                var framePeak = 0f
                for (i in 0 until read) {
                    val s = pcmShort[i]
                    val norm = s / 32768f
                    val abs = if (norm < 0f) -norm else norm
                    if (abs > framePeak) framePeak = abs
                    sumSq += (norm * norm).toDouble()
                    pcmBytes[i * 2] = (s.toInt() and 0xFF).toByte()
                    pcmBytes[i * 2 + 1] = ((s.toInt() ushr 8) and 0xFF).toByte()
                }
                if (framePeak > peakLevel) peakLevel = framePeak
                val rms = sqrt(sumSq / read).toFloat().coerceIn(0f, 1f)
                val visualEnv = (rms * 5.5f).coerceIn(0f, 1f)
                levels[levelsWritePos % LEVELS_CAPACITY] = visualEnv
                levelsWritePos++

                // Detección de micrófono mudo (ceros exactos > 2.5 s)
                if (elapsedSec > DEAD_MIC_SEC && peakLevel == 0f) {
                    deadMicDetected = true
                    running.set(false)
                    break
                }
                if (elapsedSec >= MAX_DURATION_SEC) {
                    maxDurationHit = true
                    running.set(false)
                    break
                }

                val byteLen = read * 2
                val isVoice = framePeak >= VOICE_THRESHOLD || rms >= VOICE_THRESHOLD * 0.5f

                if (!speechStarted) {
                    if (isVoice) {
                        speechStarted = true
                        while (lookback.isNotEmpty()) {
                            val prev = lookback.removeFirst()
                            feedPcm(prev, prev.size)
                        }
                        feedPcm(pcmBytes, byteLen)
                        lastVoiceEncodedSamples = encodedSamples
                    } else {
                        if (lookback.size >= LOOKBACK_FRAMES) lookback.removeFirst()
                        lookback.addLast(pcmBytes.copyOf(byteLen))
                    }
                } else {
                    feedPcm(pcmBytes, byteLen)
                    if (isVoice) {
                        lastVoiceEncodedSamples = encodedSamples
                    }
                }
            }

            // Al terminar: si habló muy suave sin superar el umbral, enviar el lookback
            if (!cancelled.get() && !deadMicDetected) {
                if (!speechStarted && lookback.isNotEmpty()) {
                    while (lookback.isNotEmpty()) {
                        val prev = lookback.removeFirst()
                        feedPcm(prev, prev.size)
                    }
                }
                // Enviar EOS al encoder con plazo acotado, drenando salidas para liberar buffers de entrada
                val enc = codec
                if (enc != null) {
                    var eosQueued = false
                    val eosQueueDeadlineNs = System.nanoTime() + 500_000_000L
                    while (!eosQueued && !cancelled.get() && !Thread.currentThread().isInterrupted &&
                        System.nanoTime() < eosQueueDeadlineNs
                    ) {
                        val inIdx = enc.dequeueInputBuffer(20_000L)
                        if (inIdx >= 0) {
                            val ptsUs = (encodedSamples * 1_000_000L) / SAMPLE_RATE
                            enc.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        } else {
                            drainEncoder(false)
                        }
                    }
                    if (eosQueued) {
                        drainEncoder(true)
                    } else {
                        drainEncoder(false)
                    }
                }
            }
        } catch (_: Exception) {
            if (!cancelled.get() && !deadMicDetected && captureErrorReason == null) {
                captureErrorReason = "Error al grabar audio"
            }
        } finally {
            running.set(false)
            try { record.stop() } catch (_: Exception) {}
            try { record.release() } catch (_: Exception) {}
            try { pcmStream?.flush(); pcmStream?.close() } catch (_: Exception) {}
            if (pcmOutFile != null && speechStarted && lastVoiceEncodedSamples > 0L && pcmOutFile.exists()) {
                val keepBytes = (lastVoiceEncodedSamples + TRAILING_KEEP_SAMPLES) * 2L
                if (keepBytes in 642L until pcmOutFile.length()) {
                    try {
                        java.io.RandomAccessFile(pcmOutFile, "rw").use { it.setLength(keepBytes) }
                    } catch (_: Exception) {}
                }
            }
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            releaseAudioFocusAndBluetooth()

            val duration = totalSamples.toDouble() / SAMPLE_RATE
            val isCancelled = cancelled.get()
            val hasError = captureErrorReason != null
            val tooShort = duration < MIN_DURATION_SEC
            val validAac = pcmOutFile == null && !isCancelled && !deadMicDetected && !hasError && !tooShort &&
                muxerStarted && targetFile.exists() && targetFile.length() > 256
            val validPcm = pcmOutFile != null && !isCancelled && !deadMicDetected && !hasError && !tooShort &&
                pcmOutFile.exists() && pcmOutFile.length() > 640

            if (!validAac) targetFile.delete()
            if (!validPcm) pcmOutFile?.delete()
            finalOutcome = RecordingOutcome(
                file = if (validAac) targetFile else null,
                pcmFile = if (validPcm) pcmOutFile else null,
                durationSec = duration,
                peak = peakLevel,
                deadMic = deadMicDetected,
                tooShort = tooShort,
                cancelled = isCancelled,
            )
        }

        // Notificar al servicio después de cerrar archivos y liberar hardware/foco
        when {
            cancelled.get() -> Unit
            deadMicDetected -> onDeadMic?.invoke()
            maxDurationHit -> onMaxDurationReached?.invoke()
            captureErrorReason != null -> onCaptureError?.invoke(captureErrorReason)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (source in sources) {
            val candidate = try {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            } catch (_: Exception) {
                null
            }
            if (candidate != null) {
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate
                }
                try { candidate.release() } catch (_: Exception) {}
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun acquireAudioFocusAndBluetooth() {
        synchronized(focusLock) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            focusRequest?.let { prev ->
                try { am.abandonAudioFocusRequest(prev) } catch (_: Exception) {}
                focusRequest = null
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .build()
            focusRequest = req
            try {
                am.requestAudioFocus(req)
            } catch (_: Exception) {}

            // Rutear micrófono Bluetooth si hay auriculares conectados
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val btDevice = am.availableCommunicationDevices.firstOrNull { dev ->
                        dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    }
                    if (btDevice != null && am.setCommunicationDevice(btDevice)) {
                        usedCommDevice = true
                    }
                } else if (am.isBluetoothScoAvailableOffCall) {
                    val hasBt = am.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    }
                    if (hasBt) {
                        am.startBluetoothSco()
                        am.isBluetoothScoOn = true
                        usedBtSco = true
                    }
                }
            } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseAudioFocusAndBluetooth() {
        synchronized(focusLock) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            try {
                if (usedCommDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    am.clearCommunicationDevice()
                    usedCommDevice = false
                }
                if (usedBtSco) {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                    usedBtSco = false
                }
            } catch (_: Exception) {}
            focusRequest?.let { req ->
                try {
                    am.abandonAudioFocusRequest(req)
                } catch (_: Exception) {}
            }
            focusRequest = null
        }
    }
}
