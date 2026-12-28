package dev.dictadolocal.android.core

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

data class DictionaryEntry(
    val term: String,
    val spokenAlias: String = "", // Opcional: "para git" -> "Parakeet" (100 % local, <1 ms)
)

data class SnippetEntry(
    val trigger: String,
    val expansion: String,
)

enum class AppCategory(val id: String, val label: String, val subtitle: String) {
    PERSONAL("personal", "Personal", "WhatsApp, Telegram, Instagram, SMS"),
    WORK("work", "Trabajo", "Slack, Teams, Discord, Notion"),
    EMAIL("email", "Correo", "Gmail, Outlook, Thunderbird"),
    OTHER("other", "Otros", "Resto de aplicaciones");

    companion object {
        fun fromId(id: String): AppCategory = entries.firstOrNull { it.id == id } ?: OTHER

        fun forPackage(pkg: String?): AppCategory {
            val p = pkg?.lowercase().orEmpty()
            return when {
                p.contains("whatsapp") || p.contains("telegram") || p.contains("instagram") ||
                    p.contains("messenger") || p.contains("signal") || p.contains("messaging") ||
                    p.contains("mms") -> PERSONAL
                p.contains("slack") || p.contains("teams") || p.contains("discord") ||
                    p.contains("notion") || p.contains("jira") || p.contains("linear") ||
                    p.contains("github") -> WORK
                p.contains("gm") && p.contains("google") || p.contains("outlook") ||
                    p.contains("mail") || p.contains("thunderbird") || p.contains("k9") -> EMAIL
                else -> OTHER
            }
        }
    }
}

enum class WritingStyle(
    val id: String,
    val label: String,
    val description: String,
    val preview: String,
) {
    FORMAL(
        "formal",
        "Formal",
        "Mayúsculas, tildes y puntuación completa",
        "Hola, mañana revisaremos el informe antes de enviarlo. ¿Te parece bien a las 10:00?"
    ),
    NATURAL(
        "natural",
        "Natural",
        "Limpio y fluido, sin rigidez",
        "Hola, mañana revisamos el informe antes de enviarlo. ¿Te viene bien a las 10?"
    ),
    CASUAL(
        "casual",
        "Casual",
        "Cercano, sin punto final en mensajes breves",
        "hey, mañana miramos el informe antes de mandarlo, ¿te va bien a las 10?"
    ),
    LITERAL(
        "literal",
        "Literal",
        "Sin reescritura, solo limpieza de muletillas",
        "Mañana revisamos el informe antes de enviarlo te viene bien a las diez"
    );

    companion object {
        fun fromId(id: String): WritingStyle = entries.firstOrNull { it.id == id } ?: NATURAL
    }
}

data class StyleConfig(
    val personal: WritingStyle = WritingStyle.CASUAL,
    val work: WritingStyle = WritingStyle.NATURAL,
    val email: WritingStyle = WritingStyle.FORMAL,
    val other: WritingStyle = WritingStyle.NATURAL,
) {
    fun forCategory(cat: AppCategory): WritingStyle = when (cat) {
        AppCategory.PERSONAL -> personal
        AppCategory.WORK -> work
        AppCategory.EMAIL -> email
        AppCategory.OTHER -> other
    }

    fun withCategory(cat: AppCategory, style: WritingStyle): StyleConfig = when (cat) {
        AppCategory.PERSONAL -> copy(personal = style)
        AppCategory.WORK -> copy(work = style)
        AppCategory.EMAIL -> copy(email = style)
        AppCategory.OTHER -> copy(other = style)
    }
}

/**
 * Almacenamiento multiproceso (escritura atómica en JSON) para:
 * - Diccionario personal + alias fonéticos deterministas.
 * - Snippets (atajos de voz locales en <1 ms).
 * - Estilos de escritura en español por categoría de aplicación.
 */
object UserDataStore {
    private const val DICT_FILE = "dictionary.json"
    private const val SNIPPETS_FILE = "snippets.json"
    private const val STYLE_FILE = "styles.json"
    private val DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")

    private val DEFAULT_DICT = listOf(
        DictionaryEntry("Groq", "grok"),
        DictionaryEntry("Parakeet", "para git"),
        DictionaryEntry("Kotlin", "codling"),
        DictionaryEntry("Sherpa-ONNX"),
        DictionaryEntry("Whisper"),
        DictionaryEntry("Wispr Flow"),
        DictionaryEntry("Voxtral", "boxtal"),
        DictionaryEntry("Rust"),
        DictionaryEntry("Android"),
    )

    // --- Diccionario --------------------------------------------------------

    fun loadDictionary(context: Context): List<DictionaryEntry> {
        val file = File(context.filesDir, DICT_FILE)
        if (!file.exists()) return DEFAULT_DICT
        return try {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            val list = ArrayList<DictionaryEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val term = obj.optString("term", "").trim()
                if (term.isNotEmpty()) {
                    list.add(DictionaryEntry(term, obj.optString("alias", "").trim()))
                }
            }
            list
        } catch (_: Exception) {
            DEFAULT_DICT
        }
    }

    fun saveDictionary(context: Context, entries: List<DictionaryEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            if (e.term.isBlank()) continue
            arr.put(JSONObject().put("term", e.term.trim()).put("alias", e.spokenAlias.trim()))
        }
        atomicWrite(File(context.filesDir, DICT_FILE), arr.toString(2))
        notifyChanged(context)
    }

    fun dictionaryAsPrompt(entries: List<DictionaryEntry>): String =
        entries.joinToString(", ") { it.term }.take(380)

    fun applyDictionaryAliases(text: String, entries: List<DictionaryEntry>): String {
        var out = text
        for (entry in entries) {
            val alias = entry.spokenAlias.trim()
            if (alias.isEmpty()) continue
            val pattern = Regex("(?iu)\\b${Regex.escape(alias)}\\b")
            out = pattern.replace(out, Regex.escapeReplacement(entry.term))
        }
        return out
    }

    // --- Snippets -----------------------------------------------------------

    fun loadSnippets(context: Context): List<SnippetEntry> {
        val file = File(context.filesDir, SNIPPETS_FILE)
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            val list = ArrayList<SnippetEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val trig = obj.optString("trigger", "").trim()
                val exp = obj.optString("expansion", "").trim()
                if (trig.isNotEmpty() && exp.isNotEmpty()) {
                    list.add(SnippetEntry(trig, exp))
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveSnippets(context: Context, entries: List<SnippetEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            if (e.trigger.isBlank() || e.expansion.isBlank()) continue
            arr.put(JSONObject().put("trigger", e.trigger.trim()).put("expansion", e.expansion.trim()))
        }
        atomicWrite(File(context.filesDir, SNIPPETS_FILE), arr.toString(2))
        notifyChanged(context)
    }

    /**
     * Expansión de snippets 100 % local (<1 ms), insensible a tildes y mayúsculas.
     */
    fun applySnippets(text: String, snippets: List<SnippetEntry>): String {
        if (snippets.isEmpty() || text.isBlank()) return text
        val normText = normalize(text).trim().trimEnd('.', ',', '!', '?')
        // 1) Coincidencia exacta de toda la frase dictada
        for (s in snippets) {
            if (normText == normalize(s.trigger).trim()) {
                return s.expansion
            }
        }
        // 2) Reemplazo dentro de la frase (más largos primero)
        var out = text
        for (s in snippets.sortedByDescending { it.trigger.length }) {
            val regex = buildAccentInsensitiveWordRegex(s.trigger)
            out = regex.replace(out, Regex.escapeReplacement(s.expansion))
        }
        return out
    }

    // --- Estilos ------------------------------------------------------------

    fun loadStyles(context: Context): StyleConfig {
        val file = File(context.filesDir, STYLE_FILE)
        if (!file.exists()) return StyleConfig()
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            StyleConfig(
                personal = WritingStyle.fromId(json.optString("personal", WritingStyle.CASUAL.id)),
                work = WritingStyle.fromId(json.optString("work", WritingStyle.NATURAL.id)),
                email = WritingStyle.fromId(json.optString("email", WritingStyle.FORMAL.id)),
                other = WritingStyle.fromId(json.optString("other", WritingStyle.NATURAL.id)),
            )
        } catch (_: Exception) {
            StyleConfig()
        }
    }

    fun saveStyles(context: Context, cfg: StyleConfig) {
        val json = JSONObject().apply {
            put("personal", cfg.personal.id)
            put("work", cfg.work.id)
            put("email", cfg.email.id)
            put("other", cfg.other.id)
        }
        atomicWrite(File(context.filesDir, STYLE_FILE), json.toString(2))
        notifyChanged(context)
    }

    /**
     * Formato determinista local (útil incluso en modo 100 % offline con Parakeet).
     */
    fun applyLocalStyle(text: String, style: WritingStyle): String {
        val t = text.trim()
        if (t.isEmpty()) return t
        return when (style) {
            WritingStyle.CASUAL -> {
                // En mensajes cortos casuales, quitar punto final solitario para sonar natural en chat
                val singleSentence = t.count { it == '.' } == 1 && t.endsWith(".") && !t.endsWith("...")
                if (singleSentence && t.length <= 120) t.dropLast(1) else t
            }
            else -> t
        }
    }

    private fun normalize(s: String): String =
        DIACRITICS.replace(Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD), "")

    private fun buildAccentInsensitiveWordRegex(phrase: String): Regex {
        val norm = normalize(phrase).trim()
        val sb = StringBuilder("(?iu)\\b")
        for (ch in norm) {
            when (ch) {
                'a' -> sb.append("[aáàäâ]")
                'e' -> sb.append("[eéèëê]")
                'i' -> sb.append("[iíìïî]")
                'o' -> sb.append("[oóòöô]")
                'u' -> sb.append("[uúùüû]")
                'n' -> sb.append("[nñ]")
                ' ' -> sb.append("\\s+")
                else -> sb.append(Regex.escape(ch.toString()))
            }
        }
        sb.append("\\b")
        return Regex(sb.toString())
    }

    private fun atomicWrite(file: File, content: String) {
        val tmp = File(file.parentFile, ".${file.name}.tmp.${android.os.Process.myPid()}")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun notifyChanged(context: Context) {
        context.sendBroadcast(Intent(AppConfig.ACTION_CONFIG_CHANGED).setPackage(context.packageName))
    }
}
