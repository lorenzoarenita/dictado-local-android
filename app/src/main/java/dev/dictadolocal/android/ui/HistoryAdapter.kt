package dev.dictadolocal.android.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import dev.dictadolocal.android.core.HistoryEntry
import dev.dictadolocal.android.core.HistoryStore
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

sealed class HistoryRow {
    data class DayHeader(val label: String) : HistoryRow()
    data class Item(val entry: HistoryEntry) : HistoryRow()
}

/**
 * Filas minimalistas de historial:
 * - Tocar la fila copia el texto al portapapeles.
 * - Mantener pulsado (o tocar ×) borra la entrada.
 * - Solo muestra enlaces discretos si hay original o reintento pendiente.
 */
class HistoryAdapter(
    private var p: Palette,
    private val onCopy: (HistoryEntry) -> Unit,
    private val onRetry: (HistoryEntry) -> Unit,
    private val onDelete: (HistoryEntry) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val rows = ArrayList<HistoryRow>()
    private val expandedRawIds = HashSet<Long>()
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dayFmt = SimpleDateFormat("EEEE, d 'de' MMMM", Locale.getDefault())

    fun submit(entries: List<HistoryEntry>) {
        rows.clear()
        var lastDayKey = ""
        val cal = Calendar.getInstance()
        val today = dayKey(cal)
        cal.add(Calendar.DAY_OF_YEAR, -1)
        val yesterday = dayKey(cal)

        for (entry in entries) {
            val itemCal = Calendar.getInstance().apply {
                timeInMillis = (entry.timestampSec * 1000.0).toLong()
            }
            val key = dayKey(itemCal)
            if (key != lastDayKey) {
                lastDayKey = key
                val label = when (key) {
                    today -> "Hoy"
                    yesterday -> "Ayer"
                    else -> dayFmt.format(itemCal.time).replaceFirstChar { it.uppercase() }
                }
                rows.add(HistoryRow.DayHeader(label))
            }
            rows.add(HistoryRow.Item(entry))
        }
        notifyDataSetChanged()
    }

    private fun dayKey(cal: Calendar): String =
        "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.DAY_OF_YEAR)}"

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is HistoryRow.DayHeader -> TYPE_HEADER
        is HistoryRow.Item -> TYPE_ITEM
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        if (viewType == TYPE_HEADER) {
            val tv = UiKit.label(ctx, p, "", 12f, muted = true).apply {
                setPadding(UiKit.dp(ctx, 2f), UiKit.dp(ctx, 14f), UiKit.dp(ctx, 2f), UiKit.dp(ctx, 6f))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            return HeaderVH(tv)
        }
        return ItemVH(ctx)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is HistoryRow.DayHeader -> (holder as HeaderVH).title.text = row.label
            is HistoryRow.Item -> (holder as ItemVH).bind(row.entry)
        }
    }

    private class HeaderVH(val title: TextView) : RecyclerView.ViewHolder(title)

    private inner class ItemVH(ctx: Context) : RecyclerView.ViewHolder(UiKit.card(ctx, p)) {
        private val root = itemView as LinearLayout
        private val metaView = UiKit.label(ctx, p, "", 11.5f, muted = true)
        private val deleteGlyph = UiKit.label(ctx, p, "×", 18f, muted = true).apply {
            setPadding(UiKit.dp(ctx, 10f), 0, UiKit.dp(ctx, 2f), 0)
        }
        private val bodyView = UiKit.label(ctx, p, "", 15f, muted = false)
        private val rawView = UiKit.label(ctx, p, "", 12.5f, muted = true).apply {
            visibility = View.GONE
            setPadding(0, UiKit.dp(ctx, 6f), 0, 0)
        }
        private val footerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(ctx, 8f), 0, 0)
            visibility = View.GONE
        }
        private val rawLink = UiKit.label(ctx, p, "Ver original", 12.5f, muted = false).apply {
            setTextColor(p.accent)
            setPadding(0, UiKit.dp(ctx, 2f), UiKit.dp(ctx, 16f), UiKit.dp(ctx, 2f))
        }
        private val retryPill = UiKit.badge(ctx, "Reintentar", p.accentSoft, p.accent)

        init {
            root.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(ctx, 8f) }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(metaView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(deleteGlyph)
            }
            root.addView(topRow)
            root.addView(UiKit.spacer(ctx, 4f))
            root.addView(bodyView)
            root.addView(rawView)
            footerRow.addView(rawLink)
            footerRow.addView(retryPill)
            root.addView(footerRow)
        }

        fun bind(entry: HistoryEntry) {
            val timeStr = timeFmt.format(Date((entry.timestampSec * 1000.0).toLong()))
            val durStr = entry.durationSec?.let { String.format(Locale.US, "%.1fs", it) }
            val metaParts = listOfNotNull(timeStr, entry.destination, durStr)
            metaView.text = metaParts.joinToString(" · ")
            metaView.setTextColor(if (entry.state == HistoryStore.STATE_FAILED) p.error else p.muted)

            if (entry.state == HistoryStore.STATE_FAILED) {
                bodyView.text = entry.reason ?: "Error al transcribir"
                bodyView.setTextColor(p.error)
                root.setOnClickListener(null)
            } else {
                bodyView.text = entry.text
                bodyView.setTextColor(p.text)
                root.setOnClickListener { onCopy(entry) }
            }

            deleteGlyph.setOnClickListener { onDelete(entry) }

            val canRetry = entry.state == HistoryStore.STATE_FAILED && !entry.audioPath.isNullOrEmpty()
            val hasRaw = !entry.raw.isNullOrEmpty() && entry.raw != entry.text

            retryPill.visibility = if (canRetry) View.VISIBLE else View.GONE
            retryPill.setOnClickListener { onRetry(entry) }

            rawLink.visibility = if (hasRaw) View.VISIBLE else View.GONE
            val showRaw = hasRaw && entry.id in expandedRawIds
            rawView.visibility = if (showRaw) View.VISIBLE else View.GONE
            if (showRaw) rawView.text = "Original: ${entry.raw}"
            rawLink.text = if (showRaw) "Ocultar original" else "Ver original"
            rawLink.setOnClickListener {
                if (!expandedRawIds.add(entry.id)) expandedRawIds.remove(entry.id)
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
            }

            footerRow.visibility = if (canRetry || hasRaw) View.VISIBLE else View.GONE
        }
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ITEM = 1
    }
}
