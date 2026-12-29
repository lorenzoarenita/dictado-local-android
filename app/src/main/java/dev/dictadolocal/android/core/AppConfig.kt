package dev.dictadolocal.android.core

import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.io.File

/**
 * Configuración persistente en JSON con escritura atómica (segura entre procesos).
 */
data class AppConfig(
    val backend: String = BACKEND_LOCAL,
    val apiBaseUrl: String = GROQ_BASE_URL,
    val speedProfile: String = PROFILE_ACCURATE,
    val customSttModel: String = "",
    val customChatModel: String = "",
    val customDictionary: String = DEFAULT_DICTIONARY,
    val language: String = "es",
    val correctionMode: String = CORRECTION_SMART,
    val inputMode: String = MODE_TOGGLE,
    val autoInsert: Boolean = true,
    val hapticsEnabled: Boolean = true,
    val retentionDays: Int = 30,
    val bubbleSide: String = SIDE_RIGHT,
    val bubbleYFraction: Float = 0.56f,
    val bubbleIdleAlpha: Float = 0.52f,
    val orbShape: String = SHAPE_SQUARE,
    val recordPosition: String = POS_EDGE,
    val recordControl: String = CONTROL_GESTURE,
    val themeMode: String = THEME_SYSTEM,
    val homeTipDismissed: Boolean = false,
    val onboardingDone: Boolean = false,
    val forceShowBubble: Boolean = false,
) {
    val correctionEnabled: Boolean
        get() = correctionMode != CORRECTION_OFF

    companion object {
        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"

        const val BACKEND_API = "api"
        const val BACKEND_LOCAL = "local"

        const val GROQ_BASE_URL = "https://api.groq.com/openai/v1"

        const val PROFILE_FAST = "fast"
        const val PROFILE_ACCURATE = "accurate"

        const val CORRECTION_SMART = "smart"
        const val CORRECTION_STRICT = "strict"
        const val CORRECTION_OFF = "off"

        const val MODE_TOGGLE = "toggle"
        const val MODE_HOLD = "hold"

        const val SIDE_RIGHT = "right"
        const val SIDE_LEFT = "left"

        const val SHAPE_SQUARE = "square"
        const val SHAPE_PILL = "pill"

        const val POS_EDGE = "edge"
        const val POS_CENTER = "center"

        const val CONTROL_GESTURE = "gesture"
        const val CONTROL_BUTTONS = "buttons"

        const val DEFAULT_DICTIONARY =
            "Groq, Whisper, Parakeet, Sherpa-ONNX, Kotlin, Rust, Android, Wispr Flow, Voxtral, API, Linux"

        const val ACTION_CONFIG_CHANGED = "dev.dictadolocal.android.ACTION_CONFIG_CHANGED"
        const val ACTION_TOGGLE_FORCE_BUBBLE = "dev.dictadolocal.android.ACTION_TOGGLE_FORCE_BUBBLE"
        const val ACTION_RETRY_ENTRY = "dev.dictadolocal.android.ACTION_RETRY_ENTRY"
        const val EXTRA_ENTRY_ID = "entry_id"

        private const val FILE_NAME = "config.json"
        private val ioLock = Any()

        fun update(
            context: Context,
            notifyService: Boolean = true,
            transform: (AppConfig) -> AppConfig,
        ): AppConfig = synchronized(ioLock) {
            val next = transform(load(context))
            save(context, next, notifyService = notifyService)
            next
        }

        fun load(context: Context): AppConfig = synchronized(ioLock) {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return AppConfig()
            return try {
                val json = JSONObject(file.readText(Charsets.UTF_8))
                val legacyCorr = if (json.has("correctionEnabled")) {
                    if (json.optBoolean("correctionEnabled", false)) CORRECTION_STRICT else CORRECTION_SMART
                } else {
                    CORRECTION_SMART
                }
                AppConfig(
                    backend = json.optString("backend", BACKEND_LOCAL),
                    apiBaseUrl = json.optString("apiBaseUrl", GROQ_BASE_URL).trimEnd('/').ifEmpty { GROQ_BASE_URL },
                    speedProfile = json.optString("speedProfile", PROFILE_ACCURATE),
                    customSttModel = json.optString("customSttModel", "").trim(),
                    customChatModel = json.optString("customChatModel", "").trim(),
                    customDictionary = json.optString("customDictionary", DEFAULT_DICTIONARY).trim(),
                    language = json.optString("language", "es").ifEmpty { "es" },
                    correctionMode = json.optString("correctionMode", legacyCorr),
                    inputMode = json.optString("inputMode", MODE_TOGGLE),
                    autoInsert = json.optBoolean("autoInsert", true),
                    hapticsEnabled = json.optBoolean("hapticsEnabled", true),
                    retentionDays = json.optInt("retentionDays", 30).coerceAtLeast(0),
                    bubbleSide = json.optString("bubbleSide", SIDE_RIGHT),
                    bubbleYFraction = json.optDouble("bubbleYFraction", 0.56).toFloat().coerceIn(0.12f, 0.86f),
                    bubbleIdleAlpha = json.optDouble("bubbleIdleAlpha", 0.52).toFloat().coerceIn(0.30f, 1.0f),
                    orbShape = json.optString("orbShape", SHAPE_SQUARE),
                    recordPosition = json.optString("recordPosition", POS_EDGE),
                    recordControl = json.optString("recordControl", CONTROL_GESTURE),
                    themeMode = json.optString("themeMode", THEME_SYSTEM),
                    homeTipDismissed = json.optBoolean("homeTipDismissed", false),
                    onboardingDone = json.optBoolean("onboardingDone", false),
                    forceShowBubble = json.optBoolean("forceShowBubble", false),
                )
            } catch (_: Exception) {
                AppConfig()
            }
        }

        fun save(context: Context, config: AppConfig, notifyService: Boolean = true) = synchronized(ioLock) {
            val json = JSONObject().apply {
                put("backend", config.backend)
                put("apiBaseUrl", config.apiBaseUrl.trimEnd('/').ifEmpty { GROQ_BASE_URL })
                put("speedProfile", config.speedProfile)
                put("customSttModel", config.customSttModel.trim())
                put("customChatModel", config.customChatModel.trim())
                put("customDictionary", config.customDictionary.trim())
                put("language", config.language)
                put("correctionMode", config.correctionMode)
                put("inputMode", config.inputMode)
                put("autoInsert", config.autoInsert)
                put("hapticsEnabled", config.hapticsEnabled)
                put("retentionDays", config.retentionDays)
                put("bubbleSide", config.bubbleSide)
                put("bubbleYFraction", config.bubbleYFraction.toDouble())
                put("bubbleIdleAlpha", config.bubbleIdleAlpha.toDouble())
                put("orbShape", config.orbShape)
                put("recordPosition", config.recordPosition)
                put("recordControl", config.recordControl)
                put("themeMode", config.themeMode)
                put("homeTipDismissed", config.homeTipDismissed)
                put("onboardingDone", config.onboardingDone)
                put("forceShowBubble", config.forceShowBubble)
            }
            val file = File(context.filesDir, FILE_NAME)
            val tmp = File(context.filesDir, ".$FILE_NAME.tmp.${android.os.Process.myPid()}")
            tmp.writeText(json.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
            if (notifyService) {
                context.sendBroadcast(
                    Intent(ACTION_CONFIG_CHANGED).setPackage(context.packageName)
                )
            }
        }
    }
}
