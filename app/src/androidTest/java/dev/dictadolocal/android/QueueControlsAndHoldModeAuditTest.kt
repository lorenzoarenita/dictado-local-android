package dev.dictadolocal.android

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dictadolocal.android.audio.StreamingAudioRecorder
import dev.dictadolocal.android.core.AppConfig
import dev.dictadolocal.android.core.HistoryStore
import dev.dictadolocal.android.core.SecureKeyStore
import dev.dictadolocal.android.service.CanvasOverlayView
import dev.dictadolocal.android.service.DictationAccessibilityService
import dev.dictadolocal.android.service.MicForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tests reales de cola de dictados, controles de grabación y modo mantener pulsado (MODE_HOLD):
 * - Encadenar varios dictados / reintentar mientras graba: la cápsula no debe perder los mandos
 *   ni dejar el micrófono abierto sin poder pararlo al tocar.
 * - En MODE_HOLD, tocar la cápsula mientras aún procesa (o muestra aviso) y soltar el dedo
 *   NO debe dejar el micrófono grabando sin dedo en pantalla.
 */
@RunWith(AndroidJUnit4::class)
class QueueControlsAndHoldModeAuditTest {

    @After
    fun tearDown() {
        val ctx = DeviceTestUtils.targetContext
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
        MicForegroundService.stop(ctx)
        Thread.sleep(300L)
    }

    private fun dispatchTap(view: CanvasOverlayView, holdMs: Long = 40L) {
        val downTime = SystemClock.uptimeMillis()
        val cx = (view.width / 2f).coerceAtLeast(20f)
        val cy = (view.height / 2f).coerceAtLeast(20f)
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy, 0)
        DeviceTestUtils.runOnMainSync { view.onTouchEvent(down) }
        down.recycle()

        Thread.sleep(holdMs)

        val upTime = SystemClock.uptimeMillis()
        val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, cx, cy, 0)
        DeviceTestUtils.runOnMainSync { view.onTouchEvent(up) }
        up.recycle()
    }

    /**
     * Auditoría M2 H2:
     * Hay dictado(s) en cola mientras el usuario graba un nuevo dictado; entra un reintento
     * o termina uno de los trabajos previos quedando otros en cola.
     * Antes (a6d147a): retryEntryById() / finishJob() ponían overlayView en Mode.PROCESSING,
     * haciendo que tocar la cápsula llamara a onStartRecording() (no-op) en vez de detener la grabación.
     * Ahora (HEAD): la cápsula permanece en Mode.RECORDING y un toque detiene el micrófono y AudioFocus.
     */
    @Test
    fun chainedDictationsAndRetryWhileRecording_keepRecordingControlsFunctional() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val ctx = DeviceTestUtils.targetContext

        DeviceTestUtils.LocalHttpTrapServer(responseDelayMs = 2_000L, responseBody = """{"text":"cola ok"}""").use { server ->
            val prevCfg = AppConfig.load(ctx)
            val prevKey = SecureKeyStore.loadApiKey(ctx)
            val origHttp = DeviceTestUtils.swapOkHttpClient(DeviceTestUtils.buildLocalTlsOkHttpClient())
            val audioFile = File(ctx.filesDir, "failed_audio/test_queue_${System.currentTimeMillis()}.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(2048) { 3 })
            }
            val store = HistoryStore(ctx)
            val entryId = store.add(
                text = "",
                state = HistoryStore.STATE_FAILED,
                reason = "test",
                destination = "Test",
                durationSec = 1.0,
                audioPath = audioFile.absolutePath
            )
            store.close()

            try {
                SecureKeyStore.saveApiKey(ctx, "gsk_test_queue")
                AppConfig.save(
                    ctx,
                    prevCfg.copy(
                        backend = AppConfig.BACKEND_API,
                        apiBaseUrl = server.baseUrl,
                        correctionMode = AppConfig.CORRECTION_OFF,
                        inputMode = AppConfig.MODE_TOGGLE,
                        recordControl = AppConfig.CONTROL_GESTURE,
                        forceShowBubble = false,
                        autoInsert = false,
                    ),
                    notifyService = true
                )
                Thread.sleep(250L)

                // 1) Iniciar grabación REAL
                DeviceTestUtils.runOnMainSync { service.onStartRecording() }
                assertTrue(
                    "Debe estar grabando con MicForegroundService y AudioFocus",
                    DeviceTestUtils.waitUntil(3_000L) {
                        DeviceTestUtils.hasServiceRunningInDumpsys("MicForegroundService") &&
                            DeviceTestUtils.hasAudioFocusForApp()
                    }
                )
                Thread.sleep(350L)

                // 2) Mientras graba, disparar retryEntryById() (misma condición que M2 H2 Secuencia B)
                val retryMethod = DictationAccessibilityService::class.java
                    .getDeclaredMethod("retryEntryById", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                DeviceTestUtils.runOnMainSync { retryMethod.invoke(service, entryId) }
                Thread.sleep(150L)

                // 3) Tocar la cápsula real para parar la grabación
                val overlay = DeviceTestUtils.getField(service, "overlayView") as CanvasOverlayView
                assertEquals(
                    "La cápsula perdió el modo RECORDING al entrar trabajo en cola mientras grababa",
                    CanvasOverlayView.Mode.RECORDING,
                    overlay.currentMode()
                )
                dispatchTap(overlay)

                // 4) Comprobar en Android REAL que la grabación realmente se detuvo (AudioFocus liberado)
                val stopped = DeviceTestUtils.waitUntil(3_000L) {
                    val rec = DeviceTestUtils.getField(service, "recorder") as StreamingAudioRecorder
                    (!rec.isRecording()) && (!DeviceTestUtils.hasAudioFocusForApp())
                }
                assertTrue("Al tocar la cápsula el micrófono/AudioFocus no se detuvieron", stopped)

                // Esperar a que drene la cola
                val jobs = DeviceTestUtils.getField(service, "processingJobs") as AtomicInteger
                DeviceTestUtils.waitUntil(6_000L) { jobs.get() == 0 }
            } finally {
                DeviceTestUtils.swapOkHttpClient(origHttp)
                AppConfig.save(ctx, prevCfg, notifyService = true)
                SecureKeyStore.saveApiKey(ctx, prevKey)
                audioFile.delete()
                HistoryStore(ctx).use { it.delete(entryId) }
            }
        }
    }

    /**
     * Auditoría M3 H6 #3:
     * En MODE_HOLD (mantener pulsado para grabar), tocar brevemente la cápsula mientras
     * está en Mode.PROCESSING (procesando un dictado previo) y soltar el dedo NO debe
     * dejar el micrófono grabando indefinidamente sin dedo en pantalla.
     */
    @Test
    fun holdToTalkMode_tapWhileProcessing_doesNotLeaveMicRecordingAfterRelease() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val ctx = DeviceTestUtils.targetContext

        DeviceTestUtils.LocalHttpTrapServer(responseDelayMs = 2_500L, responseBody = """{"text":"hold ok"}""").use { server ->
            val prevCfg = AppConfig.load(ctx)
            val prevKey = SecureKeyStore.loadApiKey(ctx)
            val origHttp = DeviceTestUtils.swapOkHttpClient(DeviceTestUtils.buildLocalTlsOkHttpClient())
            val audioFile = File(ctx.filesDir, "failed_audio/test_hold_${System.currentTimeMillis()}.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(2048) { 4 })
            }
            val store = HistoryStore(ctx)
            val entryId = store.add(
                text = "",
                state = HistoryStore.STATE_FAILED,
                reason = "test",
                destination = "Test",
                durationSec = 1.0,
                audioPath = audioFile.absolutePath
            )
            store.close()

            try {
                SecureKeyStore.saveApiKey(ctx, "gsk_test_hold")
                AppConfig.save(
                    ctx,
                    prevCfg.copy(
                        backend = AppConfig.BACKEND_API,
                        apiBaseUrl = server.baseUrl,
                        correctionMode = AppConfig.CORRECTION_OFF,
                        inputMode = AppConfig.MODE_HOLD,
                        recordControl = AppConfig.CONTROL_GESTURE,
                        forceShowBubble = false,
                        autoInsert = false,
                    ),
                    notifyService = true
                )
                Thread.sleep(250L)

                // Poner la cápsula en Mode.PROCESSING con un trabajo real en vuelo
                val retryMethod = DictationAccessibilityService::class.java
                    .getDeclaredMethod("retryEntryById", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                DeviceTestUtils.runOnMainSync { retryMethod.invoke(service, entryId) }

                val inProcessing = DeviceTestUtils.waitUntil(3_000L) {
                    val ov = DeviceTestUtils.getField(service, "overlayView") as? CanvasOverlayView
                    ov?.currentMode() == CanvasOverlayView.Mode.PROCESSING
                }
                assertTrue("La cápsula debería estar en Mode.PROCESSING", inProcessing)

                // Simular toque táctil real (ACTION_DOWN -> 60 ms -> ACTION_UP) y soltar el dedo
                val overlay = DeviceTestUtils.getField(service, "overlayView") as CanvasOverlayView
                dispatchTap(overlay, holdMs = 60L)

                Thread.sleep(500L)

                // Tras soltar el dedo en MODE_HOLD, NO puede quedar grabación activa ni AudioFocus tomado
                val rec = DeviceTestUtils.getField(service, "recorder") as StreamingAudioRecorder
                val focusHeld = DeviceTestUtils.hasAudioFocusForApp()
                assertFalse(
                    "GRABACIÓN FANTASMA EN MODE_HOLD: tras levantar el dedo durante PROCESSING, " +
                        "el grabador quedó activo (isRecording=${rec.isRecording()}, audioFocus=$focusHeld)",
                    rec.isRecording() || focusHeld
                )

                val jobs = DeviceTestUtils.getField(service, "processingJobs") as AtomicInteger
                DeviceTestUtils.waitUntil(6_000L) { jobs.get() == 0 }
            } finally {
                DeviceTestUtils.swapOkHttpClient(origHttp)
                AppConfig.save(ctx, prevCfg, notifyService = true)
                SecureKeyStore.saveApiKey(ctx, prevKey)
                audioFile.delete()
                HistoryStore(ctx).use { it.delete(entryId) }
            }
        }
    }

    /**
     * Auditoría M3 H6 #4:
     * Cuando hay 2 dictados en cola, al terminar el 1.º aparece un aviso breve ("Escrito").
     * Al caducar ese aviso mientras el 2.º dictado sigue en curso, la cápsula debe volver
     * a Mode.PROCESSING en lugar de quedarse congelada en Mode.NOTICE.
     */
    @Test
    fun noticeExpirationWhileAnotherJobQueued_restoresProcessingMode() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val jobs = DeviceTestUtils.getField(service, "processingJobs") as AtomicInteger
        val prevJobs = jobs.get()

        try {
            jobs.set(1)
            val showNotice = DictationAccessibilityService::class.java.getDeclaredMethod(
                "showNotice",
                CanvasOverlayView.NoticeKind::class.java,
                String::class.java,
                Long::class.javaPrimitiveType
            ).apply { isAccessible = true }

            DeviceTestUtils.runOnMainSync {
                showNotice.invoke(service, CanvasOverlayView.NoticeKind.INSERTED, "Escrito", 250L)
            }
            val restored = DeviceTestUtils.waitUntil(timeoutMs = 2_000L) {
                val ov = DeviceTestUtils.getField(service, "overlayView") as? CanvasOverlayView
                ov?.currentMode() == CanvasOverlayView.Mode.PROCESSING
            }
            val finalMode = (DeviceTestUtils.getField(service, "overlayView") as? CanvasOverlayView)?.currentMode()
            assertTrue(
                "Al caducar el aviso con processingJobs=1, la cápsula quedó en $finalMode en vez de volver a PROCESSING",
                restored
            )
        } finally {
            jobs.set(prevJobs)
            DeviceTestUtils.runOnMainSync {
                DeviceTestUtils.invokeOverlayMethod(service, "detachOverlay", "test-teardown")
            }
        }
    }
}
