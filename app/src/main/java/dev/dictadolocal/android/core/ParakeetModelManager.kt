package dev.dictadolocal.android.core

import android.content.Context
import okhttp3.Call
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Descarga reanudable, verificación dinámica contra metadatos de GitHub Releases y
 * extracción atómica de NVIDIA Parakeet TDT 0.6B v3 int8.
 */
object ParakeetModelManager {
    const val MODEL_ID = "parakeet-int8"
    const val DISPLAY_NAME = "Parakeet v3 (Local)"
    const val ASSET_NAME = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2"
    const val RELEASE_API_URL = "https://api.github.com/repos/k2-fsa/sherpa-onnx/releases/tags/asr-models"
    const val DOWNLOAD_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$ASSET_NAME"
    const val INSTALLED_MB = 670

    val REQUIRED_FILES = listOf(
        "encoder.int8.onnx",
        "decoder.int8.onnx",
        "joiner.int8.onnx",
        "tokens.txt",
    )

    enum class DownloadPhase {
        IDLE,
        CONNECTING,
        DOWNLOADING,
        VERIFYING,
        EXTRACTING,
        DONE,
        ERROR,
    }

    data class DownloadState(
        val phase: DownloadPhase = DownloadPhase.IDLE,
        val doneBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val percent: Int = 0,
        val message: String = "",
    ) {
        val isActive: Boolean
            get() = phase == DownloadPhase.CONNECTING ||
                phase == DownloadPhase.DOWNLOADING ||
                phase == DownloadPhase.VERIFYING ||
                phase == DownloadPhase.EXTRACTING
    }

    private data class RemoteAssetMeta(
        val downloadUrl: String,
        val expectedSize: Long?,
        val expectedSha256: String?,
    )

    private const val MIN_FREE_BYTES = 1_300_000_000L

    private val listeners = CopyOnWriteArraySet<(DownloadState) -> Unit>()
    private val installing = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)

    @Volatile
    var state: DownloadState = DownloadState()
        private set

    val isDownloading: Boolean
        get() = installing.get() || state.isActive

    fun cancelActiveNetworkCall() {
        try {
            activeCall.getAndSet(null)?.cancel()
        } catch (_: Exception) {
        }
    }

    fun addListener(listener: (DownloadState) -> Unit) {
        listeners.add(listener)
        listener(state)
    }

    fun removeListener(listener: (DownloadState) -> Unit) {
        listeners.remove(listener)
    }

    fun resetStateIfNotActive() {
        if (!state.isActive) {
            updateState(DownloadState())
        }
    }

    private fun updateState(newState: DownloadState) {
        state = newState
        for (l in listeners) {
            try {
                l(newState)
            } catch (_: Exception) {}
        }
    }

    fun modelDir(context: Context): File = File(context.filesDir, "models/$MODEL_ID")

    fun isInstalled(context: Context): Boolean {
        val dir = modelDir(context)
        if (!REQUIRED_FILES.all { File(dir, it).let { f -> f.exists() && f.length() > 0 } }) {
            return false
        }
        val enc = File(dir, "encoder.int8.onnx")
        if (enc.length() < 50_000_000L) {
            val weights = File(dir, "encoder.int8.weights")
            val data = File(dir, "encoder.int8.onnx.data")
            if ((!weights.exists() || weights.length() == 0L) && (!data.exists() || data.length() == 0L)) {
                return false
            }
        }
        return true
    }

    fun remove(context: Context) {
        SherpaOnnxParakeetEngine.releaseAsync()
        modelDir(context).deleteRecursively()
        File(context.filesDir, "models/.work-$MODEL_ID").deleteRecursively()
        if (!state.isActive) {
            updateState(DownloadState())
        }
    }

    fun install(
        context: Context,
        cancelFlag: AtomicBoolean,
        onStateChanged: ((DownloadState) -> Unit)? = null,
    ) {
        if (!installing.compareAndSet(false, true)) return
        fun emit(s: DownloadState) {
            updateState(s)
            onStateChanged?.invoke(s)
        }
        emit(DownloadState(phase = DownloadPhase.CONNECTING, message = "Conectando…"))
        try {
            installLocked(context, cancelFlag, ::emit)
        } catch (err: InterruptedException) {
            emit(DownloadState(phase = DownloadPhase.IDLE, message = ""))
            throw err
        } catch (err: Throwable) {
            if (cancelFlag.get() || Thread.currentThread().isInterrupted) {
                emit(DownloadState(phase = DownloadPhase.IDLE, message = ""))
                throw InterruptedException("Descarga cancelada")
            }
            val msg = when (err) {
                is OutOfMemoryError -> "Sin memoria suficiente"
                else -> err.message ?: "Descarga interrumpida"
            }
            emit(
                DownloadState(
                    phase = DownloadPhase.ERROR,
                    doneBytes = state.doneBytes,
                    totalBytes = state.totalBytes,
                    percent = state.percent,
                    message = msg,
                )
            )
            throw err
        } finally {
            activeCall.set(null)
            installing.set(false)
        }
    }

    private fun installLocked(
        context: Context,
        cancelFlag: AtomicBoolean,
        emit: (DownloadState) -> Unit,
    ) {
        val modelsRoot = File(context.filesDir, "models").apply { mkdirs() }
        if (modelsRoot.usableSpace < MIN_FREE_BYTES) {
            throw IllegalStateException("Espacio insuficiente (~1,3 GB libres)")
        }
        val workDir = File(modelsRoot, ".work-$MODEL_ID").apply { mkdirs() }
        val partFile = File(workDir, "archive.tar.bz2.part")
        val metaFile = File(workDir, "meta.txt")

        emit(DownloadState(phase = DownloadPhase.CONNECTING, message = "Conectando…"))
        checkCancelled(cancelFlag)
        val remote = fetchRemoteMeta(cancelFlag)
        checkCancelled(cancelFlag)
        val targetSignature = "${remote.expectedSize ?: -1}:${remote.expectedSha256.orEmpty()}"

        val prevSignature = if (metaFile.exists()) metaFile.readText().trim() else ""
        if (partFile.exists() && prevSignature.isNotEmpty() && prevSignature != targetSignature) {
            partFile.delete()
        }
        metaFile.writeText(targetSignature)

        var existing = if (partFile.exists()) partFile.length() else 0L
        val expectedSize = remote.expectedSize
        if (expectedSize != null && existing > expectedSize) {
            partFile.delete()
            existing = 0L
        }

        if (expectedSize == null || existing < expectedSize) {
            val reqBuilder = Request.Builder()
                .url(remote.downloadUrl)
                .header("User-Agent", "dictado-local-android/1.1")
            if (existing > 0L) {
                reqBuilder.header("Range", "bytes=$existing-")
            }
            val call = OpenAiCompatibleClient.http.newCall(reqBuilder.build())
            activeCall.set(call)
            try {
                call.execute().use { resp ->
                    checkCancelled(cancelFlag)
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("Error HTTP ${resp.code}")
                    }
                    val append = existing > 0L && resp.code == 206
                    if (!append) {
                        partFile.delete()
                        existing = 0L
                    }
                    val body = resp.body ?: throw IllegalStateException("Respuesta vacía")
                    val bodyLen = body.contentLength()
                    val totalBytes = when {
                        expectedSize != null -> expectedSize
                        bodyLen > 0L -> existing + bodyLen
                        else -> 0L
                    }
                    val buf = ByteArray(128 * 1024)
                    var downloaded = existing
                    var lastEmitMs = 0L
                    var lastPct = -1

                    fun emitDownload(force: Boolean) {
                        val now = System.currentTimeMillis()
                        val pct = if (totalBytes > 0L) {
                            ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        if (!force && pct == lastPct && (now - lastEmitMs) < 250L) return
                        lastEmitMs = now
                        lastPct = pct
                        val msg = if (totalBytes > 0L) {
                            "$pct % · ${downloaded / 1_000_000} / ${totalBytes / 1_000_000} MB"
                        } else {
                            "${downloaded / 1_000_000} MB"
                        }
                        emit(
                            DownloadState(
                                phase = DownloadPhase.DOWNLOADING,
                                doneBytes = downloaded,
                                totalBytes = totalBytes,
                                percent = pct,
                                message = msg,
                            )
                        )
                    }

                    emitDownload(force = true)
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, append).use { out ->
                            while (true) {
                                checkCancelled(cancelFlag)
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                downloaded += n
                                emitDownload(force = false)
                            }
                        }
                    }
                    emitDownload(force = true)
                    if (totalBytes > 0L && downloaded != totalBytes) {
                        throw IllegalStateException("Descarga incompleta")
                    }
                }
            } finally {
                activeCall.compareAndSet(call, null)
            }
        }

        val expectedSha = remote.expectedSha256
        if (!expectedSha.isNullOrBlank()) {
            emit(
                DownloadState(
                    phase = DownloadPhase.VERIFYING,
                    doneBytes = partFile.length(),
                    totalBytes = partFile.length(),
                    percent = 100,
                    message = "Verificando…",
                )
            )
            val actualSha = computeSha256(partFile, cancelFlag)
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                partFile.delete()
                throw IllegalStateException("Archivo corrupto; reintenta")
            }
        }

        emit(
            DownloadState(
                phase = DownloadPhase.EXTRACTING,
                doneBytes = partFile.length(),
                totalBytes = partFile.length(),
                percent = 100,
                message = "Extrayendo…",
            )
        )
        val staging = File(workDir, "staging").apply {
            deleteRecursively()
            mkdirs()
        }
        val requiredRemaining = REQUIRED_FILES.toMutableSet()
        BufferedInputStream(FileInputStream(partFile), 256 * 1024).use { fis ->
            BZip2CompressorInputStream(fis).use { bzis ->
                TarArchiveInputStream(bzis).use { tis ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        if (cancelFlag.get()) throw InterruptedException("Instalación cancelada")
                        val entry = tis.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val rel = entry.name.substringAfter('/', "").trimStart('/')
                        if (rel.isEmpty() || rel.contains("..")) continue
                        val lower = rel.lowercase()
                        if (lower.endsWith(".wav") || lower.endsWith(".md")) continue
                        val outFile = File(staging, rel)
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                if (cancelFlag.get()) throw InterruptedException("Instalación cancelada")
                                val n = tis.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        if (outFile.length() > 0L) {
                            requiredRemaining.remove(rel)
                        }
                    }
                }
            }
        }
        if (requiredRemaining.isNotEmpty()) {
            staging.deleteRecursively()
            partFile.delete()
            throw IllegalStateException("Archivo incompleto o dañado")
        }

        val finalDir = modelDir(context)
        finalDir.deleteRecursively()
        if (!staging.renameTo(finalDir)) {
            staging.copyRecursively(finalDir, overwrite = true)
            staging.deleteRecursively()
        }
        workDir.deleteRecursively()
        emit(
            DownloadState(
                phase = DownloadPhase.DONE,
                doneBytes = 1L,
                totalBytes = 1L,
                percent = 100,
                message = "Instalado",
            )
        )
    }

    private fun checkCancelled(cancelFlag: AtomicBoolean) {
        if (cancelFlag.get() || Thread.currentThread().isInterrupted) {
            throw InterruptedException("Descarga cancelada")
        }
    }

    private fun fetchRemoteMeta(cancelFlag: AtomicBoolean): RemoteAssetMeta {
        checkCancelled(cancelFlag)
        var call: Call? = null
        return try {
            val req = Request.Builder()
                .url(RELEASE_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "dictado-local-android/1.1")
                .build()
            call = OpenAiCompatibleClient.http.newCall(req)
            activeCall.set(call)
            call.execute().use { resp ->
                checkCancelled(cancelFlag)
                if (!resp.isSuccessful) {
                    return RemoteAssetMeta(DOWNLOAD_URL, null, null)
                }
                val json = JSONObject(resp.body?.string().orEmpty())
                val assets = json.optJSONArray("assets") ?: return RemoteAssetMeta(DOWNLOAD_URL, null, null)
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name") == ASSET_NAME) {
                        val url = asset.optString("browser_download_url", DOWNLOAD_URL).ifBlank { DOWNLOAD_URL }
                        val size = asset.optLong("size", -1L).takeIf { it > 0L }
                        val digestRaw = asset.optString("digest", "")
                        val sha = if (digestRaw.startsWith("sha256:", ignoreCase = true)) {
                            digestRaw.substringAfter(':').trim().takeIf { it.length == 64 }
                        } else {
                            null
                        }
                        return RemoteAssetMeta(url, size, sha)
                    }
                }
                RemoteAssetMeta(DOWNLOAD_URL, null, null)
            }
        } catch (err: InterruptedException) {
            throw err
        } catch (_: Exception) {
            checkCancelled(cancelFlag)
            RemoteAssetMeta(DOWNLOAD_URL, null, null)
        } finally {
            call?.let { activeCall.compareAndSet(it, null) }
        }
    }

    private fun computeSha256(file: File, cancelFlag: AtomicBoolean): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                checkCancelled(cancelFlag)
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
