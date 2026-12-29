package dev.dictadolocal.android

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dictadolocal.android.audio.StreamingAudioRecorder
import dev.dictadolocal.android.core.AppConfig
import dev.dictadolocal.android.core.SecureKeyStore
import dev.dictadolocal.android.service.DictationAccessibilityService
import dev.dictadolocal.android.service.MicForegroundService
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sin

/**
 * Tests instrumentados reales sobre StreamingAudioRecorder + DictationAccessibilityService +
 * MicForegroundService + AudioFocus (dumpsys audio / dumpsys activity services / dumpsys notification).
 */
@RunWith(AndroidJUnit4::class)
class AudioRecorderAndSessionAuditTest {

    @After
    fun tearDown() {
        val ctx = DeviceTestUtils.targetContext
        try {
            val svc = DeviceTestUtils.findServiceInActivityThread(DictationAccessibilityService::class.java)
            if (svc != null) {
                DeviceTestUtils.runOnMainSync {
                    try { svc.onCancelRecording() } catch (_: Exception) {}
                    try {
                        val rec = DeviceTestUtils.getField(svc, "recorder") as? StreamingAudioRecorder
                        rec?.stop(cancel = true)
                    } catch (_: Exception) {}
                    DeviceTestUtils.invokeOverlayMethod(svc, "detachOverlay", "test-teardown")
                }
            }
        } catch (_: Exception) {}
        MicForegroundService.stop(ctx)
        Thread.sleep(300L)
    }

    /**
     * Simula únicamente la lectura de muestras PCM devolviendo un patrón determinista
     * o un error de hardware (ERROR_DEAD_OBJECT / excepción) sobre un AudioRecord real.
     */
    private class ScriptedAudioRecord(
        minBuf: Int,
        private val onRead: (callIdx: Int, out: ShortArray, offset: Int, size: Int) -> Int,
    ) : AudioRecord(
        MediaRecorder.AudioSource.MIC,
        StreamingAudioRecorder.SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        minBuf * 2
    ) {
        private val calls = AtomicInteger(0)

        override fun startRecording() {
            // No bloquear hardware si se ejecuta en modo inyectado
        }

        override fun stop() {}

        override fun read(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, readMode: Int): Int {
            val idx = calls.getAndIncrement()
            return onRead(idx, audioData, offsetInShorts, sizeInShorts)
        }
    }

    private fun invokeRunCaptureLoop(
        recorder: StreamingAudioRecorder,
        record: AudioRecord,
        targetFile: File,
        pcmOutFile: File?,
        onMaxDuration: (() -> Unit)? = null,
        onDeadMic: (() -> Unit)? = null,
        onCaptureError: ((String) -> Unit)? = null,
    ) {
        val methods = StreamingAudioRecorder::class.java.declaredMethods.filter { it.name == "runCaptureLoop" }
        val m = methods.first()
        m.isAccessible = true
        when (m.parameterTypes.size) {
            5 -> m.invoke(recorder, record, targetFile, pcmOutFile, onMaxDuration, onDeadMic)
            6 -> m.invoke(recorder, record, targetFile, pcmOutFile, onMaxDuration, onDeadMic, onCaptureError)
            else -> throw AssertionError("Firma inesperada de runCaptureLoop: ${m.parameterTypes.size} params")
        }
    }

    /**
     * Auditorías M1 #1, M2 H1, M3 H1:
     * Al alcanzar MAX_DURATION_SEC, el hilo de captura baja `running` a false y notifica
     * `onStopRecording()`. Comprueba con dumpsys real que:
     * - MicForegroundService (notificación 4102) se detiene.
     * - AudioFocus exclusivo se libera en `dumpsys audio`.
     * - El archivo grabado se consume y procesa (no queda huérfano en cacheDir/audio).
     *
     * Parte simulada: en lugar de esperar 600 s reales, tras 0,6 s de grabación real con
     * AudioRecord real se dispara la transición exacta de MAX_DURATION_SEC (bajar `running`
     * a false dejando que runCaptureLoop cierre el archivo real + disparar el callback de límite).
     */
    @Test
    fun maxDurationReached_closesMicServiceReleasesAudioFocusAndProcessesAudio() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val ctx = DeviceTestUtils.targetContext

        DeviceTestUtils.LocalHttpTrapServer(responseDelayMs = 150L, responseBody = """{"text":"limite alcanzado"}""").use { server ->
            val prevCfg = AppConfig.load(ctx)
            val prevKey = SecureKeyStore.loadApiKey(ctx)
            val origHttp = DeviceTestUtils.swapOkHttpClient(DeviceTestUtils.buildLocalTlsOkHttpClient())
            try {
                SecureKeyStore.saveApiKey(ctx, "gsk_test_maxdur")
                AppConfig.save(
                    ctx,
                    prevCfg.copy(
                        backend = AppConfig.BACKEND_API,
                        apiBaseUrl = server.baseUrl,
                        correctionMode = AppConfig.CORRECTION_OFF,
                        forceShowBubble = false,
                        autoInsert = false,
                    ),
                    notifyService = true
                )
                Thread.sleep(200L)

                // Iniciar grabación REAL (AudioRecord real + MicForegroundService real + AudioFocus real)
                DeviceTestUtils.runOnMainSync { service.onStartRecording() }

                val micStarted = DeviceTestUtils.waitUntil(timeoutMs = 3_000L) {
                    DeviceTestUtils.hasForegroundServiceWithNotification("MicForegroundService", 4102)
                }
                assertTrue("MicForegroundService (foregroundId=4102) debería estar activo al grabar", micStarted)
                assertTrue("AudioFocus debería estar tomado por la app al grabar", DeviceTestUtils.hasAudioFocusForApp())

                // Grabar ~600 ms reales para superar MIN_DURATION_SEC (0.2s)
                Thread.sleep(600L)

                val recorder = DeviceTestUtils.getField(service, "recorder") as StreamingAudioRecorder
                val recFile = DeviceTestUtils.getField(service, "recordingFile") as? File
                val runningFlag = DeviceTestUtils.getField(recorder, "running") as AtomicBoolean
                val worker = DeviceTestUtils.getField(recorder, "workerThread") as? Thread

                // Exactamente lo que hace runCaptureLoop() al llegar a MAX_DURATION_SEC:
                // 1) bajar running=false (hilo termina y escribe el archivo real)
                // 2) publicar onStopRecording() en el hilo principal
                runningFlag.set(false)
                worker?.join(3_000L)
                DeviceTestUtils.runOnMainSync { service.onStopRecording() }

                // Comprobar resultados REALES en el sistema
                val micStopped = DeviceTestUtils.waitUntil(timeoutMs = 5_000L) {
                    !DeviceTestUtils.hasServiceRunningInDumpsys("MicForegroundService") &&
                        !DeviceTestUtils.hasNotificationWithId(4102)
                }
                assertTrue(
                    "MicForegroundService o notificación 4102 quedaron ZOMBIE tras alcanzar MAX_DURATION_SEC",
                    micStopped
                )
                val focusReleased = DeviceTestUtils.waitUntil(timeoutMs = 3_000L) {
                    !DeviceTestUtils.hasAudioFocusForApp()
                }
                assertTrue("AudioFocus siguió secuestrado en dumpsys audio tras MAX_DURATION_SEC", focusReleased)

                val audioProcessed = DeviceTestUtils.waitUntil(timeoutMs = 5_000L) {
                    server.connectionCount.get() > 0 && (recFile == null || !recFile.exists())
                }
                assertTrue(
                    "El audio grabado quedó huérfano sin transcribir (requests=${server.connectionCount.get()}, fileExists=${recFile?.exists()})",
                    audioProcessed
                )
            } finally {
                DeviceTestUtils.swapOkHttpClient(origHttp)
                AppConfig.save(ctx, prevCfg, notifyService = true)
                SecureKeyStore.saveApiKey(ctx, prevKey)
            }
        }
    }

    /**
     * Auditorías M1 #1, M2 H1, M3 H1:
     * Si AudioRecord.read() devuelve ERROR_DEAD_OBJECT (< 0) durante la grabación
     * (desconexión Bluetooth o pérdida de micrófono), debe cerrarse MicForegroundService,
     * liberarse AudioFocus y cerrarse la sesión.
     *
     * Parte simulada: ScriptedAudioRecord devuelve 10 frames de audio y luego ERROR_DEAD_OBJECT (-6).
     */
    @Test
    fun micReadErrorNegative_releasesAudioFocusAndStopsMicService() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val ctx = DeviceTestUtils.targetContext

        val recorder = StreamingAudioRecorder(ctx)
        val minBuf = AudioRecord.getMinBufferSize(
            StreamingAudioRecorder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(StreamingAudioRecorder.SAMPLE_RATE / 5)

        val fakeRecord = ScriptedAudioRecord(minBuf) { idx, out, off, size ->
            if (idx < 10) {
                for (i in 0 until size) out[off + i] = (4000.0 * sin(i * 0.1)).toInt().toShort()
                size
            } else {
                AudioRecord.ERROR_DEAD_OBJECT
            }
        }

        val dir = File(ctx.cacheDir, "audio").apply { mkdirs() }
        val pcmFile = File(dir, "test_read_err_${System.currentTimeMillis()}.pcm")
        val aacFile = File(dir, "test_read_err_${System.currentTimeMillis()}.m4a")
        val errorNotified = AtomicReference<String?>(null)

        // Tomar foco de audio real + servicio de micrófono real, como al iniciar dictado
        MicForegroundService.start(ctx, "Grabando dictado…")
        assertTrue(
            "MicForegroundService debería arrancar",
            DeviceTestUtils.waitUntil(3_000L) { DeviceTestUtils.hasServiceRunningInDumpsys("MicForegroundService") }
        )

        val acquireMethod = StreamingAudioRecorder::class.java.getDeclaredMethod("acquireAudioFocusAndBluetooth")
            .apply { isAccessible = true }
        acquireMethod.invoke(recorder)
        assertTrue("AudioFocus debería estar activo", DeviceTestUtils.hasAudioFocusForApp())

        // Activar flags de sesión/bucle y ejecutar runCaptureLoop real con el ScriptedAudioRecord
        (DeviceTestUtils.getField(recorder, "running") as AtomicBoolean).set(true)
        try {
            (DeviceTestUtils.getField(recorder, "sessionActive") as AtomicBoolean).set(true)
        } catch (_: NoSuchFieldException) {}

        try {
            invokeRunCaptureLoop(
                recorder = recorder,
                record = fakeRecord,
                targetFile = aacFile,
                pcmOutFile = pcmFile,
                onCaptureError = { reason ->
                    errorNotified.set(reason)
                    recorder.stop(cancel = true)
                    MicForegroundService.stop(ctx)
                }
            )
            // En la versión anterior:
            // 1) runCaptureLoop() NO libera AudioFocus en finally
            // 2) NO existe callback onCaptureError para avisar al servicio de que detenga MicForegroundService
            assertFalse(
                "AudioFocus quedó retenido en dumpsys audio tras read() < 0",
                DeviceTestUtils.hasAudioFocusForApp()
            )
            assertTrue(
                "El servicio nunca fue notificado del error de micrófono (read < 0)",
                errorNotified.get() != null
            )
            val micStopped = DeviceTestUtils.waitUntil(3_000L) {
                !DeviceTestUtils.hasServiceRunningInDumpsys("MicForegroundService")
            }
            assertTrue("MicForegroundService siguió vivo tras read() < 0", micStopped)
        } finally {
            fakeRecord.release()
            recorder.stop(cancel = true)
            MicForegroundService.stop(ctx)
            pcmFile.delete()
            aacFile.delete()
        }
    }

    /**
     * Auditorías M1 #1/#3, M2 H3:
     * Si runCaptureLoop() sufre una excepción inesperada (ej. fallo de lectura/códec),
     * no debe dejar running=true ni AudioFocus retenido tras morir el hilo.
     *
     * Parte simulada: ScriptedAudioRecord lanza RuntimeException en la lectura 4.
     */
    @Test
    fun captureException_clearsRunningReleasesAudioFocusAndNotifiesError() {
        val ctx = DeviceTestUtils.targetContext
        val recorder = StreamingAudioRecorder(ctx)
        val minBuf = AudioRecord.getMinBufferSize(
            StreamingAudioRecorder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(StreamingAudioRecorder.SAMPLE_RATE / 5)

        val fakeRecord = ScriptedAudioRecord(minBuf) { idx, out, off, size ->
            if (idx < 4) {
                for (i in 0 until size) out[off + i] = 3000
                size
            } else {
                throw RuntimeException("fallo simulado de captura")
            }
        }
        val dir = File(ctx.cacheDir, "audio").apply { mkdirs() }
        val pcmFile = File(dir, "test_exc_${System.currentTimeMillis()}.pcm")
        val aacFile = File(dir, "test_exc_${System.currentTimeMillis()}.m4a")
        val errorNotified = AtomicReference<String?>(null)

        val acquireMethod = StreamingAudioRecorder::class.java.getDeclaredMethod("acquireAudioFocusAndBluetooth")
            .apply { isAccessible = true }
        acquireMethod.invoke(recorder)
        (DeviceTestUtils.getField(recorder, "running") as AtomicBoolean).set(true)
        try {
            (DeviceTestUtils.getField(recorder, "sessionActive") as AtomicBoolean).set(true)
        } catch (_: NoSuchFieldException) {}

        try {
            invokeRunCaptureLoop(
                recorder = recorder,
                record = fakeRecord,
                targetFile = aacFile,
                pcmOutFile = pcmFile,
                onCaptureError = { reason ->
                    errorNotified.set(reason)
                    recorder.stop(cancel = true)
                }
            )
            val runningAfter = (DeviceTestUtils.getField(recorder, "running") as AtomicBoolean).get()
            assertFalse("running quedó en true tras morir el hilo por excepción", runningAfter)
            assertFalse("AudioFocus quedó retenido tras excepción en captura", DeviceTestUtils.hasAudioFocusForApp())
            assertTrue("No se notificó onCaptureError tras excepción en captura", errorNotified.get() != null)
        } finally {
            fakeRecord.release()
            recorder.stop(cancel = true)
            pcmFile.delete()
            aacFile.delete()
        }
    }

    /**
     * Usuario #2 (Spanglish / pipeline de audio):
     * Comprueba el archivo PCM real escrito a disco cuando hay una pausa natural de 0,9 s
     * entre dos palabras y la segunda palabra se pronuncia suave (amplitud 0.0085).
     * Antes (0c3d2c8): cortaba la pausa a 320 ms y descartaba por completo la palabra suave
     * (por debajo de VOICE_THRESHOLD=0.012).
     * Ahora (HEAD): conserva la pausa natural y la palabra suave íntegras en el archivo PCM.
     */
    @Test
    fun audioPipeline_preservesMidSpeechPauseAndSoftSecondWordInRealPcmFile() {
        val ctx = DeviceTestUtils.targetContext
        val recorder = StreamingAudioRecorder(ctx)
        val minBuf = AudioRecord.getMinBufferSize(
            StreamingAudioRecorder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(StreamingAudioRecorder.SAMPLE_RATE / 5)

        // 512 samples = 32 ms por frame:
        // Frames 0..14  (480 ms): palabra 1 normal (amplitud ~0.18)
        // Frames 15..44 (960 ms): pausa natural silenciosa
        // Frames 45..59 (480 ms): palabra 2 suave (amplitud ~0.0085, pico ~280 en PCM16)
        // Frames 60..84 (800 ms): silencio final
        val fakeRecord = ScriptedAudioRecord(minBuf) { idx, out, off, size ->
            when {
                idx < 15 -> {
                    for (i in 0 until size) out[off + i] = (6000.0 * sin(i * 0.15)).toInt().toShort()
                    size
                }
                idx < 45 -> {
                    for (i in 0 until size) out[off + i] = 0
                    size
                }
                idx < 60 -> {
                    for (i in 0 until size) out[off + i] = (280.0 * sin(i * 0.22)).toInt().toShort()
                    size
                }
                idx < 85 -> {
                    for (i in 0 until size) out[off + i] = 0
                    size
                }
                else -> {
                    (DeviceTestUtils.getField(recorder, "running") as AtomicBoolean).set(false)
                    0
                }
            }
        }

        val dir = File(ctx.cacheDir, "audio").apply { mkdirs() }
        val pcmFile = File(dir, "test_audio_continuity_${System.currentTimeMillis()}.pcm")
        val aacFile = File(dir, "test_audio_continuity_${System.currentTimeMillis()}.m4a")

        (DeviceTestUtils.getField(recorder, "running") as AtomicBoolean).set(true)
        try {
            (DeviceTestUtils.getField(recorder, "sessionActive") as AtomicBoolean).set(true)
        } catch (_: NoSuchFieldException) {}

        try {
            invokeRunCaptureLoop(recorder, fakeRecord, aacFile, pcmFile)
            assertTrue("El archivo PCM real debe existir en disco", pcmFile.exists() && pcmFile.length() > 0)

            val raw = pcmFile.readBytes()
            val totalSamples = raw.size / 2
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val samples = ShortArray(totalSamples) { bb.short }

            // 1) Palabra 1 (480 ms) + pausa (960 ms) + palabra 2 (480 ms) = 1920 ms = 30.720 muestras mínimo
            val durationMs = (totalSamples * 1000.0) / StreamingAudioRecorder.SAMPLE_RATE
            assertTrue(
                "El recorte intermedio amputó la pausa o la segunda palabra: duración real=${durationMs.toInt()} ms (esperado >= 1850 ms)",
                durationMs >= 1850.0
            )

            // 2) Comprobar que las muestras de la segunda palabra suave (en ~1440..1920 ms) están presentes
            val secondWordStart = (1.44 * StreamingAudioRecorder.SAMPLE_RATE).toInt().coerceAtMost(samples.size)
            val secondWordEnd = (1.92 * StreamingAudioRecorder.SAMPLE_RATE).toInt().coerceAtMost(samples.size)
            var peakSecondWord = 0
            for (i in secondWordStart until secondWordEnd) {
                val a = abs(samples[i].toInt())
                if (a > peakSecondWord) peakSecondWord = a
            }
            assertTrue(
                "La segunda palabra suave (pico esperado ~280) desapareció del archivo PCM real (pico=$peakSecondWord)",
                peakSecondWord >= 200
            )
        } finally {
            fakeRecord.release()
            recorder.stop(cancel = true)
            pcmFile.delete()
            aacFile.delete()
        }
    }

    /**
     * Auditorías M1 #2, M2 H4:
     * Si el hilo de captura anterior no termina dentro de join(2500) al llamar stop()
     * (ej. MediaCodec/lectura bloqueada), stop() debe intentar interrumpirlo y start()
     * NO debe solapar un segundo hilo de captura compartiendo running/cancelled/finalOutcome.
     *
     * Parte simulada: se asigna a workerThread un hilo que ignora el primer interrupt y dura ~3,5 s.
     */
    @Test
    fun stuckCaptureThread_isInterruptedByStopAndBlockedFromOverlappingStart() {
        val ctx = DeviceTestUtils.targetContext
        val recorder = StreamingAudioRecorder(ctx)
        val interrupted = AtomicBoolean(false)
        val releaseWorker = java.util.concurrent.CountDownLatch(1)

        val stuckThread = Thread({
            val deadline = System.currentTimeMillis() + 3_500L
            while (System.currentTimeMillis() < deadline && releaseWorker.count > 0) {
                try {
                    Thread.sleep(100L)
                } catch (_: InterruptedException) {
                    interrupted.set(true)
                }
            }
        }, "test-stuck-capture").apply { start() }

        val dir = File(ctx.cacheDir, "audio").apply { mkdirs() }
        val target = File(dir, "test_overlap_${System.currentTimeMillis()}.m4a")
        val pcm = File(dir, "test_overlap_${System.currentTimeMillis()}.pcm")

        try {
            DeviceTestUtils.setField(recorder, "workerThread", stuckThread)
            (DeviceTestUtils.getField(recorder, "running") as AtomicBoolean).set(true)
            try {
                (DeviceTestUtils.getField(recorder, "sessionActive") as AtomicBoolean).set(true)
            } catch (_: NoSuchFieldException) {}

            recorder.stop(cancel = true)
            assertTrue("stop() debería haber interrumpido el hilo atascado tras agotar join(2500)", interrupted.get())

            // Intentar iniciar otra grabación mientras stuckThread sigue vivo
            var overlapped = false
            try {
                recorder.start(targetFile = target, pcmOutFile = pcm)
                overlapped = true
            } catch (_: IllegalStateException) {
                overlapped = false
            }
            assertFalse(
                "SOLAPAMIENTO DE HILOS: start() arrancó un nuevo hilo de captura mientras el anterior seguía vivo",
                overlapped
            )
        } finally {
            releaseWorker.countDown()
            stuckThread.join(4_000L)
            recorder.stop(cancel = true)
            target.delete()
            pcm.delete()
        }
    }
}
