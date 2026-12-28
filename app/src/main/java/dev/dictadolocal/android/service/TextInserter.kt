package dev.dictadolocal.android.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import dev.dictadolocal.android.core.HistoryStore

data class InsertResult(
    val state: String,   // HistoryStore.STATE_INSERTED | STATE_PASTED | STATE_CLIPBOARD
    val reason: String? = null,
)

/**
 * Inserción de texto en cascada:
 * 1) ACTION_SET_TEXT en la posición actual del cursor (sin tocar el portapapeles).
 * 2) Si falla o es un WebView/editor conflictivo, copiar y ejecutar ACTION_PASTE.
 * 3) Si ambos fallan, dejar en el portapapeles para pegado manual.
 */
object TextInserter {

    fun insert(
        context: Context,
        targetNode: AccessibilityNodeInfo?,
        text: String,
        autoInsert: Boolean,
    ): InsertResult {
        if (!autoInsert || targetNode == null) {
            copyToClipboard(context, text)
            return InsertResult(
                state = HistoryStore.STATE_CLIPBOARD,
                reason = if (!autoInsert) "Auto-inserción desactivada" else "Campo no disponible"
            )
        }

        val refreshed = try {
            targetNode.refresh()
        } catch (_: Exception) {
            false
        }
        if (!refreshed || !targetNode.isEditable || targetNode.isPassword) {
            copyToClipboard(context, text)
            return InsertResult(HistoryStore.STATE_CLIPBOARD, "El campo ya no tiene foco")
        }

        // En WebViews / Chromium, ACTION_SET_TEXT suele fallar o sobrescribir mal: ir directo a ACTION_PASTE
        val cls = targetNode.className?.toString().orEmpty()
        val isWebView = cls.contains("WebView", ignoreCase = true) ||
            targetNode.packageName?.toString().orEmpty().contains("chrome", ignoreCase = true)

        if (!isWebView && tryDirectSetText(targetNode, text)) {
            return InsertResult(HistoryStore.STATE_INSERTED)
        }

        // Paso 2: portapapeles + ACTION_PASTE
        copyToClipboard(context, text)
        val pasted = try {
            targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (_: Exception) {
            false
        }
        if (pasted) {
            return InsertResult(HistoryStore.STATE_PASTED)
        }

        // Último intento directo si era WebView y ACTION_PASTE falló
        if (isWebView && tryDirectSetText(targetNode, text)) {
            return InsertResult(HistoryStore.STATE_INSERTED)
        }

        return InsertResult(HistoryStore.STATE_CLIPBOARD, "La app bloqueó el pegado automático")
    }

    private fun tryDirectSetText(node: AccessibilityNodeInfo, insertion: String): Boolean {
        return try {
            val rawText = node.text?.toString().orEmpty()
            val hintText = node.hintText?.toString().orEmpty()
            val rawStart = node.textSelectionStart
            val rawEnd = node.textSelectionEnd

            // WhatsApp (WaEditText) a veces expone el placeholder "Mensaje" en node.text con isShowingHintText=false
            val looksLikePlaceholder = node.isShowingHintText ||
                (hintText.isNotEmpty() && rawText == hintText) ||
                (rawStart <= 0 && rawEnd <= 0 && rawText in CHAT_PLACEHOLDERS)
            val current = if (looksLikePlaceholder) "" else rawText

            val start = if (rawStart in 0..current.length) rawStart else current.length
            val end = if (rawEnd in start..current.length) rawEnd else start

            val prefix = current.substring(0, start)
            val suffix = current.substring(end)
            val needsLeadingSpace = prefix.isNotEmpty() && !prefix.last().isWhitespace() &&
                insertion.isNotEmpty() && !insertion.first().isWhitespace() &&
                insertion.first() !in setOf('.', ',', ';', ':', '?', '!', ')')
            val needsTrailingSpace = suffix.isNotEmpty() && !suffix.first().isWhitespace() &&
                insertion.isNotEmpty() && !insertion.last().isWhitespace()

            val piece = buildString {
                if (needsLeadingSpace) append(' ')
                append(insertion)
                if (needsTrailingSpace) append(' ')
            }
            val updated = prefix + piece + suffix
            val cursorPos = prefix.length + piece.length

            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
            if (ok) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursorPos)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursorPos)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            }
            ok
        } catch (_: Exception) {
            false
        }
    }

    fun copyToClipboard(context: Context, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Dictado local", text))
    }

    private val CHAT_PLACEHOLDERS = setOf(
        "Mensaje",
        "Message",
        "Escribe un mensaje",
        "Escribir un mensaje",
        "Type a message",
        "Mensaje…",
        "Message…",
    )
}
