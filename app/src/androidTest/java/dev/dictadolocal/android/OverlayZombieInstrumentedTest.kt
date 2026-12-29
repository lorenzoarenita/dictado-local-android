package dev.dictadolocal.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dictadolocal.android.core.AppConfig
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Prueba determinista del estado zombie de la burbuja flotante en WindowManager:
 * 1. Verifica que DictationAccessibilityService está realmente enlazado en Android.
 * 2. En el hilo principal, antes del primer frame de Choreographer, llama dos veces
 *    seguidas a mostrar el overlay (ensureOverlayAttached).
 * 3. Espera al frame y verifica con `dumpsys window windows` que la ventana real existe.
 * 4. Pide ocultar el overlay (detachOverlay) y verifica con `dumpsys window windows`
 *    que ya no queda ninguna ventana overlay en pantalla.
 */
@RunWith(AndroidJUnit4::class)
class OverlayZombieInstrumentedTest {

    @Test
    fun doubleAttachBeforeFirstFrame_thenDetach_removesRealWindowFromDumpsys() {
        DeviceTestUtils.assertAccessibilityServiceBound()
        val service = DeviceTestUtils.findAccessibilityService()

        // Partir de estado limpio sin forceShowBubble ni ventana previa
        AppConfig.save(
            DeviceTestUtils.targetContext,
            AppConfig.load(DeviceTestUtils.targetContext).copy(forceShowBubble = false),
            notifyService = false
        )
        DeviceTestUtils.runOnMainSync {
            DeviceTestUtils.invokeOverlayMethod(service, "detachOverlay", "test-preclean")
        }
        DeviceTestUtils.waitUntil(timeoutMs = 2_000L) {
            DeviceTestUtils.getOverlayWindowsFromDumpsys().isEmpty()
        }
        val before = DeviceTestUtils.getOverlayWindowsFromDumpsys()
        assertTrue(
            "Ya había una ventana overlay antes de empezar la prueba:\n${before.joinToString("\n---\n")}",
            before.isEmpty()
        )

        // Llamar DOS veces seguidas a mostrar en el hilo principal dentro del mismo tick
        // del Looper (antes de que ViewRootImpl ejecute el primer frame de Choreographer).
        DeviceTestUtils.runOnMainSync {
            DeviceTestUtils.invokeOverlayMethod(service, "ensureOverlayAttached", "test-first")
            DeviceTestUtils.invokeOverlayMethod(service, "ensureOverlayAttached", "test-second-same-frame")
        }

        // Confirmar en WindowManager real (dumpsys window) que la burbuja realmente llegó a pantalla
        val appeared = DeviceTestUtils.waitUntil(timeoutMs = 3_000L) {
            DeviceTestUtils.getOverlayWindowsFromDumpsys().isNotEmpty()
        }
        assertTrue(
            "La burbuja nunca apareció en dumpsys window tras attach",
            appeared
        )

        // Ahora pedir ocultarla
        DeviceTestUtils.runOnMainSync {
            DeviceTestUtils.invokeOverlayMethod(service, "detachOverlay", "test-hide")
        }

        // Verificar en las ventanas REALES del sistema (dumpsys window), no en variables de la app
        val removed = DeviceTestUtils.waitUntil(timeoutMs = 3_000L) {
            DeviceTestUtils.getOverlayWindowsFromDumpsys().isEmpty()
        }
        val remaining = DeviceTestUtils.getOverlayWindowsFromDumpsys()
        assertTrue(
            "ZOMBIE CONFIRMADO: tras detachOverlay(), la ventana overlay sigue en pantalla en dumpsys window:\n" +
                remaining.joinToString("\n---\n"),
            removed && remaining.isEmpty()
        )
    }
}
