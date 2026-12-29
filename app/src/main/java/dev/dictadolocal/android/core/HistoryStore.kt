package dev.dictadolocal.android.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.text.Normalizer

data class HistoryEntry(
    val id: Long,
    val timestampSec: Double,
    val text: String,
    val state: String,       // inserted | pasted | clipboard | failed
    val reason: String?,
    val destination: String?,
    val durationSec: Double?,
    val raw: String?,
    val audioPath: String?,  // Audio temporal conservado solo si state == "failed"
)

/**
 * Historial en SQLite con modo WAL (acceso concurrente seguro entre UI y servicio).
 * Paridad con dictado_local/history.py: búsqueda sin tildes ni mayúsculas, retención y reintentos.
 */
class HistoryStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.execSQL("PRAGMA synchronous=NORMAL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp REAL NOT NULL,
                text TEXT NOT NULL,
                normalized TEXT NOT NULL,
                state TEXT NOT NULL,
                reason TEXT,
                destination TEXT,
                duration REAL,
                raw TEXT,
                audio_path TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS by_time ON entries(timestamp DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 inicial
    }

    fun add(
        text: String,
        state: String,
        reason: String? = null,
        destination: String? = null,
        durationSec: Double? = null,
        raw: String? = null,
        audioPath: String? = null,
        timestampSec: Double = System.currentTimeMillis() / 1000.0,
    ): Long {
        val values = ContentValues().apply {
            put("timestamp", timestampSec)
            put("text", text)
            put("normalized", normalizeForSearch(text))
            put("state", state)
            put("reason", reason)
            put("destination", destination)
            put("duration", durationSec)
            put("raw", raw)
            put("audio_path", audioPath)
        }
        return writableDatabase.insert("entries", null, values)
    }

    fun updateAfterRetry(
        entryId: Long,
        text: String,
        state: String,
        reason: String? = null,
        raw: String? = null,
    ) {
        val oldAudio = getById(entryId)?.audioPath
        val values = ContentValues().apply {
            put("text", text)
            put("normalized", normalizeForSearch(text))
            put("state", state)
            put("reason", reason)
            put("raw", raw)
            if (state != STATE_FAILED) {
                putNull("audio_path")
            }
        }
        writableDatabase.update("entries", values, "id = ?", arrayOf(entryId.toString()))
        if (state != STATE_FAILED && !oldAudio.isNullOrEmpty()) {
            File(oldAudio).delete()
        }
    }

    fun getById(entryId: Long): HistoryEntry? {
        readableDatabase.rawQuery(
            "SELECT id, timestamp, text, state, reason, destination, duration, raw, audio_path FROM entries WHERE id = ?",
            arrayOf(entryId.toString())
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return cursorToEntry(cursor)
        }
    }

    fun query(search: String = "", limit: Int = 200): List<HistoryEntry> {
        val trimmed = search.trim()
        val sql: String
        val args: Array<String>
        if (trimmed.isNotEmpty()) {
            val escaped = normalizeForSearch(trimmed)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
            sql = "SELECT id, timestamp, text, state, reason, destination, duration, raw, audio_path " +
                "FROM entries WHERE normalized LIKE ? ESCAPE '\\' ORDER BY timestamp DESC LIMIT ?"
            args = arrayOf("%$escaped%", limit.toString())
        } else {
            sql = "SELECT id, timestamp, text, state, reason, destination, duration, raw, audio_path " +
                "FROM entries ORDER BY timestamp DESC LIMIT ?"
            args = arrayOf(limit.toString())
        }

        val result = ArrayList<HistoryEntry>(64)
        readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursorToEntry(cursor))
            }
        }
        return result
    }

    fun delete(entryId: Long) {
        val audio = getById(entryId)?.audioPath
        writableDatabase.delete("entries", "id = ?", arrayOf(entryId.toString()))
        if (!audio.isNullOrEmpty()) {
            File(audio).delete()
        }
    }

    fun clear() {
        readableDatabase.rawQuery(
            "SELECT audio_path FROM entries WHERE audio_path IS NOT NULL",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val path = cursor.getString(0)
                if (!path.isNullOrEmpty()) File(path).delete()
            }
        }
        writableDatabase.delete("entries", null, null)
    }

    fun totalWordCount(): Long {
        var total = 0L
        readableDatabase.rawQuery(
            "SELECT text FROM entries WHERE state != ?",
            arrayOf(STATE_FAILED)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val t = cursor.getString(0)?.trim().orEmpty()
                if (t.isNotEmpty()) {
                    total += t.split(Regex("\\s+")).size
                }
            }
        }
        return total
    }

    fun prune(days: Int) {
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() / 1000.0 - days * 86400.0
        readableDatabase.rawQuery(
            "SELECT audio_path FROM entries WHERE timestamp < ? AND audio_path IS NOT NULL",
            arrayOf(cutoff.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val path = cursor.getString(0)
                if (!path.isNullOrEmpty()) File(path).delete()
            }
        }
        writableDatabase.delete("entries", "timestamp < ?", arrayOf(cutoff.toString()))
    }

    private fun cursorToEntry(c: android.database.Cursor): HistoryEntry = HistoryEntry(
        id = c.getLong(0),
        timestampSec = c.getDouble(1),
        text = c.getString(2),
        state = c.getString(3),
        reason = if (c.isNull(4)) null else c.getString(4),
        destination = if (c.isNull(5)) null else c.getString(5),
        durationSec = if (c.isNull(6)) null else c.getDouble(6),
        raw = if (c.isNull(7)) null else c.getString(7),
        audioPath = if (c.isNull(8)) null else c.getString(8),
    )

    companion object {
        const val DB_NAME = "history.sqlite3"
        const val DB_VERSION = 1

        const val STATE_INSERTED = "inserted"
        const val STATE_PASTED = "pasted"
        const val STATE_CLIPBOARD = "clipboard"
        const val STATE_FAILED = "failed"

        private val DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")

        fun normalizeForSearch(text: String): String {
            val decomposed = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            return DIACRITICS.replace(decomposed, "")
        }
    }
}
