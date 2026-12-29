package dev.dictadolocal.android.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.service.quicksettings.TileService
import android.widget.Switch
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.dictadolocal.android.core.AppCategory
import dev.dictadolocal.android.core.AppConfig
import dev.dictadolocal.android.core.DictionaryEntry
import dev.dictadolocal.android.core.HistoryStore
import dev.dictadolocal.android.core.ParakeetModelManager
import dev.dictadolocal.android.core.ParakeetModelManager.DownloadPhase
import dev.dictadolocal.android.core.ParakeetModelManager.DownloadState
import dev.dictadolocal.android.core.SecureKeyStore
import dev.dictadolocal.android.core.SnippetEntry
import dev.dictadolocal.android.core.UserDataStore
import dev.dictadolocal.android.core.WritingStyle
import dev.dictadolocal.android.service.DictationAccessibilityService
import dev.dictadolocal.android.service.ParakeetDownloadService
import dev.dictadolocal.android.service.QuickTileService
import dev.dictadolocal.android.service.TextInserter
import java.util.Locale

/**
 * Interfaz limpia con 4 secciones principales (Inicio, Diccionario, Estilo, Snippets)
 * y Ajustes accesible desde la cabecera superior.
 */
class MainActivity : Activity() {

    private enum class Section { HOME, DICTIONARY, STYLE, SNIPPETS, SETTINGS }

    private lateinit var p: Palette
    private lateinit var historyStore: HistoryStore
    private lateinit var contentHost: FrameLayout
    private lateinit var headerTitle: TextView
    private lateinit var headerActionBtn: Button
    private lateinit var navBar: LinearLayout
    private lateinit var navDivider: View
    private val navTabs = LinkedHashMap<Section, TextView>()

    private var historyAdapter: HistoryAdapter? = null
    private var searchInput: EditText? = null
    private var emptyHistoryLabel: TextView? = null
    private var permissionBanner: TextView? = null

    private var currentSection = Section.HOME
    private var selectedStyleCategory = AppCategory.PERSONAL
    private var parakeetStateListener: ((DownloadState) -> Unit)? = null
    private var forceBubbleSwitch: Switch? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val cfg = AppConfig.load(this)
        if (!cfg.onboardingDone) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }

        p = UiKit.palette(this, cfg.themeMode)
        UiKit.applySystemBars(this, p)

        historyStore = HistoryStore(this)
        historyStore.prune(cfg.retentionDays)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                }
                insets
            }
        }

        // Cabecera limpia
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = UiKit.dp(this@MainActivity, 18f)
            setPadding(pad, UiKit.dp(this@MainActivity, 14f), pad, UiKit.dp(this@MainActivity, 10f))
        }
        headerTitle = UiKit.title(this, p, "Dictado local", 21f).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerActionBtn = UiKit.secondaryButton(this, p, "Ajustes") {
            if (currentSection == Section.SETTINGS) showSection(Section.HOME) else showSection(Section.SETTINGS)
        }
        header.addView(headerTitle)
        header.addView(headerActionBtn)
        root.addView(header)

        // Banner discreto solo si falta permiso o clave/modelo
        permissionBanner = UiKit.label(this, p, "", 13f).apply {
            setTextColor(p.amber)
            background = UiKit.roundedBg(this@MainActivity, p.surface, 10f, p.amber)
            val pad = UiKit.dp(this@MainActivity, 12f)
            setPadding(pad, UiKit.dp(this@MainActivity, 8f), pad, UiKit.dp(this@MainActivity, 8f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                val m = UiKit.dp(this@MainActivity, 18f)
                setMargins(m, 0, m, UiKit.dp(this@MainActivity, 8f))
            }
            visibility = View.GONE
            setOnClickListener {
                startActivity(Intent(this@MainActivity, OnboardingActivity::class.java))
            }
        }
        root.addView(permissionBanner)

        contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(contentHost)

        // Barra inferior minimalista (4 secciones)
        navDivider = UiKit.divider(this, p)
        root.addView(navDivider)
        navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(p.surface)
            setPadding(0, UiKit.dp(this@MainActivity, 8f), 0, UiKit.dp(this@MainActivity, 10f))
        }
        listOf(
            Section.HOME to "Inicio",
            Section.DICTIONARY to "Diccionario",
            Section.STYLE to "Estilo",
            Section.SNIPPETS to "Snippets",
        ).forEach { (sec, label) ->
            val tv = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, UiKit.dp(this@MainActivity, 6f), 0, UiKit.dp(this@MainActivity, 6f))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { showSection(sec) }
            }
            navTabs[sec] = tv
            navBar.addView(tv)
        }
        root.addView(navBar)

        setContentView(root)
        val openSettings = intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true
        showSection(if (openSettings) Section.SETTINGS else Section.HOME)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true) {
            showSection(Section.SETTINGS)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::historyStore.isInitialized) return
        updatePermissionBanner()
        if (currentSection == Section.HOME) reloadHistory()
        if (currentSection == Section.SETTINGS) {
            val latest = AppConfig.load(this)
            forceBubbleSwitch?.let { sw ->
                if (sw.isChecked != latest.forceShowBubble) {
                    sw.isChecked = latest.forceShowBubble
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (currentSection != Section.HOME) {
            showSection(Section.HOME)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        detachParakeetListener()
        if (::historyStore.isInitialized) historyStore.close()
        super.onDestroy()
    }

    private fun detachParakeetListener() {
        parakeetStateListener?.let { ParakeetModelManager.removeListener(it) }
        parakeetStateListener = null
    }

    private fun updatePermissionBanner() {
        val banner = permissionBanner ?: return
        val missing = ArrayList<String>(3)
        if (!PermissionUtils.hasMicPermission(this)) missing.add("Micrófono")
        if (!PermissionUtils.isAccessibilityEnabled(this)) {
            missing.add("Accesibilidad")
        } else if (!DictationAccessibilityService.isRunning) {
            missing.add("Reactivar accesibilidad")
        }
        val cfg = AppConfig.load(this)
        if (cfg.backend == AppConfig.BACKEND_LOCAL) {
            if (!ParakeetModelManager.isInstalled(this) && !ParakeetModelManager.isDownloading) {
                missing.add("Modelo Parakeet")
            }
        } else {
            if (!SecureKeyStore.hasApiKey(this)) missing.add("Clave API")
        }
        if (missing.isEmpty()) {
            banner.visibility = View.GONE
        } else {
            banner.text = "Falta: ${missing.joinToString(", ")} · Configurar"
            banner.visibility = View.VISIBLE
        }
    }

    private fun showSection(section: Section) {
        currentSection = section
        val inSettings = section == Section.SETTINGS
        headerTitle.text = when (section) {
            Section.HOME -> "Dictado local"
            Section.DICTIONARY -> "Diccionario"
            Section.STYLE -> "Estilo"
            Section.SNIPPETS -> "Snippets"
            Section.SETTINGS -> "Ajustes"
        }
        headerActionBtn.text = if (inSettings) "Volver" else "Ajustes"
        navBar.visibility = if (inSettings) View.GONE else View.VISIBLE
        navDivider.visibility = if (inSettings) View.GONE else View.VISIBLE

        navTabs.forEach { (sec, tv) ->
            val active = sec == section
            tv.setTextColor(if (active) p.accent else p.muted)
            tv.setTypeface(Typeface.SANS_SERIF, if (active) Typeface.BOLD else Typeface.NORMAL)
        }

        detachParakeetListener()
        forceBubbleSwitch = null
        contentHost.removeAllViews()
        val view = when (section) {
            Section.HOME -> buildHomeView()
            Section.DICTIONARY -> buildDictionaryView()
            Section.STYLE -> buildStyleView()
            Section.SNIPPETS -> buildSnippetsView()
            Section.SETTINGS -> buildSettingsView()
        }
        contentHost.addView(view)
        if (section == Section.HOME) reloadHistory()
    }

    // --- 1. INICIO (Portada + estadísticas + historial) ---------------------

    private fun buildHomeView(): View {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@MainActivity, 18f)
            setPadding(pad, 0, pad, 0)
        }

        // Tarjeta de estadísticas (palabras + tiempo ahorrado)
        val words = historyStore.totalWordCount()
        if (words > 0L) {
            val minsSaved = ((words / 38.0) - (words / 140.0)).coerceAtLeast(0.0)
            val statsCard = UiKit.card(this, p).apply {
                val left = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(UiKit.title(this@MainActivity, p, String.format(Locale.getDefault(), "%,d palabras", words), 20f))
                    if (minsSaved >= 1.0) {
                        addView(
                            UiKit.label(
                                this@MainActivity,
                                p,
                                String.format(Locale.getDefault(), "~%.0f min ahorrados", minsSaved),
                                12.5f,
                                muted = true
                            )
                        )
                    }
                }
                addView(left)
            }
            layout.addView(statsCard)
        }

        val search = UiKit.input(this, p, "Buscar…", password = false).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    reloadHistory()
                }
            })
        }
        searchInput = search
        layout.addView(search)
        layout.addView(UiKit.spacer(this, 8f))

        val empty = UiKit.label(
            this,
            p,
            "Sin dictados",
            14f,
            muted = true
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@MainActivity, 52f), 0, 0)
            visibility = View.GONE
        }
        emptyHistoryLabel = empty
        layout.addView(empty)

        val adapter = HistoryAdapter(
            p = p,
            onCopy = { entry ->
                TextInserter.copyToClipboard(this, entry.text)
                Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show()
            },
            onRetry = { entry ->
                sendBroadcast(
                    Intent(AppConfig.ACTION_RETRY_ENTRY)
                        .setPackage(packageName)
                        .putExtra(AppConfig.EXTRA_ENTRY_ID, entry.id)
                )
                Toast.makeText(this, "Reintentando…", Toast.LENGTH_SHORT).show()
            },
            onDelete = { entry ->
                historyStore.delete(entry.id)
                reloadHistory()
            }
        )
        historyAdapter = adapter

        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            this.adapter = adapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        layout.addView(recycler)
        return layout
    }

    private fun reloadHistory() {
        val adapter = historyAdapter ?: return
        val q = searchInput?.text?.toString().orEmpty()
        val items = historyStore.query(q, limit = 200)
        adapter.submit(items)
        emptyHistoryLabel?.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    // --- 2. DICCIONARIO (palabras + alias fonéticos 100 % locales) ----------

    private fun buildDictionaryView(): View {
        var entries = UserDataStore.loadDictionary(this).toMutableList()
        var query = ""

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@MainActivity, 18f)
            setPadding(pad, 0, pad, 0)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun renderList() {
            listHost.removeAllViews()
            val filtered = if (query.isBlank()) entries else entries.filter {
                it.term.contains(query, ignoreCase = true) || it.spokenAlias.contains(query, ignoreCase = true)
            }
            if (filtered.isEmpty()) {
                listHost.addView(UiKit.label(this, p, "Sin palabras", 14f, muted = true).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, UiKit.dp(this@MainActivity, 40f), 0, 0)
                })
                return
            }
            val card = UiKit.card(this, p)
            filtered.forEachIndexed { idx, item ->
                if (idx > 0) card.addView(UiKit.divider(this, p))
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, UiKit.dp(this@MainActivity, 10f), 0, UiKit.dp(this@MainActivity, 10f))
                    val col = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        addView(UiKit.label(this@MainActivity, p, item.term, 15f))
                        if (item.spokenAlias.isNotEmpty()) {
                            addView(UiKit.label(this@MainActivity, p, "${item.spokenAlias} → ${item.term}", 12f, muted = true))
                        }
                    }
                    val del = UiKit.label(this@MainActivity, p, "×", 20f, muted = true).apply {
                        setPadding(UiKit.dp(this@MainActivity, 12f), 0, UiKit.dp(this@MainActivity, 2f), 0)
                        setOnClickListener {
                            entries.remove(item)
                            UserDataStore.saveDictionary(this@MainActivity, entries)
                            renderList()
                        }
                    }
                    addView(col)
                    addView(del)
                }
                card.addView(row)
            }
            listHost.addView(card)
        }

        val search = UiKit.input(this, p, "Buscar palabra…", password = false).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(this@MainActivity, 8f)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    renderList()
                }
            })
        }
        val addBtn = UiKit.primaryButton(this, p, "+ Añadir") {
            showAddDictionaryDialog { entry ->
                entries.add(0, entry)
                UserDataStore.saveDictionary(this, entries)
                renderList()
            }
        }
        topRow.addView(search)
        topRow.addView(addBtn)
        root.addView(topRow)
        root.addView(UiKit.spacer(this, 10f))

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(listHost)
        }
        root.addView(scroll)
        renderList()
        return root
    }

    private fun showAddDictionaryDialog(onAdd: (DictionaryEntry) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@MainActivity, 18f)
            setPadding(pad, pad, pad, 0)
        }
        val termIn = UiKit.input(this, p, "Palabra", password = false)
        val aliasIn = UiKit.input(this, p, "Alias (opcional)", password = false)
        box.addView(termIn)
        box.addView(UiKit.spacer(this, 10f))
        box.addView(aliasIn)

        AlertDialog.Builder(this)
            .setTitle("Añadir al diccionario")
            .setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val term = termIn.text.toString().trim()
                if (term.isNotEmpty()) {
                    onAdd(DictionaryEntry(term, aliasIn.text.toString().trim()))
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // --- 3. ESTILO (en español y por categoría de app) ----------------------

    private fun buildStyleView(): View {
        var styles = UserDataStore.loadStyles(this)
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@MainActivity, 18f)
            setPadding(pad, 0, pad, UiKit.dp(this@MainActivity, 24f))
        }

        // Selector horizontal de categoría de app
        val catRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val catSub = UiKit.label(this, p, "", 12.5f, muted = true)
        val optionsHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun renderStyles() {
            catRow.removeAllViews()
            AppCategory.entries.forEach { cat ->
                val active = cat == selectedStyleCategory
                val pill = TextView(this).apply {
                    text = cat.label
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(Typeface.SANS_SERIF, if (active) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (active) Color.WHITE else p.text)
                    background = UiKit.roundedBg(
                        this@MainActivity,
                        if (active) p.accent else p.elevated,
                        10f,
                        if (active) 0 else p.border
                    )
                    setPadding(UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 9f), UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 9f))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = if (cat != AppCategory.OTHER) UiKit.dp(this@MainActivity, 6f) else 0
                    }
                    setOnClickListener {
                        selectedStyleCategory = cat
                        renderStyles()
                    }
                }
                catRow.addView(pill)
            }

            catSub.text = selectedStyleCategory.subtitle

            optionsHost.removeAllViews()
            val activeStyle = styles.forCategory(selectedStyleCategory)
            WritingStyle.entries.forEach { style ->
                val selected = style == activeStyle
                val card = UiKit.card(this, p).apply {
                    background = UiKit.roundedBg(
                        this@MainActivity,
                        if (selected) p.accentSoft else p.surface,
                        14f,
                        if (selected) p.accent else p.border
                    )
                    val top = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(UiKit.title(this@MainActivity, p, style.label, 15.5f).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        if (selected) {
                            addView(UiKit.badge(this@MainActivity, "Activo", p.accent, Color.WHITE))
                        }
                    }
                    addView(top)
                    addView(UiKit.spacer(this@MainActivity, 3f))
                    addView(UiKit.label(this@MainActivity, p, style.description, 12.5f, muted = true))
                    if (selected) {
                        addView(UiKit.spacer(this@MainActivity, 10f))
                        addView(UiKit.label(this@MainActivity, p, "«${style.preview}»", 13.5f).apply {
                            background = UiKit.roundedBg(this@MainActivity, p.surface, 10f, p.border)
                            val pad = UiKit.dp(this@MainActivity, 10f)
                            setPadding(pad, pad, pad, pad)
                        })
                    }
                    setOnClickListener {
                        styles = styles.withCategory(selectedStyleCategory, style)
                        UserDataStore.saveStyles(this@MainActivity, styles)
                        renderStyles()
                    }
                }
                optionsHost.addView(card)
            }
        }

        col.addView(catRow)
        col.addView(UiKit.spacer(this, 8f))
        col.addView(catSub)
        col.addView(UiKit.spacer(this, 12f))
        col.addView(optionsHost)
        scroll.addView(col)
        renderStyles()
        return scroll
    }

    // --- 4. SNIPPETS (atajos de voz 100 % locales en <1 ms) -----------------

    private fun buildSnippetsView(): View {
        var snippets = UserDataStore.loadSnippets(this).toMutableList()
        var query = ""

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@MainActivity, 18f)
            setPadding(pad, 0, pad, 0)
        }
        val listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun renderList() {
            listHost.removeAllViews()
            val filtered = if (query.isBlank()) snippets else snippets.filter {
                it.trigger.contains(query, ignoreCase = true) || it.expansion.contains(query, ignoreCase = true)
            }
            if (filtered.isEmpty()) {
                listHost.addView(
                    UiKit.label(
                        this,
                        p,
                        "Sin snippets",
                        14f,
                        muted = true
                    ).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, UiKit.dp(this@MainActivity, 44f), 0, 0)
                    }
                )
                return
            }
            filtered.forEach { item ->
                val card = UiKit.card(this, p)
                val top = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(UiKit.badge(this@MainActivity, item.trigger, p.accentSoft, p.accent))
                    addView(View(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                    addView(UiKit.label(this@MainActivity, p, "×", 20f, muted = true).apply {
                        setPadding(UiKit.dp(this@MainActivity, 10f), 0, 0, 0)
                        setOnClickListener {
                            snippets.remove(item)
                            UserDataStore.saveSnippets(this@MainActivity, snippets)
                            renderList()
                        }
                    })
                }
                card.addView(top)
                card.addView(UiKit.spacer(this, 6f))
                card.addView(UiKit.label(this, p, item.expansion, 14f))
                listHost.addView(card)
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val search = UiKit.input(this, p, "Buscar snippet…", password = false).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(this@MainActivity, 8f)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    renderList()
                }
            })
        }
        val addBtn = UiKit.primaryButton(this, p, "+ Añadir") {
            showAddSnippetDialog { entry ->
                snippets.add(0, entry)
                UserDataStore.saveSnippets(this, snippets)
                renderList()
            }
        }
        topRow.addView(search)
        topRow.addView(addBtn)
        root.addView(topRow)
        root.addView(UiKit.spacer(this, 10f))

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(listHost)
        }
        root.addView(scroll)
        renderList()
        return root
    }

    private fun showAddSnippetDialog(onAdd: (SnippetEntry) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@MainActivity, 18f)
            setPadding(pad, pad, pad, 0)
        }
        val trigIn = UiKit.input(this, p, "Frase", password = false)
        val expIn = UiKit.input(this, p, "Texto", password = false).apply { isSingleLine = false }
        box.addView(trigIn)
        box.addView(UiKit.spacer(this, 10f))
        box.addView(expIn)

        AlertDialog.Builder(this)
            .setTitle("Nuevo snippet")
            .setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val t = trigIn.text.toString().trim()
                val e = expIn.text.toString().trim()
                if (t.isNotEmpty() && e.isNotEmpty()) {
                    onAdd(SnippetEntry(t, e))
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // --- 5. AJUSTES ---------------------------------------------------------

    private fun buildSettingsView(): View {
        val cfg = AppConfig.load(this)
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@MainActivity, 18f)
            setPadding(pad, UiKit.dp(this@MainActivity, 4f), pad, UiKit.dp(this@MainActivity, 28f))
        }

        // Apariencia y orbe
        val lookCard = UiKit.card(this, p)
        lookCard.addView(UiKit.title(this, p, "Apariencia y orbe", 15.5f))
        lookCard.addView(UiKit.spacer(this, 10f))

        lookCard.addView(UiKit.label(this, p, "Tema", 12.5f, muted = true))
        val themeValues = listOf(AppConfig.THEME_SYSTEM, AppConfig.THEME_LIGHT, AppConfig.THEME_DARK)
        val themeLabels = listOf("Sistema", "Claro", "Oscuro")
        lookCard.addView(buildSpinner(themeLabels, themeValues.indexOf(cfg.themeMode).coerceAtLeast(0)) { idx ->
            AppConfig.update(this, notifyService = true) { it.copy(themeMode = themeValues[idx]) }
            recreate()
        })
        lookCard.addView(UiKit.spacer(this, 10f))

        lookCard.addView(UiKit.label(this, p, "Forma del orbe", 12.5f, muted = true))
        val shapeValues = listOf(AppConfig.SHAPE_SQUARE, AppConfig.SHAPE_PILL)
        val shapeLabels = listOf("Cuadrado", "Píldora")
        lookCard.addView(buildSpinner(shapeLabels, shapeValues.indexOf(cfg.orbShape).coerceAtLeast(0)) { idx ->
            AppConfig.update(this, notifyService = true) { it.copy(orbShape = shapeValues[idx]) }
        })
        lookCard.addView(UiKit.spacer(this, 10f))

        lookCard.addView(UiKit.label(this, p, "Control al grabar", 12.5f, muted = true))
        val ctrlValues = listOf(AppConfig.CONTROL_GESTURE, AppConfig.CONTROL_BUTTONS)
        val ctrlLabels = listOf(
            "Gestos (↑ enviar · ↓ cancelar)",
            "Botones (✕ / ✓)"
        )
        lookCard.addView(buildSpinner(ctrlLabels, ctrlValues.indexOf(cfg.recordControl).coerceAtLeast(0)) { idx ->
            AppConfig.update(this, notifyService = true) { it.copy(recordControl = ctrlValues[idx]) }
        })
        lookCard.addView(UiKit.spacer(this, 10f))

        lookCard.addView(UiKit.label(this, p, "Posición al expandir", 12.5f, muted = true))
        val posValues = listOf(AppConfig.POS_EDGE, AppConfig.POS_CENTER)
        val posLabels = listOf("Borde", "Centro")
        lookCard.addView(buildSpinner(posLabels, posValues.indexOf(cfg.recordPosition).coerceAtLeast(0)) { idx ->
            AppConfig.update(this, notifyService = true) { it.copy(recordPosition = posValues[idx]) }
        })
        lookCard.addView(UiKit.spacer(this, 10f))

        lookCard.addView(UiKit.label(this, p, "Transparencia", 12.5f, muted = true))
        val alphaValues = listOf(0.40f, 0.52f, 0.78f)
        val alphaLabels = listOf("40 %", "52 %", "78 %")
        val alphaIdx = alphaValues.indices.minByOrNull { kotlin.math.abs(alphaValues[it] - cfg.bubbleIdleAlpha) } ?: 1
        lookCard.addView(buildSpinner(alphaLabels, alphaIdx) { idx ->
            AppConfig.update(this, notifyService = true) { it.copy(bubbleIdleAlpha = alphaValues[idx]) }
        })
        lookCard.addView(UiKit.spacer(this, 6f))

        val forceRow = UiKit.switchRow(
            this,
            p,
            "Mostrar burbuja siempre",
            "Mantiene la burbuja visible aunque no haya teclado abierto",
            cfg.forceShowBubble
        ) { checked ->
            AppConfig.update(this, notifyService = true) { it.copy(forceShowBubble = checked) }
            try {
                TileService.requestListeningState(this, ComponentName(this, QuickTileService::class.java))
            } catch (_: Exception) {}
        }
        forceBubbleSwitch = (0 until forceRow.childCount)
            .map { forceRow.getChildAt(it) }
            .filterIsInstance<Switch>()
            .firstOrNull()
        lookCard.addView(forceRow)
        col.addView(lookCard)

        // Motor (Local Parakeet por defecto; Groq opcional)
        val engineCard = UiKit.card(this, p)
        engineCard.addView(UiKit.title(this, p, "Motor", 15.5f))
        engineCard.addView(UiKit.spacer(this, 10f))

        val isLocal = cfg.backend == AppConfig.BACKEND_LOCAL
        val parakeetReady = ParakeetModelManager.isInstalled(this)

        val parakeetBadge = UiKit.badge(
            this,
            when {
                isLocal && parakeetReady -> "Activo"
                parakeetReady -> "Listo"
                ParakeetModelManager.isDownloading -> "${ParakeetModelManager.state.percent} %"
                else -> "488 MB"
            },
            if (isLocal) p.accent else p.surface,
            if (isLocal) Color.WHITE else p.accent
        )
        val sherpaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.roundedBg(
                this@MainActivity,
                if (isLocal) p.accentSoft else p.elevated,
                10f,
                if (isLocal) p.accent else p.border
            )
            val pad = UiKit.dp(this@MainActivity, 11f)
            setPadding(pad, pad, pad, pad)
            addView(UiKit.label(this@MainActivity, p, ParakeetModelManager.DISPLAY_NAME, 14f).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(parakeetBadge)
            setOnClickListener {
                if (!isLocal) {
                    AppConfig.update(this@MainActivity, notifyService = true) { it.copy(backend = AppConfig.BACKEND_LOCAL) }
                    updatePermissionBanner()
                    showSection(Section.SETTINGS)
                }
            }
        }
        engineCard.addView(sherpaRow)
        engineCard.addView(UiKit.spacer(this, 8f))

        val downloadProgressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@MainActivity, 8f) }
        }
        val downloadStatus = UiKit.label(this, p, "", 12.5f, muted = true)
        val downloadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(p.accent)
            progressBackgroundTintList = ColorStateList.valueOf(p.border)
            indeterminateTintList = ColorStateList.valueOf(p.accent)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(this@MainActivity, 8f)
            ).apply { topMargin = UiKit.dp(this@MainActivity, 6f) }
        }
        downloadProgressBox.addView(downloadStatus)
        downloadProgressBox.addView(downloadBar)
        engineCard.addView(downloadProgressBox)

        val modelActionBtn = UiKit.secondaryButton(this, p, "") {}

        fun applyDownloadState(dl: DownloadState) {
            val installedNow = ParakeetModelManager.isInstalled(this)
            when {
                dl.isActive -> {
                    downloadProgressBox.visibility = View.VISIBLE
                    val indet = dl.phase != DownloadPhase.DOWNLOADING || dl.totalBytes <= 0L
                    downloadBar.isIndeterminate = indet
                    if (!indet) downloadBar.progress = dl.percent.coerceIn(0, 100)
                    downloadStatus.setTextColor(p.muted)
                    downloadStatus.text = dl.message.ifBlank { "${dl.percent} %" }
                    modelActionBtn.text = "Cancelar descarga"
                    parakeetBadge.text = if (indet) "…" else "${dl.percent} %"
                }
                dl.phase == DownloadPhase.DONE && installedNow -> {
                    ParakeetModelManager.resetStateIfNotActive()
                    updatePermissionBanner()
                    if (currentSection == Section.SETTINGS) {
                        showSection(Section.SETTINGS)
                    }
                }
                dl.phase == DownloadPhase.ERROR -> {
                    downloadProgressBox.visibility = View.VISIBLE
                    downloadBar.isIndeterminate = false
                    downloadBar.progress = dl.percent.coerceIn(0, 100)
                    downloadStatus.setTextColor(p.error)
                    downloadStatus.text = dl.message.ifBlank { "Descarga interrumpida" }
                    modelActionBtn.text = "Reintentar descarga"
                    parakeetBadge.text = "488 MB"
                }
                installedNow -> {
                    downloadProgressBox.visibility = View.GONE
                    modelActionBtn.text = "Eliminar Parakeet"
                    parakeetBadge.text = if (isLocal) "Activo" else "Listo"
                }
                else -> {
                    downloadProgressBox.visibility = View.GONE
                    modelActionBtn.text = "Descargar Parakeet (~488 MB)"
                    parakeetBadge.text = "488 MB"
                }
            }
        }

        val listener: (DownloadState) -> Unit = { dl ->
            runOnUiThread {
                if (currentSection == Section.SETTINGS && !isFinishing && !isDestroyed) {
                    applyDownloadState(dl)
                }
            }
        }
        parakeetStateListener = listener
        ParakeetModelManager.addListener(listener)

        modelActionBtn.setOnClickListener {
            if (ParakeetModelManager.isDownloading) {
                ParakeetDownloadService.cancel(this)
                downloadStatus.text = "Cancelando…"
                return@setOnClickListener
            }
            if (ParakeetModelManager.isInstalled(this)) {
                ParakeetModelManager.remove(this)
                Toast.makeText(this, "Parakeet eliminado", Toast.LENGTH_SHORT).show()
                updatePermissionBanner()
                showSection(Section.SETTINGS)
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !PermissionUtils.hasNotificationPermission(this)) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
            ParakeetDownloadService.start(this)
        }
        engineCard.addView(modelActionBtn)
        engineCard.addView(UiKit.spacer(this, 8f))

        val apiRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.roundedBg(
                this@MainActivity,
                if (!isLocal) p.accentSoft else p.elevated,
                10f,
                if (!isLocal) p.accent else p.border
            )
            val pad = UiKit.dp(this@MainActivity, 11f)
            setPadding(pad, pad, pad, pad)
            addView(UiKit.label(this@MainActivity, p, "API externa (opcional)", 14f).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (!isLocal) addView(UiKit.badge(this@MainActivity, "Activo", p.accent, Color.WHITE))
            setOnClickListener {
                if (isLocal) {
                    AppConfig.update(this@MainActivity, notifyService = true) { it.copy(backend = AppConfig.BACKEND_API) }
                    updatePermissionBanner()
                    showSection(Section.SETTINGS)
                }
            }
        }
        engineCard.addView(apiRow)
        col.addView(engineCard)

        // Dictado
        val behaviorCard = UiKit.card(this, p)
        behaviorCard.addView(UiKit.title(this, p, "Dictado", 15.5f))
        behaviorCard.addView(UiKit.spacer(this, 8f))

        if (!isLocal) {
            behaviorCard.addView(UiKit.label(this, p, "Modelo Groq", 12.5f, muted = true))
            val profileValues = listOf(AppConfig.PROFILE_ACCURATE, AppConfig.PROFILE_FAST)
            val profileLabels = listOf("Precisión", "Velocidad")
            behaviorCard.addView(buildSpinner(profileLabels, profileValues.indexOf(cfg.speedProfile).coerceAtLeast(0)) { idx ->
                AppConfig.update(this, notifyService = true) { it.copy(speedProfile = profileValues[idx]) }
            })
            behaviorCard.addView(UiKit.spacer(this, 10f))

            behaviorCard.addView(UiKit.label(this, p, "Corrección LLM", 12.5f, muted = true))
            val corrValues = listOf(AppConfig.CORRECTION_SMART, AppConfig.CORRECTION_STRICT, AppConfig.CORRECTION_OFF)
            val corrLabels = listOf("Inteligente", "Estricta", "Desactivada")
            behaviorCard.addView(buildSpinner(corrLabels, corrValues.indexOf(cfg.correctionMode).coerceAtLeast(0)) { idx ->
                AppConfig.update(this, notifyService = true) { it.copy(correctionMode = corrValues[idx]) }
            })
            behaviorCard.addView(UiKit.spacer(this, 10f))
        }

        if (!isLocal) {
            behaviorCard.addView(UiKit.label(this, p, "Idioma", 12.5f, muted = true))
            val langValues = listOf("es", "auto", "en", "ca", "gl", "eu", "fr", "de", "pt", "it")
            val langLabels = listOf("Español", "Autodetectar", "Inglés", "Catalán", "Gallego", "Euskera", "Francés", "Alemán", "Portugués", "Italiano")
            behaviorCard.addView(buildSpinner(langLabels, langValues.indexOf(cfg.language).coerceAtLeast(0)) { idx ->
                AppConfig.update(this, notifyService = true) { it.copy(language = langValues[idx]) }
            })
        } else {
            behaviorCard.addView(
                UiKit.label(
                    this,
                    p,
                    "Idioma: autodetección (Parakeet v3 detecta 25 idiomas automáticamente; no permite fijar idioma)",
                    12.5f,
                    muted = true
                )
            )
        }
        behaviorCard.addView(UiKit.spacer(this, 6f))

        behaviorCard.addView(UiKit.switchRow(this, p, "Mantener pulsado para grabar", null, cfg.inputMode == AppConfig.MODE_HOLD) {
            AppConfig.update(this, notifyService = true) { cur ->
                cur.copy(inputMode = if (it) AppConfig.MODE_HOLD else AppConfig.MODE_TOGGLE)
            }
        })
        behaviorCard.addView(UiKit.switchRow(this, p, "Inserción automática", null, cfg.autoInsert) {
            AppConfig.update(this, notifyService = true) { cur -> cur.copy(autoInsert = it) }
        })
        behaviorCard.addView(UiKit.switchRow(this, p, "Vibración háptica", null, cfg.hapticsEnabled) {
            AppConfig.update(this, notifyService = true) { cur -> cur.copy(hapticsEnabled = it) }
        })
        col.addView(behaviorCard)

        // Credenciales API (oculto por completo en modo local)
        if (!isLocal) {
            val apiCard = UiKit.card(this, p)
            apiCard.addView(UiKit.title(this, p, "API", 15.5f))
            apiCard.addView(UiKit.spacer(this, 10f))

            apiCard.addView(UiKit.label(this, p, "Clave API", 12.5f, muted = true))
            val keyInput = UiKit.input(this, p, "gsk_…", password = true).apply {
                setText(SecureKeyStore.loadApiKey(this@MainActivity))
            }
            apiCard.addView(keyInput)
            apiCard.addView(UiKit.spacer(this, 8f))

            apiCard.addView(UiKit.label(this, p, "Endpoint", 12.5f, muted = true))
            val urlInput = UiKit.input(this, p, AppConfig.GROQ_BASE_URL, password = false).apply {
                setText(cfg.apiBaseUrl)
            }
            apiCard.addView(urlInput)
            apiCard.addView(UiKit.spacer(this, 10f))

            apiCard.addView(UiKit.primaryButton(this, p, "Guardar") {
                SecureKeyStore.saveApiKey(this, keyInput.text.toString().trim())
                val nextUrl = urlInput.text.toString().trim().ifEmpty { AppConfig.GROQ_BASE_URL }
                AppConfig.update(this, notifyService = true) { it.copy(apiBaseUrl = nextUrl) }
                updatePermissionBanner()
                Toast.makeText(this, "Guardado", Toast.LENGTH_SHORT).show()
            })
            col.addView(apiCard)
        }

        // Sistema
        val sysCard = UiKit.card(this, p)
        sysCard.addView(UiKit.title(this, p, "Historial y permisos", 15.5f))
        sysCard.addView(UiKit.spacer(this, 8f))

        sysCard.addView(UiKit.label(this, p, "Retención", 12.5f, muted = true))
        val retValues = listOf(7, 30, 90, 0)
        val retLabels = listOf("7 días", "30 días", "90 días", "Siempre")
        val retIdx = retValues.indexOf(cfg.retentionDays).let { if (it >= 0) it else 1 }
        sysCard.addView(buildSpinner(retLabels, retIdx) { idx ->
            val days = retValues[idx]
            AppConfig.update(this, notifyService = true) { it.copy(retentionDays = days) }
            historyStore.prune(days)
        })
        sysCard.addView(UiKit.spacer(this, 10f))

        val rowBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowBtns.addView(UiKit.secondaryButton(this, p, "Permisos") {
            startActivity(Intent(this, OnboardingActivity::class.java))
        })
        rowBtns.addView(LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 8f), 1)
        })
        rowBtns.addView(UiKit.secondaryButton(this, p, "Vaciar historial") {
            historyStore.clear()
            Toast.makeText(this, "Historial vaciado", Toast.LENGTH_SHORT).show()
        })
        sysCard.addView(rowBtns)
        col.addView(sysCard)

        scroll.addView(col)
        return scroll
    }

    private fun buildSpinner(items: List<String>, initialIndex: Int, onSelected: (Int) -> Unit): Spinner {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        var initialized = false
        return Spinner(this).apply {
            this.adapter = adapter
            background = UiKit.roundedBg(this@MainActivity, p.elevated, 10f, p.border)
            setPadding(UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 10f), UiKit.dp(this@MainActivity, 8f))
            setSelection(initialIndex, false)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    (view as? TextView)?.setTextColor(p.text)
                    if (initialized) onSelected(position) else initialized = true
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_SETTINGS = "open_settings"
        private const val REQ_NOTIF = 301
    }
}
