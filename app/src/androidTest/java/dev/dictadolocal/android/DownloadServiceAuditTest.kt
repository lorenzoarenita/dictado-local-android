package dev.dictadolocal.android

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dictadolocal.android.core.ParakeetModelManager
import dev.dictadolocal.android.service.ParakeetDownloadService
import okhttp3.OkHttpClient
import okhttp3.Interceptor
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tests reales de ParakeetDownloadService y ParakeetModelManager comprobando
 * dumpsys activity services y dumpsys notification:
 * - Cancelar descarga con red colgada (socket aceptado que nunca responde).
 * - Cancelar justo al terminar / sin descarga activa y dos veces seguidas.
 * - Destruir y reiniciar el servicio mientras hay red colgada.
 * - OutOfMemoryError durante la instalación (no debe congelar isDownloading=true).
 */
@RunWith(AndroidJUnit4::class)
class DownloadServiceAuditTest {

    private var savedHttp: OkHttpClient? = null

    @After
    fun tearDown() {
        savedHttp?.let {
            DeviceTestUtils.swapOkHttpClient(it)
            savedHttp = null
        }
        val ctx = DeviceTestUtils.targetContext
        ParakeetDownloadService.cancel(ctx)
        try {
            ctx.stopService(Intent(ctx, ParakeetDownloadService::class.java))
        } catch (_: Exception) {}
        Thread.sleep(400L)
    }

    /**
     * Parte simulada: sustituye únicamente OpenAiCompatibleClient.http mediante reflexión
     * para redirigir las conexiones TCP al ServerSocket local colgado (127.0.0.1) en lugar
     * de GitHub real, y lo restaura en @After.
     */
    private fun installHungProxyClient(port: Int) {
        val hungClient = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        savedHttp = DeviceTestUtils.swapOkHttpClient(hungClient)
    }

    @Test
    fun cancelWithHungNetwork_stopsServiceAndNotificationPromptly() {
        val ctx = DeviceTestUtils.targetContext
        DeviceTestUtils.LocalHttpTrapServer(hangForever = true, useTls = false).use { hungServer ->
            installHungProxyClient(hungServer.port)

            ParakeetDownloadService.start(ctx)

            val started = DeviceTestUtils.waitUntil(timeoutMs = 5_000L) {
                DeviceTestUtils.hasServiceRunningInDumpsys("ParakeetDownloadService") &&
                    DeviceTestUtils.hasNotificationWithId(4103) &&
                    hungServer.connectionCount.get() > 0
            }
            assertTrue(
                "ParakeetDownloadService debería arrancar, mostrar notif 4103 y bloquearse en el socket colgado",
                started
            )

            // Cancelar mientras el socket sigue colgado
            ParakeetDownloadService.cancel(ctx)

            // Debe detenerse de inmediato (no quedar colgado 60 s en OkHttp)
            val stopped = DeviceTestUtils.waitUntil(timeoutMs = 4_000L) {
                !DeviceTestUtils.hasServiceRunningInDumpsys("ParakeetDownloadService") &&
                    !DeviceTestUtils.hasNotificationWithId(4103) &&
                    !ParakeetModelManager.isDownloading
            }
            assertTrue(
                "ParakeetDownloadService o notificación 4103 siguieron activos tras cancelar con red colgada " +
                    "(svc=${DeviceTestUtils.hasServiceRunningInDumpsys("ParakeetDownloadService")}, " +
                    "notif=${DeviceTestUtils.hasNotificationWithId(4103)}, " +
                    "isDownloading=${ParakeetModelManager.isDownloading})",
                stopped
            )
        }
    }

    @Test
    fun cancelWhenIdle_andCancelTwiceInARow_leavesNoZombieDownloadService() {
        val ctx = DeviceTestUtils.targetContext

        // Asegurar que no hay descarga corriendo
        DeviceTestUtils.waitUntil(timeoutMs = 3_000L) {
            !DeviceTestUtils.hasServiceRunningInDumpsys("ParakeetDownloadService")
        }

        // Enviar ACTION_CANCEL dos veces seguidas como ocurre al pulsar Cancelar justo al terminar
        // (o vía PendingIntent de la notificación)
        val cancelIntent = Intent(ctx, ParakeetDownloadService::class.java)
            .setAction("dev.dictadolocal.android.PARAKEET_CANCEL")
        ctx.startService(cancelIntent)
        ctx.startService(cancelIntent)

        Thread.sleep(1_200L)

        val stillRunning = DeviceTestUtils.hasServiceRunningInDumpsys("ParakeetDownloadService")
        assertFalse(
            "ZOMBIE: ParakeetDownloadService quedó vivo indefinidamente tras recibir ACTION_CANCEL sin descarga activa",
            stillRunning
        )
    }

    @Test
    fun destroyAndRestartDuringHungDownload_doesNotLeaveForegroundZombie() {
        val ctx = DeviceTestUtils.targetContext
        DeviceTestUtils.LocalHttpTrapServer(hangForever = true, useTls = false).use { hungServer ->
            installHungProxyClient(hungServer.port)

            // 1) Arrancar primera instancia que queda colgada en red
            ParakeetDownloadService.start(ctx)
            assertTrue(
                "Primera instancia debe entrar en descarga",
                DeviceTestUtils.waitUntil(5_000L) {
                    DeviceTestUtils.hasServiceRunningInDumpsys("ParakeetDownloadService") &&
                        hungServer.connectionCount.get() > 0
                }
            )

            // 2) Forzar onDestroy() y reiniciar inmediatamente una segunda instancia
            ctx.stopService(Intent(ctx, ParakeetDownloadService::class.java))
            Thread.sleep(150L)
            ParakeetDownloadService.start(ctx)

            assertTrue(
                "Segunda instancia debe entrar en primer plano con notif 4103",
                DeviceTestUtils.waitUntil(5_000L) {
                    DeviceTestUtils.hasServiceRunningInDumpsys("ParakeetDownloadService") &&
                        DeviceTestUtils.hasNotificationWithId(4103)
                }
            )

            // 3) Cancelar la segunda instancia: debe poder detenerse y quitar la notificación
            ParakeetDownloadService.cancel(ctx)

            val stopped = DeviceTestUtils.waitUntil(timeoutMs = 5_000L) {
                !DeviceTestUtils.hasServiceRunningInDumpsys("ParakeetDownloadService") &&
                    !DeviceTestUtils.hasNotificationWithId(4103)
            }
            assertTrue(
                "ZOMBIE: la segunda instancia de ParakeetDownloadService quedó atascada en primer plano sin worker propio",
                stopped
            )
        }
    }

    @Test
    fun outOfMemoryErrorDuringDownload_resetsIsDownloadingAndStopsService() {
        val ctx = DeviceTestUtils.targetContext
        val oomClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw OutOfMemoryError("OOM simulado en descarga") })
            .build()
        savedHttp = DeviceTestUtils.swapOkHttpClient(oomClient)

        var threwOom = false
        try {
            ParakeetModelManager.install(ctx, AtomicBoolean(false))
        } catch (_: OutOfMemoryError) {
            threwOom = true
        }
        assertTrue("Se esperaba que el interceptor lanzara OutOfMemoryError", threwOom)
        assertFalse(
            "Tras OutOfMemoryError, ParakeetModelManager.isDownloading quedó congelado en true para siempre",
            ParakeetModelManager.isDownloading
        )
    }
}
