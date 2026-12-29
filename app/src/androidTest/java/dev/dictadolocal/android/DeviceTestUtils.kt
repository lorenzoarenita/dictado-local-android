package dev.dictadolocal.android

import android.app.Service
import android.app.UiAutomation
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.ArrayMap
import androidx.test.platform.app.InstrumentationRegistry
import dev.dictadolocal.android.core.OpenAiCompatibleClient
import dev.dictadolocal.android.core.ParakeetModelManager
import dev.dictadolocal.android.service.DictationAccessibilityService
import dev.dictadolocal.android.test.R
import okhttp3.OkHttpClient
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Utilidades de verificación real en dispositivo (sin modificar código de producción).
 * Usa FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES para que Android no tumbe el servicio
 * de accesibilidad al ejecutar tests instrumentados.
 */
object DeviceTestUtils {

    val uiAutomation: UiAutomation by lazy {
        InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    }

    val targetContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    fun shell(command: String): String {
        val pfd: ParcelFileDescriptor = uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            return BufferedReader(InputStreamReader(input)).readText()
        }
    }

    fun runOnMainSync(timeoutSec: Long = 10L, block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>(null)
        Handler(Looper.getMainLooper()).post {
            try {
                block()
            } catch (t: Throwable) {
                err.set(t)
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(timeoutSec, TimeUnit.SECONDS)) {
            throw AssertionError("Timeout esperando ejecución en hilo principal (${timeoutSec}s)")
        }
        err.get()?.let { throw it }
    }

    fun waitUntil(timeoutMs: Long = 5_000L, stepMs: Long = 50L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(stepMs)
        }
        return predicate()
    }

    fun findAccessibilityService(timeoutMs: Long = 5_000L): DictationAccessibilityService {
        val found = AtomicReference<DictationAccessibilityService?>(null)
        waitUntil(timeoutMs = timeoutMs, stepMs = 100L) {
            val svc = findServiceInActivityThread(DictationAccessibilityService::class.java)
            if (svc != null) {
                found.set(svc)
                true
            } else {
                false
            }
        }
        return found.get() ?: throw AssertionError(
            "DictationAccessibilityService no está activo en ActivityThread.mServices " +
                "(isRunning=${DictationAccessibilityService.isRunning}). " +
                "Enabled services: ${shell("settings get secure enabled_accessibility_services").trim()}"
        )
    }

    @Suppress("UNCHECKED_CAST", "PrivateApi", "DiscouragedPrivateApi")
    fun <T : Service> findServiceInActivityThread(clazz: Class<T>): T? {
        val atClass = Class.forName("android.app.ActivityThread")
        val currentAt = atClass.getDeclaredMethod("currentActivityThread").apply { isAccessible = true }.invoke(null)
            ?: return null
        val servicesField = atClass.getDeclaredField("mServices").apply { isAccessible = true }
        val services = servicesField.get(currentAt) as? ArrayMap<*, *> ?: return null
        for (value in services.values) {
            if (clazz.isInstance(value)) {
                return clazz.cast(value)
            }
        }
        return null
    }

    fun getField(target: Any, name: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val f: Field = cls.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        throw NoSuchFieldException("Field $name not found on ${target.javaClass.name}")
    }

    fun setField(target: Any, name: String, value: Any?) {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val f: Field = cls.getDeclaredField(name)
                f.isAccessible = true
                f.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        throw NoSuchFieldException("Field $name not found on ${target.javaClass.name}")
    }

    /**
     * Invoca un método privado de DictationAccessibilityService compatible tanto con main
     * (sin parámetro reason) como con 0c3d2c8 / HEAD (con parámetro String reason).
     */
    fun invokeOverlayMethod(service: DictationAccessibilityService, name: String, reason: String = "test") {
        val cls = service.javaClass
        val zeroArg: Method? = try {
            cls.getDeclaredMethod(name).apply { isAccessible = true }
        } catch (_: NoSuchMethodException) {
            null
        }
        if (zeroArg != null) {
            zeroArg.invoke(service)
            return
        }
        val oneArg = cls.getDeclaredMethod(name, String::class.java).apply { isAccessible = true }
        oneArg.invoke(service, reason)
    }

    fun getOverlayWindowsFromDumpsys(pkg: String = targetContext.packageName): List<String> {
        val out = shell("dumpsys window windows")
        val matches = ArrayList<String>()
        val lines = out.lines()
        var currentHeader: String? = null
        var currentBlock = StringBuilder()

        fun flush() {
            val h = currentHeader ?: return
            val block = currentBlock.toString()
            val isPkg = h.contains(pkg) || block.contains("package=$pkg")
            val isOverlayType = h.contains("type=2032") ||
                h.contains("type=2038") ||
                block.contains("ty=ACCESSIBILITY_OVERLAY") ||
                block.contains("ty=APPLICATION_OVERLAY") ||
                block.contains("CanvasOverlayView")
            if (isPkg && isOverlayType) {
                matches.add("$h\n${block.lines().take(6).joinToString("\n")}")
            }
        }

        for (line in lines) {
            if (line.trimStart().startsWith("Window #")) {
                flush()
                currentHeader = line.trim()
                currentBlock = StringBuilder()
            } else if (currentHeader != null) {
                currentBlock.append(line).append('\n')
            }
        }
        flush()
        return matches
    }

    fun disableOurAccessibilityService(pkg: String = targetContext.packageName) {
        val current = shell("settings get secure enabled_accessibility_services").trim()
            .takeIf { it != "null" && it.isNotEmpty() }
            .orEmpty()
        val others = current.split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.contains(pkg) }
        val withoutUs = others.joinToString(":")
        if (withoutUs.isEmpty()) {
            shell("settings delete secure enabled_accessibility_services")
        } else {
            shell("settings put secure enabled_accessibility_services $withoutUs")
        }
    }

    fun assertAccessibilityServiceBound(pkg: String = targetContext.packageName) {
        val component = "$pkg/dev.dictadolocal.android.service.DictationAccessibilityService"
        if (!DictationAccessibilityService.isRunning || findServiceInActivityThread(DictationAccessibilityService::class.java) == null) {
            val current = shell("settings get secure enabled_accessibility_services").trim()
                .takeIf { it != "null" && it.isNotEmpty() }
                .orEmpty()
            val others = current.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.contains(pkg) }
            val withoutUs = others.joinToString(":")
            val withUs = (others + component).joinToString(":")
            if (withoutUs.isEmpty()) {
                shell("settings delete secure enabled_accessibility_services")
            } else {
                shell("settings put secure enabled_accessibility_services $withoutUs")
            }
            Thread.sleep(250L)
            shell("settings put secure enabled_accessibility_services $withUs")
            shell("settings put secure accessibility_enabled 1")
            waitUntil(timeoutMs = 5_000L, stepMs = 100L) {
                DictationAccessibilityService.isRunning &&
                    findServiceInActivityThread(DictationAccessibilityService::class.java) != null
            }
        }
        val accDump = shell("dumpsys accessibility")
        val bound = DictationAccessibilityService.isRunning &&
            (accDump.contains(component) || accDump.contains("DictationAccessibilityService"))
        if (!bound) {
            throw AssertionError(
                "DictationAccessibilityService no está activo en Android " +
                    "(isRunning=${DictationAccessibilityService.isRunning})\n" +
                    accDump.lines().filter { it.contains("Bound services") || it.contains("Crashed") || it.contains("dictadolocal") }.joinToString("\n")
            )
        }
    }

    fun hasServiceRunningInDumpsys(serviceSimpleName: String, pkg: String = targetContext.packageName): Boolean {
        val out = shell("dumpsys activity services $pkg")
        return out.lines().any { it.contains("ServiceRecord{") && it.contains(serviceSimpleName) }
    }

    fun hasForegroundServiceWithNotification(
        serviceSimpleName: String,
        notificationId: Int,
        pkg: String = targetContext.packageName,
    ): Boolean {
        val out = shell("dumpsys activity services $pkg")
        val lines = out.lines()
        var inTargetRecord = false
        var sawForeground = false
        var sawNotifId = false
        for (line in lines) {
            if (line.contains("ServiceRecord{")) {
                if (inTargetRecord && sawForeground && sawNotifId) return true
                inTargetRecord = line.contains(serviceSimpleName)
                sawForeground = false
                sawNotifId = false
            } else if (inTargetRecord) {
                if (line.contains("isForeground=true")) sawForeground = true
                if (line.contains("foregroundId=$notificationId")) sawNotifId = true
            }
        }
        return inTargetRecord && sawForeground && sawNotifId
    }

    fun hasNotificationWithId(notificationId: Int, pkg: String = targetContext.packageName): Boolean {
        val out = shell("dumpsys notification --noredact")
        val hexId = "0x${notificationId.toString(16)}"
        return out.lines().any { line ->
            line.contains("NotificationRecord(") &&
                line.contains("pkg=$pkg") &&
                (line.contains("id=$notificationId") || line.contains("id=$hexId"))
        }
    }

    fun hasAudioFocusForApp(pkg: String = targetContext.packageName): Boolean {
        val out = shell("dumpsys audio")
        val idx = out.indexOf("Audio Focus stack entries")
        if (idx < 0) return false
        val tail = out.substring(idx)
        val lines = tail.lines().drop(1).takeWhile { it.isNotBlank() && !it.startsWith("Audio") }
        return lines.any { it.contains(pkg) }
    }

    fun countActivitiesInDumpsys(activityShortName: String, pkg: String = targetContext.packageName): Int {
        val out = shell("dumpsys activity activities")
        return out.lines().count { line ->
            val trimmed = line.trimStart()
            trimmed.startsWith("* Hist") &&
                trimmed.contains("ActivityRecord{") &&
                trimmed.contains(pkg) &&
                trimmed.contains(activityShortName)
        }
    }

    fun readVmRssMb(): Double {
        val status = File("/proc/self/status").readText()
        val line = status.lines().firstOrNull { it.startsWith("VmRSS:") } ?: return -1.0
        val kb = line.replace(Regex("[^0-9]"), "").toLongOrNull() ?: return -1.0
        return kb / 1024.0
    }

    fun ensureRealParakeetModelInstalled(ctx: Context = targetContext): Boolean {
        if (ParakeetModelManager.isInstalled(ctx)) return true
        val destDir = ParakeetModelManager.modelDir(ctx).apply { mkdirs() }
        for (name in ParakeetModelManager.REQUIRED_FILES) {
            val dst = File(destDir, name)
            val pfd = uiAutomation.executeShellCommand("cat /data/local/tmp/parakeet-int8/$name")
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                dst.outputStream().use { out ->
                    input.copyTo(out, bufferSize = 128 * 1024)
                }
            }
        }
        return ParakeetModelManager.isInstalled(ctx)
    }

    private fun loadTestKeyStore(): KeyStore {
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        return KeyStore.getInstance("PKCS12").apply {
            testCtx.resources.openRawResource(R.raw.test_localhost).use { ins ->
                load(ins, "testpass".toCharArray())
            }
        }
    }

    fun buildLocalTlsOkHttpClient(): OkHttpClient {
        val ks = loadTestKeyStore()
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(ks)
        }
        val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), null)
        }
        return OpenAiCompatibleClient.http.newBuilder()
            .sslSocketFactory(sslCtx.socketFactory, trustManager)
            .hostnameVerifier { host, _ -> host == "127.0.0.1" || host == "localhost" }
            .build()
    }

    fun swapOkHttpClient(replacement: OkHttpClient): OkHttpClient {
        val field = OpenAiCompatibleClient::class.java.getDeclaredField("http")
        field.isAccessible = true
        val original = field.get(OpenAiCompatibleClient) as OkHttpClient
        field.set(OpenAiCompatibleClient, replacement)
        return original
    }

    /**
     * Servidor TCP/TLS real en 127.0.0.1 para interceptar peticiones de red reales sin
     * depender de servidores externos ni modificar AndroidManifest.xml.
     */
    class LocalHttpTrapServer(
        private val responseDelayMs: Long = 0L,
        private val hangForever: Boolean = false,
        private val responseBody: String = """{"text":"prueba local"}""",
        private val useTls: Boolean = true,
    ) : Closeable {
        private val server: ServerSocket = if (useTls) {
            val ks = loadTestKeyStore()
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, "testpass".toCharArray())
            }
            val sslCtx = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, null)
            }
            sslCtx.serverSocketFactory.createServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        } else {
            ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        }
        private val stopped = AtomicBoolean(false)
        private val openSockets = CopyOnWriteArrayList<Socket>()
        val connectionCount = AtomicInteger(0)
        val requestLines = CopyOnWriteArrayList<String>()
        val port: Int get() = server.localPort
        val baseUrl: String get() = "${if (useTls) "https" else "http"}://127.0.0.1:$port"

        private val acceptThread = Thread({
            while (!stopped.get()) {
                val sock = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                openSockets.add(sock)
                connectionCount.incrementAndGet()
                Thread({
                    try {
                        sock.soTimeout = 30_000
                        val rawIn = java.io.BufferedInputStream(sock.getInputStream(), 16 * 1024)
                        val headerBuf = java.io.ByteArrayOutputStream()
                        var prev3 = 0; var prev2 = 0; var prev1 = 0
                        while (true) {
                            val b = rawIn.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                                break
                            }
                            prev3 = prev2; prev2 = prev1; prev1 = b
                        }
                        val headerText = headerBuf.toString(Charsets.ISO_8859_1.name())
                        val headerLines = headerText.split("\r\n")
                        val firstLine = headerLines.firstOrNull().orEmpty()
                        if (firstLine.isNotEmpty()) requestLines.add(firstLine)
                        if (hangForever) {
                            while (!stopped.get() && !sock.isClosed) {
                                Thread.sleep(100L)
                            }
                            return@Thread
                        }
                        var contentLen = 0
                        for (h in headerLines.drop(1)) {
                            if (h.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLen = h.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLen > 0) {
                            val skipBuf = ByteArray(8192)
                            var rem = contentLen
                            while (rem > 0) {
                                val r = rawIn.read(skipBuf, 0, minOf(rem, skipBuf.size))
                                if (r <= 0) break
                                rem -= r
                            }
                        }
                        if (responseDelayMs > 0L) {
                            Thread.sleep(responseDelayMs)
                        }
                        val isHead = firstLine.startsWith("HEAD ", ignoreCase = true)
                        val bodyBytes = if (isHead) ByteArray(0) else responseBody.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        if (bodyBytes.isNotEmpty()) sock.getOutputStream().write(bodyBytes)
                        sock.getOutputStream().flush()
                    } catch (_: Exception) {
                    } finally {
                        try { sock.close() } catch (_: Exception) {}
                        openSockets.remove(sock)
                    }
                }, "local-http-trap-worker").apply { isDaemon = true; start() }
            }
        }, "local-http-trap-accept").apply { isDaemon = true; start() }

        override fun close() {
            stopped.set(true)
            try { server.close() } catch (_: Exception) {}
            for (s in openSockets) {
                try { s.close() } catch (_: Exception) {}
            }
            openSockets.clear()
        }
    }
}
