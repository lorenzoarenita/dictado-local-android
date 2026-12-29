package dev.dictadolocal.android.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import dev.dictadolocal.android.core.AppConfig
import dev.dictadolocal.android.core.ParakeetModelManager
import dev.dictadolocal.android.core.ParakeetModelManager.DownloadPhase
import dev.dictadolocal.android.core.ParakeetModelManager.DownloadState
import dev.dictadolocal.android.service.DictationAccessibilityService
import dev.dictadolocal.android.service.ParakeetDownloadService

/**
 * Configuración inicial 100 % local: permisos y modelo Parakeet, sin pedir clave API.
 */
class OnboardingActivity : Activity() {

    private lateinit var p: Palette
    private lateinit var micStatus: TextView
    private lateinit var accStatus: TextView
    private lateinit var batStatus: TextView
    private lateinit var restrictedHint: TextView
    private var overlayStatus: TextView? = null

    private lateinit var modelStatus: TextView
    private lateinit var modelProgressBox: LinearLayout
    private lateinit var modelProgressLabel: TextView
    private lateinit var modelProgressBar: ProgressBar
    private lateinit var modelActionBtn: Button

    private var parakeetListener: ((DownloadState) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cfg = AppConfig.load(this)
        p = UiKit.palette(this, cfg.themeMode)
        UiKit.applySystemBars(this, p)

        val root = ScrollView(this).apply {
            setBackgroundColor(p.bg)
            isFillViewport = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiKit.dp(this@OnboardingActivity, 20f)
            val top = UiKit.dp(this@OnboardingActivity, 20f)
            val bottom = UiKit.dp(this@OnboardingActivity, 24f)
            setPadding(pad, top, pad, bottom)
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    v.setPadding(pad + bars.left, top + bars.top, pad + bars.right, bottom + bars.bottom)
                }
                insets
            }
        }

        container.addView(UiKit.title(this, p, "Dictado local", 22f))
        container.addView(UiKit.spacer(this, 16f))

        // 1. Permisos
        val listCard = UiKit.card(this, p)
        listCard.addView(UiKit.title(this, p, "Permisos", 15f))
        listCard.addView(UiKit.spacer(this, 6f))

        micStatus = UiKit.badge(this, "Pendiente", p.elevated, p.amber)
        listCard.addView(checkRow("Micrófono", micStatus, "Permitir") {
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            } else {
                arrayOf(Manifest.permission.RECORD_AUDIO)
            }
            requestPermissions(perms, REQ_MIC)
        })
        listCard.addView(UiKit.divider(this, p))

        accStatus = UiKit.badge(this, "Pendiente", p.elevated, p.amber)
        listCard.addView(checkRow("Accesibilidad", accStatus, "Abrir") {
            PermissionUtils.openAccessibilitySettings(this)
        })
        restrictedHint = UiKit.label(
            this,
            p,
            "Si está atenuado: Info app → ⋮ → Permitir ajustes restringidos",
            12f,
            muted = true
        ).apply {
            setPadding(0, 0, 0, UiKit.dp(this@OnboardingActivity, 8f))
            setOnClickListener { PermissionUtils.openAppDetails(this@OnboardingActivity) }
        }
        listCard.addView(restrictedHint)
        listCard.addView(UiKit.divider(this, p))

        batStatus = UiKit.badge(this, "Opcional", p.elevated, p.muted)
        listCard.addView(checkRow("Batería sin límite", batStatus, "Ajustar") {
            PermissionUtils.openBatteryOptimizationSettings(this)
        })

        if (PermissionUtils.isXiaomiDevice()) {
            listCard.addView(UiKit.divider(this, p))
            val ovStatus = UiKit.badge(this, "Pendiente", p.elevated, p.amber)
            overlayStatus = ovStatus
            listCard.addView(checkRow("Mostrar sobre apps", ovStatus, "Abrir") {
                PermissionUtils.openOverlaySettings(this)
            })
            listCard.addView(UiKit.divider(this, p))
            val autoStatus = UiKit.badge(this, "MIUI", p.elevated, p.amber)
            listCard.addView(checkRow("Inicio automático", autoStatus, "Abrir") {
                PermissionUtils.openXiaomiAutostartSettings(this)
            })
        }

        container.addView(listCard)

        // 2. Modelo local Parakeet (sin clave API)
        val modelCard = UiKit.card(this, p)
        modelStatus = UiKit.badge(this, "Pendiente", p.elevated, p.amber)
        val modelHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(UiKit.title(this@OnboardingActivity, p, "Modelo de voz local", 15f).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(modelStatus)
        }
        modelCard.addView(modelHeader)
        modelCard.addView(UiKit.spacer(this, 8f))

        modelProgressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@OnboardingActivity, 10f) }
        }
        modelProgressLabel = UiKit.label(this, p, "", 12.5f, muted = true)
        modelProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(p.accent)
            progressBackgroundTintList = ColorStateList.valueOf(p.border)
            indeterminateTintList = ColorStateList.valueOf(p.accent)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(this@OnboardingActivity, 8f)
            ).apply { topMargin = UiKit.dp(this@OnboardingActivity, 6f) }
        }
        modelProgressBox.addView(modelProgressLabel)
        modelProgressBox.addView(modelProgressBar)
        modelCard.addView(modelProgressBox)

        modelActionBtn = UiKit.secondaryButton(this, p, "Descargar Parakeet (~488 MB)") {
            if (ParakeetModelManager.isDownloading) {
                ParakeetDownloadService.cancel(this)
                modelProgressLabel.text = "Cancelando…"
                return@secondaryButton
            }
            if (!ParakeetModelManager.isInstalled(this)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !PermissionUtils.hasNotificationPermission(this)) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_MIC)
                }
                ParakeetDownloadService.start(this)
            }
        }
        modelCard.addView(modelActionBtn)
        container.addView(modelCard)

        container.addView(UiKit.spacer(this, 8f))
        container.addView(UiKit.primaryButton(this, p, "Continuar") {
            AppConfig.update(this, notifyService = true) { it.copy(onboardingDone = true) }
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
            finish()
        })

        root.addView(container)
        setContentView(root)

        val listener: (DownloadState) -> Unit = { dl ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    applyModelState(dl)
                }
            }
        }
        parakeetListener = listener
        ParakeetModelManager.addListener(listener)
    }

    override fun onDestroy() {
        parakeetListener?.let { ParakeetModelManager.removeListener(it) }
        parakeetListener = null
        super.onDestroy()
    }

    private fun applyModelState(dl: DownloadState) {
        val installed = ParakeetModelManager.isInstalled(this)
        when {
            dl.isActive -> {
                val indet = dl.phase != DownloadPhase.DOWNLOADING || dl.totalBytes <= 0L
                modelProgressBox.visibility = View.VISIBLE
                modelProgressBar.isIndeterminate = indet
                if (!indet) modelProgressBar.progress = dl.percent.coerceIn(0, 100)
                modelProgressLabel.setTextColor(p.muted)
                modelProgressLabel.text = dl.message.ifBlank { "${dl.percent} %" }
                modelStatus.text = if (indet) "…" else "${dl.percent} %"
                modelStatus.setTextColor(p.accent)
                modelActionBtn.visibility = View.VISIBLE
                modelActionBtn.text = "Cancelar descarga"
            }
            installed -> {
                modelProgressBox.visibility = View.GONE
                modelStatus.text = "Listo"
                modelStatus.setTextColor(p.ok)
                modelActionBtn.visibility = View.GONE
            }
            dl.phase == DownloadPhase.ERROR -> {
                modelProgressBox.visibility = View.VISIBLE
                modelProgressBar.isIndeterminate = false
                modelProgressBar.progress = dl.percent.coerceIn(0, 100)
                modelProgressLabel.setTextColor(p.error)
                modelProgressLabel.text = dl.message.ifBlank { "Descarga interrumpida" }
                modelStatus.text = "Error"
                modelStatus.setTextColor(p.error)
                modelActionBtn.visibility = View.VISIBLE
                modelActionBtn.text = "Reintentar descarga"
            }
            else -> {
                modelProgressBox.visibility = View.GONE
                modelStatus.text = "Pendiente"
                modelStatus.setTextColor(p.amber)
                modelActionBtn.visibility = View.VISIBLE
                modelActionBtn.text = "Descargar Parakeet (~488 MB)"
            }
        }
    }

    private fun checkRow(title: String, badge: TextView, actionLabel: String, onAction: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@OnboardingActivity, 10f), 0, UiKit.dp(this@OnboardingActivity, 10f))
            addView(UiKit.label(this@OnboardingActivity, p, title, 14.5f).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(badge, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = UiKit.dp(this@OnboardingActivity, 8f) })
            addView(UiKit.secondaryButton(this@OnboardingActivity, p, actionLabel, onAction))
        }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
    }

    private fun refreshStatus() {
        val accEnabled = PermissionUtils.isAccessibilityEnabled(this)
        val accOk = accEnabled && DictationAccessibilityService.isRunning
        setBadge(micStatus, PermissionUtils.hasMicPermission(this), "Activo", "Pendiente")
        setBadge(accStatus, accOk, "Activo", if (accEnabled) "Detenido" else "Pendiente")
        restrictedHint.visibility = if (accEnabled) View.GONE else View.VISIBLE
        setBadge(batStatus, PermissionUtils.isIgnoringBatteryOptimizations(this), "Activo", "Opcional")
        overlayStatus?.let { setBadge(it, PermissionUtils.canDrawOverlays(this), "Activo", "Pendiente") }
        applyModelState(ParakeetModelManager.state)
    }

    private fun setBadge(view: TextView, ok: Boolean, okText: String, pendingText: String) {
        view.text = if (ok) okText else pendingText
        view.setTextColor(if (ok) p.ok else if (pendingText == "Opcional") p.muted else p.amber)
    }

    companion object {
        private const val REQ_MIC = 201
    }
}
