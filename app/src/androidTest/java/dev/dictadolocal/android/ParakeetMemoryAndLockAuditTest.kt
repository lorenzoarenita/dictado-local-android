package dev.dictadolocal.android

import android.content.ComponentCallbacks2
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dictadolocal.android.core.ParakeetModelManager
import dev.dictadolocal.android.core.SherpaOnnxParakeetEngine
import dev.dictadolocal.android.service.DictationAccessibilityService
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Tests reales de memoria nativa (VmRSS en /proc/self/status) y bloqueo del hilo principal
 * con el modelo real NVIDIA Parakeet TDT 0.6B v3 int8 (~640 MB en disco):
 * - Borrar el modelo con ParakeetModelManager.remove() debe liberar la RAM nativa real.
 * - onTrimMemory() / releaseAsync() NO debe bloquear el hilo principal mientras el candado
 *   nativo `lock` está retenido por una carga o decodificación JNI.
 */
@RunWith(AndroidJUnit4::class)
class ParakeetMemoryAndLockAuditTest {

    @After
    fun tearDown() {
        try {
            SherpaOnnxParakeetEngine.release()
        } catch (_: Exception) {}
        DeviceTestUtils.ensureRealParakeetModelInstalled()
    }

    /**
     * Auditoría M3 H3:
     * Cargar Parakeet real en RAM (warmup), comprobar que VmRSS sube cientos de MB,
     * borrar el modelo con ParakeetModelManager.remove() y comprobar que VmRSS baja de verdad.
     */
    @Test
    fun removeModel_releasesRealNativeMemory() {
        val ctx = DeviceTestUtils.targetContext
        assertTrue(
            "Se requiere el modelo Parakeet real en parakeet-backup",
            DeviceTestUtils.ensureRealParakeetModelInstalled(ctx)
        )

        // Partir limpio sin reconocedor cargado
        SherpaOnnxParakeetEngine.release()
        System.gc()
        Thread.sleep(400L)
        val baselineRssMb = DeviceTestUtils.readVmRssMb()

        // Cargar el reconocedor ONNX nativo REAL (~640 MB)
        SherpaOnnxParakeetEngine.warmup(ctx)
        Thread.sleep(500L)
        val loadedRssMb = DeviceTestUtils.readVmRssMb()
        val deltaLoadedMb = loadedRssMb - baselineRssMb
        assertTrue(
            "Parakeet debería haber aumentado VmRSS significativamente (baseline=${baselineRssMb.toInt()} MB, loaded=${loadedRssMb.toInt()} MB)",
            deltaLoadedMb >= 200.0
        )

        // Eliminar el modelo como hace Ajustes -> "Eliminar Parakeet"
        ParakeetModelManager.remove(ctx)

        // Esperar a que la liberación asíncrona + sistema devuelvan páginas nativas
        val released = DeviceTestUtils.waitUntil(timeoutMs = 5_000L, stepMs = 150L) {
            val nowMb = DeviceTestUtils.readVmRssMb()
            (loadedRssMb - nowMb) >= 180.0
        }
        val afterRemoveRssMb = DeviceTestUtils.readVmRssMb()
        assertTrue(
            "FUGA DE MEMORIA NATIVA: tras ParakeetModelManager.remove(), VmRSS no bajó " +
                "(baseline=${baselineRssMb.toInt()} MB, loaded=${loadedRssMb.toInt()} MB, afterRemove=${afterRemoveRssMb.toInt()} MB)",
            released
        )
    }

    /**
     * Auditorías M1 #5, M2 H5, M2 H6, M3 H3:
     * Cuando un worker mantiene el monitor `lock` de SherpaOnnxParakeetEngine durante una
     * carga/decodificación JNI, onTrimMemory(TRIM_MEMORY_UI_HIDDEN) en el hilo principal
     * NO debe bloquear el hilo principal esperando ese candado.
     */
    @Test
    fun onTrimMemory_doesNotBlockMainThreadWhileNativeLockHeld() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()

        val lock = DeviceTestUtils.getField(SherpaOnnxParakeetEngine, "lock")!!
        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = Thread({
            synchronized(lock) {
                lockAcquired.countDown()
                releaseLock.await(3, TimeUnit.SECONDS)
            }
        }, "test-lock-holder").apply { start() }

        try {
            assertTrue("El hilo auxiliar debe adquirir lock", lockAcquired.await(2, TimeUnit.SECONDS))

            val mainElapsedMs = AtomicLong(-1L)
            val mainDone = CountDownLatch(1)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val t0 = System.nanoTime()
                service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                mainElapsedMs.set((System.nanoTime() - t0) / 1_000_000L)
                mainDone.countDown()
            }

            // Si el hilo principal se bloquea en synchronized(lock), tardará >= 1200 ms
            Thread.sleep(1_200L)
            releaseLock.countDown()
            assertTrue("onTrimMemory nunca terminó en hilo principal", mainDone.await(5, TimeUnit.SECONDS))

            val elapsed = mainElapsedMs.get()
            assertTrue(
                "BLOQUEO DEL HILO PRINCIPAL: onTrimMemory() tardó ${elapsed} ms bloqueado en SherpaOnnxParakeetEngine.lock",
                elapsed in 0L..250L
            )
        } finally {
            releaseLock.countDown()
            holder.join(2_000L)
        }
    }

    /**
     * Auditorías M1 #5, M2 H5, M2 H6:
     * 1) IDLE_UNLOAD_MS debe corresponder a los 2 minutos documentados (120_000 ms), no 10 min.
     * 2) Si un warmup queda esperando el candado mientras se invoca releaseAsync()/release(),
     *    no debe resucitar el reconocedor (~640 MB en RAM) después de la liberación.
     */
    @Test
    fun idleTimeoutIsTwoMinutes_andReleasePreventsWarmupResurrection() {
        val ctx = DeviceTestUtils.targetContext
        assertTrue(
            "Se requiere el modelo Parakeet real",
            DeviceTestUtils.ensureRealParakeetModelInstalled(ctx)
        )

        val idleMs = DeviceTestUtils.getField(SherpaOnnxParakeetEngine, "IDLE_UNLOAD_MS") as Long
        assertTrue(
            "IDLE_UNLOAD_MS sigue en ${idleMs / 1000} s en vez de 120 s (2 min)",
            idleMs == 120_000L
        )

        SherpaOnnxParakeetEngine.release()
        Thread.sleep(300L)
        val baselineRssMb = DeviceTestUtils.readVmRssMb()

        val lock = DeviceTestUtils.getField(SherpaOnnxParakeetEngine, "lock")!!
        val holderReady = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val holder = Thread({
            synchronized(lock) {
                holderReady.countDown()
                releaseHolder.await(3, TimeUnit.SECONDS)
            }
        }, "test-resurrection-lock").apply { start() }

        assertTrue(holderReady.await(2, TimeUnit.SECONDS))

        // Lanzar warmup() que queda esperando `lock`
        val warmupThread = Thread({ SherpaOnnxParakeetEngine.warmup(ctx) }, "test-warmup-race").apply { start() }
        Thread.sleep(150L)

        // Invocar releaseAsync() (como hace onDestroy) antes de que warmup obtenga el lock
        val releaseAsyncMethod = try {
            SherpaOnnxParakeetEngine::class.java.getDeclaredMethod("releaseAsync")
        } catch (_: NoSuchMethodException) {
            null
        }
        if (releaseAsyncMethod != null) {
            releaseAsyncMethod.invoke(SherpaOnnxParakeetEngine)
        } else {
            // Versión anterior sin releaseAsync: release() bloquea, lanzarlo en hilo para que corra al soltar lock
            Thread { SherpaOnnxParakeetEngine.release() }.start()
            Thread.sleep(100L)
        }

        releaseHolder.countDown()
        holder.join(2_000L)
        warmupThread.join(5_000L)
        Thread.sleep(500L)

        val recAfter = DeviceTestUtils.getField(SherpaOnnxParakeetEngine, "recognizer")
        val rssAfterMb = DeviceTestUtils.readVmRssMb()
        assertTrue(
            "RESURRECCIÓN DE MODELO: warmup() volvió a cargar Parakeet tras release " +
                "(recognizer=${recAfter != null}, baseline=${baselineRssMb.toInt()} MB, after=${rssAfterMb.toInt()} MB)",
            recAfter == null && (rssAfterMb - baselineRssMb) < 150.0
        )
    }
}
