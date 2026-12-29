package dev.dictadolocal.android.core

import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class TranscriptionResult(
    val text: String,
    val model: String,
    val elapsedMs: Long,
)

data class CorrectionResult(
    val text: String,
    val raw: String?,
    val model: String?,
    val changed: Boolean,
)

class ApiException(message: String, val fatal: Boolean = false) : Exception(message)

/**
 * Cliente HTTP OpenAI-compatible (preset Groq) optimizado para precisión y baja latencia:
 * - Pool HTTP/2 persistente + pre-calentamiento TCP+TLS al empezar a hablar.
 * - Parámetro `prompt` contextual (vocabulario del usuario + últimas palabras del campo).
 * - Corrección LLM inteligente (estilo Wispr Flow) o estricta (solo forma).
 * - Nunca escribe claves ni texto dictado en logs.
 */
object OpenAiCompatibleClient {

    private val WHISPER_FAST = listOf("whisper-large-v3-turbo", "whisper-large-v3")
    private val WHISPER_ACCURATE = listOf("whisper-large-v3", "whisper-large-v3-turbo")
    private val CHAT_MODELS = listOf(
        "qwen/qwen3.8-27b",
        "openai/gpt-oss-120b",
        "openai/gpt-oss-20b",
    )

    private const val TAG_DICTATION = "dictado_http"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val AUDIO_MP4 = "audio/mp4".toMediaType()
    private val FENCED_CODE = Regex("^```[a-zA-Z0-9]*\\n(.*)```$", RegexOption.DOT_MATCHES_ALL)

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun cancelDictationCalls() {
        try {
            for (call in http.dispatcher.queuedCalls()) {
                if (call.request().tag() == TAG_DICTATION) call.cancel()
            }
            for (call in http.dispatcher.runningCalls()) {
                if (call.request().tag() == TAG_DICTATION) call.cancel()
            }
        } catch (_: Exception) {
        }
    }

    fun warmup(config: AppConfig, apiKey: String) {
        if (apiKey.isBlank()) return
        val base = config.apiBaseUrl.trimEnd('/')
        val req = Request.Builder()
            .url("$base/models")
            .tag(TAG_DICTATION)
            .head()
            .header("Authorization", "Bearer $apiKey")
            .header("User-Agent", "dictado-local-android/1.1")
            .build()
        try {
            http.newCall(req).execute().use { }
        } catch (_: Exception) {
        }
    }

    fun transcribe(
        audioFile: File,
        config: AppConfig,
        apiKey: String,
        contextSnippet: String = "",
        dictionaryTerms: String = "",
    ): TranscriptionResult {
        if (apiKey.isBlank()) throw ApiException("Falta la clave API", fatal = true)
        val base = config.apiBaseUrl.trimEnd('/')
        val url = "$base/audio/transcriptions"
        val models = when {
            config.customSttModel.isNotBlank() -> listOf(config.customSttModel)
            config.speedProfile == AppConfig.PROFILE_FAST -> WHISPER_FAST
            else -> WHISPER_ACCURATE
        }
        val dict = dictionaryTerms.ifBlank { config.customDictionary }
        val whisperPrompt = TextCorrector.buildWhisperPrompt(dict, contextSnippet)

        val started = System.nanoTime()
        var lastError = "Ningún modelo respondió"
        for (model in models) {
            if (Thread.currentThread().isInterrupted) {
                throw ApiException("Transcripción cancelada", fatal = false)
            }
            try {
                val multipart = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("file", audioFile.name, audioFile.asRequestBody(AUDIO_MP4))
                    .addFormDataPart("model", model)
                    .addFormDataPart("response_format", "json")
                    .addFormDataPart("temperature", "0")
                    .apply {
                        if (config.language != "auto" && config.language.isNotBlank()) {
                            addFormDataPart("language", config.language)
                        }
                        if (whisperPrompt.isNotBlank()) {
                            addFormDataPart("prompt", whisperPrompt)
                        }
                    }
                    .build()

                val request = Request.Builder()
                    .url(url)
                    .tag(TAG_DICTATION)
                    .header("Authorization", "Bearer $apiKey")
                    .header("Accept", "application/json")
                    .header("User-Agent", "dictado-local-android/1.1")
                    .post(multipart)
                    .build()

                val payload = executeJson(request)
                val text = payload.optString("text", "").trim()
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                return TranscriptionResult(text = text, model = model, elapsedMs = elapsedMs)
            } catch (err: ApiException) {
                lastError = err.message ?: lastError
                if (err.fatal) throw err
            }
        }
        throw ApiException(lastError, fatal = false)
    }

    fun correctText(
        rawText: String,
        config: AppConfig,
        apiKey: String,
        contextSnippet: String = "",
        dictionaryTerms: String = "",
        style: WritingStyle = WritingStyle.NATURAL,
    ): CorrectionResult {
        if (config.correctionMode == AppConfig.CORRECTION_OFF || style == WritingStyle.LITERAL || apiKey.isBlank()) {
            val cleaned = TextCorrector.removeFillers(rawText)
            val styled = UserDataStore.applyLocalStyle(cleaned.ifEmpty { rawText }, style)
            return CorrectionResult(text = styled, raw = if (styled != rawText) rawText else null, model = null, changed = styled != rawText)
        }
        val clean = TextCorrector.removeFillers(rawText)
        if (clean.isEmpty()) {
            return CorrectionResult(text = rawText, raw = null, model = null, changed = false)
        }

        val isSmart = config.correctionMode == AppConfig.CORRECTION_SMART
        val dict = dictionaryTerms.ifBlank { config.customDictionary }
        val systemPrompt = if (isSmart) {
            TextCorrector.buildSmartSystemPrompt(dict, contextSnippet, style)
        } else {
            TextCorrector.SYSTEM_PROMPT
        }

        val pieces = TextCorrector.splitPieces(clean, limit = if (isSmart) 180 else TextCorrector.PIECE_WORDS)
        val output = ArrayList<String>(pieces.size)
        var usedModel: String? = null
        var failed = false

        for (piece in pieces) {
            if (failed) {
                output.add(piece)
                continue
            }
            try {
                val (fixed, model) = rewritePiece(piece, systemPrompt, config, apiKey)
                usedModel = model
                if (isSmart) {
                    if (TextCorrector.acceptableSmart(piece, fixed)) {
                        output.add(fixed)
                    } else {
                        output.add(piece)
                    }
                } else {
                    if (TextCorrector.acceptable(piece, fixed)) {
                        output.add(TextCorrector.mergeForm(piece, fixed))
                    } else {
                        output.add(piece)
                    }
                }
            } catch (_: ApiException) {
                output.add(piece)
                failed = true
            }
        }

        val finalText = output.joinToString(" ").trim()
        val changed = finalText.isNotEmpty() && finalText != rawText
        return CorrectionResult(
            text = if (finalText.isNotEmpty()) finalText else rawText,
            raw = if (changed) rawText else null,
            model = usedModel,
            changed = changed,
        )
    }

    private fun rewritePiece(
        piece: String,
        systemPrompt: String,
        config: AppConfig,
        apiKey: String,
    ): Pair<String, String> {
        val base = config.apiBaseUrl.trimEnd('/')
        val url = "$base/chat/completions"
        val models = if (config.customChatModel.isNotBlank()) {
            listOf(config.customChatModel)
        } else {
            CHAT_MODELS
        }

        var lastError = "Ningún modelo de corrección respondió"
        for (model in models) {
            if (Thread.currentThread().isInterrupted) {
                throw ApiException("Corrección cancelada", fatal = false)
            }
            try {
                val bodyJson = JSONObject().apply {
                    put("model", model)
                    put(
                        "messages",
                        JSONArray().apply {
                            put(JSONObject().put("role", "system").put("content", systemPrompt))
                            put(JSONObject().put("role", "user").put("content", "<transcripcion>$piece</transcripcion>"))
                        }
                    )
                    put("temperature", 0)
                    put("max_completion_tokens", 1024)
                    put("top_p", 1)
                    put("stream", false)
                }

                val request = Request.Builder()
                    .url(url)
                    .tag(TAG_DICTATION)
                    .header("Authorization", "Bearer $apiKey")
                    .header("Accept", "application/json")
                    .header("User-Agent", "dictado-local-android/1.1")
                    .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
                    .build()

                val payload = executeJson(request)
                val choices = payload.optJSONArray("choices")
                val msg = choices?.optJSONObject(0)?.optJSONObject("message")
                val rawContent = msg?.optString("content", "")?.trim().orEmpty()
                if (rawContent.isEmpty()) throw ApiException("Respuesta vacía", fatal = false)
                val unfenced = FENCED_CODE.matchEntire(rawContent)?.groupValues?.get(1)?.trim() ?: rawContent
                val cleaned = TextCorrector.stripWrapper(unfenced)
                if (cleaned.isEmpty()) throw ApiException("El modelo no devolvió texto", fatal = false)
                return cleaned to model
            } catch (err: ApiException) {
                lastError = err.message ?: lastError
                if (err.fatal) throw err
            }
        }
        throw ApiException(lastError, fatal = false)
    }

    private fun executeJson(request: Request): JSONObject {
        try {
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val detail = extractErrorMessage(body, response.code)
                    val fatal = response.code == 401 || response.code == 402
                    val msg = if (response.code == 401) "La clave API no es válida" else detail
                    throw ApiException(msg, fatal = fatal)
                }
                return try {
                    JSONObject(body)
                } catch (_: Exception) {
                    throw ApiException("Respuesta JSON inválida", fatal = false)
                }
            }
        } catch (err: ApiException) {
            throw err
        } catch (_: IOException) {
            throw ApiException("Sin conexión con la API", fatal = false)
        }
    }

    private fun extractErrorMessage(body: String, code: Int): String {
        return try {
            val json = JSONObject(body)
            val err = json.opt("error")
            when (err) {
                is JSONObject -> err.optString("message", "HTTP $code")
                is String -> err
                else -> "HTTP $code"
            }
        } catch (_: Exception) {
            "HTTP $code"
        }
    }
}
