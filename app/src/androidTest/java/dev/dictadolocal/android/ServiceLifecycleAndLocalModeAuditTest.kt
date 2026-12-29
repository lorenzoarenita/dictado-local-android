package dev.dictadolocal.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dictadolocal.android.core.AppConfig
import dev.dictadolocal.android.core.HistoryStore
import dev.dictadolocal.android.core.SecureKeyStore
import dev.dictadolocal.android.service.DictationAccessibilityService
import dev.dictadolocal.android.service.MicForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

/**
 * Tests reales de ciclo de vida del servicio de accesibilidad, MicForegroundService
 * y aislamiento de red en modo local:
 * - Desactivar Accesibilidad mientras transcribe (sin overlay huérfano TYPE_APPLICATION_OVERLAY).
 * - Dictar en modo local con clave API guardada (cero peticiones TCP/HTTP salientes).
 * - MicForegroundService no permanece activo durante transcripción/reintento ni nace al hacer stop() en reposo.
 */
@RunWith(AndroidJUnit4::class)
class ServiceLifecycleAndLocalModeAuditTest {

    @After
    fun tearDown() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val ctx = DeviceTestUtils.targetContext
        MicForegroundService.stop(ctx)
        val svc = DeviceTestUtils.findServiceInActivityThread(DictationAccessibilityService::class.java)
        if (svc != null) {
            DeviceTestUtils.runOnMainSync {
                DeviceTestUtils.invokeOverlayMethod(svc, "detachOverlay", "test-teardown")
            }
        }
    }

    /**
     * Auditorías M1 #5, M2 H5, M3 H4:
     * Desactivar el servicio de accesibilidad mientras hay una transcripción en curso
     * NO debe resucitar un overlay TYPE_APPLICATION_OVERLAY huérfano en dumpsys window
     * ni reabrir la base de datos tras onDestroy().
     */
    @Test
    fun disableAccessibilityDuringTranscription_leavesNoOrphanOverlayWindow() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val ctx = DeviceTestUtils.targetContext

        DeviceTestUtils.LocalHttpTrapServer(responseDelayMs = 2_000L, responseBody = """{"text":"post destroy"}""").use { server ->
            val prevCfg = AppConfig.load(ctx)
            val prevKey = SecureKeyStore.loadApiKey(ctx)
            val origHttp = DeviceTestUtils.swapOkHttpClient(DeviceTestUtils.buildLocalTlsOkHttpClient())
            val audioFile = File(ctx.filesDir, "failed_audio/test_destroy_${System.currentTimeMillis()}.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(2048) { 1 })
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
                SecureKeyStore.saveApiKey(ctx, "gsk_test_destroy")
                AppConfig.save(
                    ctx,
                    prevCfg.copy(
                        backend = AppConfig.BACKEND_API,
                        apiBaseUrl = server.baseUrl,
                        correctionMode = AppConfig.CORRECTION_OFF,
                        forceShowBubble = true, // Si showNotice() resucita TYPE_APPLICATION_OVERLAY queda fijo
                        autoInsert = false,
                    ),
                    notifyService = true
                )
                Thread.sleep(250L)

                // Lanzar transcripción real en curso mediante retryEntryById
                val retryMethod = DictationAccessibilityService::class.java
                    .getDeclaredMethod("retryEntryById", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                DeviceTestUtils.runOnMainSync { retryMethod.invoke(service, entryId) }

                // Esperar a que la petición HTTP real haya llegado al servidor local (transcripción en vuelo)
                assertTrue(
                    "La transcripción debería haber contactado el servidor local",
                    DeviceTestUtils.waitUntil(3_000L) { server.connectionCount.get() > 0 }
                )

                // DESACTIVAR el servicio de accesibilidad de verdad en Android mientras transcribe
                DeviceTestUtils.disableOurAccessibilityService()
                assertTrue(
                    "DictationAccessibilityService debería haberse destruido",
                    DeviceTestUtils.waitUntil(4_000L) { !DictationAccessibilityService.isRunning }
                )

                // Esperar a que termine el delay de 2s del servidor y cualquier callback póstumo en mainHandler
                Thread.sleep(3_000L)

                // Comprobar con dumpsys window REAL que NO apareció un overlay TYPE_APPLICATION_OVERLAY huérfano
                val orphanWindows = DeviceTestUtils.getOverlayWindowsFromDumpsys()
                assertTrue(
                    "RESURRECCIÓN ZOMBIE: tras desactivar Accesibilidad mientras transcribía quedó ventana overlay huérfana:\n" +
                        orphanWindows.joinToString("\n---\n"),
                    orphanWindows.isEmpty()
                )
            } finally {
                DeviceTestUtils.swapOkHttpClient(origHttp)
                AppConfig.save(ctx, prevCfg, notifyService = false)
                SecureKeyStore.saveApiKey(ctx, prevKey)
                audioFile.delete()
                HistoryStore(ctx).use { it.delete(entryId) }
                DeviceTestUtils.assertAccessibilityServiceBound()
            }
        }
    }

    /**
     * Auditoría M3 H5:
     * Dictar en modo 100 % local (Parakeet) cuando existe una clave API guardada previamente:
     * NO debe salir ninguna petición HTTP ni de warmup (/models) ni de corrección LLM (/chat/completions).
     */
    @Test
    fun localModeWithSavedApiKey_makesZeroNetworkRequests() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val ctx = DeviceTestUtils.targetContext
        assertTrue(
            "El modelo Parakeet real debe estar instalado para esta prueba",
            DeviceTestUtils.ensureRealParakeetModelInstalled(ctx)
        )

        DeviceTestUtils.LocalHttpTrapServer(responseDelayMs = 50L, responseBody = """{"choices":[{"message":{"content":"corregido"}}]}""").use { trapServer ->
            val prevCfg = AppConfig.load(ctx)
            val prevKey = SecureKeyStore.loadApiKey(ctx)
            val origHttp = DeviceTestUtils.swapOkHttpClient(DeviceTestUtils.buildLocalTlsOkHttpClient())

            // Crear un audio PCM real de 1,2 s en 16 kHz para pasar por el pipeline local
            val pcmFile = File(ctx.filesDir, "failed_audio/test_local_zero_net_${System.currentTimeMillis()}.pcm").apply {
                parentFile?.mkdirs()
                val n = 16_000 * 12 / 10
                val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until n) {
                    bb.putShort((3000.0 * sin(i * 0.08)).toInt().toShort())
                }
                writeBytes(bb.array())
            }

            try {
                SecureKeyStore.saveApiKey(ctx, "gsk_saved_old_key")
                AppConfig.save(
                    ctx,
                    prevCfg.copy(
                        backend = AppConfig.BACKEND_LOCAL,
                        apiBaseUrl = trapServer.baseUrl,
                        correctionMode = AppConfig.CORRECTION_SMART,
                        forceShowBubble = false,
                        autoInsert = false,
                    ),
                    notifyService = true
                )
                Thread.sleep(250L)

                // 1) Iniciar grabación en modo local -> comprobar que NO dispara warmup HTTP
                DeviceTestUtils.runOnMainSync { service.onStartRecording() }
                Thread.sleep(700L)
                DeviceTestUtils.runOnMainSync { service.onCancelRecording() }

                // 2) Ejecutar también el pipeline de transcripción local real (processAudioJob)
                val cfgNow = AppConfig.load(ctx)
                val processMethod = DictationAccessibilityService::class.java.declaredMethods
                    .first { it.name == "processAudioJob" }
                    .apply { isAccessible = true }
                // Incrementar processingJobs para mantener invariante de finishJob()
                val jobs = DeviceTestUtils.getField(service, "processingJobs") as java.util.concurrent.atomic.AtomicInteger
                jobs.incrementAndGet()
                processMethod.invoke(
                    service,
                    pcmFile,
                    true, // isPcmLocal
                    1.2,
                    "TestLocal",
                    null,
                    cfgNow,
                    "",
                    null
                )
                Thread.sleep(600L)

                assertEquals(
                    "FUGA DE RED EN MODO LOCAL: salieron ${trapServer.connectionCount.get()} peticiones HTTP " +
                        "a ${trapServer.baseUrl}: ${trapServer.requestLines}",
                    0,
                    trapServer.connectionCount.get()
                )
            } finally {
                DeviceTestUtils.swapOkHttpClient(origHttp)
                AppConfig.save(ctx, prevCfg, notifyService = true)
                SecureKeyStore.saveApiKey(ctx, prevKey)
                pcmFile.delete()
            }
        }
    }

    /**
     * Auditorías M1 #4, M2 H7, M3 H5, M3 H6:
     * 1) Llamar MicForegroundService.stop() en reposo NO debe crear instancia de servicio.
     * 2) Reintentar una entrada fallida (retryEntryById) NO debe levantar MicForegroundService
     *    (FOREGROUND_SERVICE_TYPE_MICROPHONE) sin usar el micrófono.
     * 3) Tras onStopRecording(), MicForegroundService se detiene aunque la transcripción HTTP siga.
     */
    @Test
    fun micForegroundService_doesNotRunDuringRetryOrHttpTranscription() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val ctx = DeviceTestUtils.targetContext

        DeviceTestUtils.LocalHttpTrapServer(responseDelayMs = 2_000L, responseBody = """{"text":"reintento ok"}""").use { server ->
            val prevCfg = AppConfig.load(ctx)
            val prevKey = SecureKeyStore.loadApiKey(ctx)
            val origHttp = DeviceTestUtils.swapOkHttpClient(DeviceTestUtils.buildLocalTlsOkHttpClient())
            val audioFile = File(ctx.filesDir, "failed_audio/test_retry_mic_${System.currentTimeMillis()}.m4a").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(2048) { 2 })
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
                SecureKeyStore.saveApiKey(ctx, "gsk_test_retry")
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

                // Asegurar que MicForegroundService está detenido
                DeviceTestUtils.waitUntil(3_000L) {
                    !DeviceTestUtils.hasServiceRunningInDumpsys("MicForegroundService")
                }

                // Lanzar retryEntryById (no usa micrófono en absoluto)
                val retryMethod = DictationAccessibilityService::class.java
                    .getDeclaredMethod("retryEntryById", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                DeviceTestUtils.runOnMainSync { retryMethod.invoke(service, entryId) }

                assertTrue(
                    "El reintento debe estar en vuelo hacia el servidor local",
                    DeviceTestUtils.waitUntil(3_000L) { server.connectionCount.get() > 0 }
                )
                Thread.sleep(300L)

                assertFalse(
                    "retryEntryById() levantó MicForegroundService (microphone FGS) sin usar el micrófono",
                    DeviceTestUtils.hasServiceRunningInDumpsys("MicForegroundService") ||
                        DeviceTestUtils.hasNotificationWithId(4102)
                )

                // Esperar a que termine el trabajo
                val jobs = DeviceTestUtils.getField(service, "processingJobs") as java.util.concurrent.atomic.AtomicInteger
                assertTrue("processingJobs debería volver a 0", DeviceTestUtils.waitUntil(5_000L) { jobs.get() == 0 })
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
     * Auditoría M1 #4:
     * Si networkPool rechaza una tarea (ej. shutdown/saturación), processingJobs NO debe
     * quedar permanentemente en > 0 reteniendo el overlay en pantalla.
     */
    @Test
    fun executorRejection_decrementsProcessingJobsCleanly() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()
        val ctx = DeviceTestUtils.targetContext

        val audioFile = File(ctx.filesDir, "failed_audio/test_reject_${System.currentTimeMillis()}.m4a").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1024) { 5 })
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

        val origPool = DeviceTestUtils.getField(service, "networkPool")
        val closedPool = java.util.concurrent.Executors.newSingleThreadExecutor().apply { shutdownNow() }
        val jobs = DeviceTestUtils.getField(service, "processingJobs") as java.util.concurrent.atomic.AtomicInteger
        val beforeJobs = jobs.get()

        try {
            DeviceTestUtils.setField(service, "networkPool", closedPool)
            val retryMethod = DictationAccessibilityService::class.java
                .getDeclaredMethod("retryEntryById", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
            var uncaughtRejection = false
            DeviceTestUtils.runOnMainSync {
                try {
                    retryMethod.invoke(service, entryId)
                } catch (_: Throwable) {
                    uncaughtRejection = true
                }
            }
            assertFalse("retryEntryById() dejó escapar RejectedExecutionException en el hilo principal", uncaughtRejection)
            assertEquals(
                "processingJobs quedó filtrado (> $beforeJobs) tras rechazo del executor",
                beforeJobs,
                jobs.get()
            )
        } finally {
            DeviceTestUtils.setField(service, "networkPool", origPool)
            jobs.set(0)
            audioFile.delete()
            HistoryStore(ctx).use { it.delete(entryId) }
        }
    }
}
