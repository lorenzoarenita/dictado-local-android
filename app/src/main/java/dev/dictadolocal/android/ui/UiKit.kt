package dev.dictadolocal.android.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import dev.dictadolocal.android.core.AppConfig

data class Palette(
    val isDark: Boolean,
    val bg: Int,
    val surface: Int,
    val elevated: Int,
    val border: Int,
    val text: Int,
    val muted: Int,
    val accent: Int,
    val accentSoft: Int,
    val ok: Int,
    val amber: Int,
    val error: Int,
)

/**
 * Constructores ligeros de Views nativas con soporte completo para modo claro, oscuro y sistema.
 */
object UiKit {

    private val LIGHT = Palette(
        isDark = false,
        bg = Color.parseColor("#F7F8FA"),
        surface = Color.parseColor("#FFFFFF"),
        elevated = Color.parseColor("#F1F3F6"),
        border = Color.parseColor("#E5E7EB"),
        text = Color.parseColor("#111827"),
        muted = Color.parseColor("#6B7280"),
        accent = Color.parseColor("#2563EB"),
        accentSoft = Color.parseColor("#EFF6FF"),
        ok = Color.parseColor("#16A34A"),
        amber = Color.parseColor("#D97706"),
        error = Color.parseColor("#DC2626"),
    )

    private val DARK = Palette(
        isDark = true,
        bg = Color.parseColor("#111318"),
        surface = Color.parseColor("#1A1D24"),
        elevated = Color.parseColor("#232732"),
        border = Color.parseColor("#2B303D"),
        text = Color.parseColor("#F1F3F8"),
        muted = Color.parseColor("#9BA3B2"),
        accent = Color.parseColor("#5B8DF5"),
        accentSoft = Color.parseColor("#1C2A45"),
        ok = Color.parseColor("#4ADE80"),
        amber = Color.parseColor("#F5B134"),
        error = Color.parseColor("#F47257"),
    )

    fun palette(ctx: Context, themeMode: String): Palette {
        val isDark = when (themeMode) {
            AppConfig.THEME_DARK -> true
            AppConfig.THEME_LIGHT -> false
            else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        return if (isDark) DARK else LIGHT
    }

    @Suppress("DEPRECATION")
    fun applySystemBars(activity: Activity, p: Palette) {
        val window = activity.window ?: return
        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        val decor = window.decorView ?: return
        decor.post {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val controller = window.insetsController ?: return@post
                val flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                controller.setSystemBarsAppearance(if (p.isDark) 0 else flags, flags)
            } else {
                var vis = decor.systemUiVisibility
                vis = if (p.isDark) {
                    vis and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                } else {
                    vis or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
                decor.systemUiVisibility = vis
            }
        }
    }

    fun dp(ctx: Context, v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()

    fun roundedBg(ctx: Context, fill: Int, radiusDp: Float = 12f, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != 0) setStroke(dp(ctx, 1f), strokeColor)
        }

    fun card(ctx: Context, p: Palette): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(ctx, p.surface, 14f, p.border)
        val pad = dp(ctx, 14f)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 12f) }
    }

    fun title(ctx: Context, p: Palette, text: String, sizeSp: Float = 18f): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(p.text)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    fun label(ctx: Context, p: Palette, text: String, sizeSp: Float = 14f, muted: Boolean = false): TextView =
        TextView(ctx).apply {
            this.text = text
            setTextColor(if (muted) p.muted else p.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        }

    fun badge(ctx: Context, text: String, bg: Int, fg: Int): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        background = roundedBg(ctx, bg, 8f)
        setPadding(dp(ctx, 8f), dp(ctx, 3f), dp(ctx, 8f), dp(ctx, 3f))
    }

    fun primaryButton(ctx: Context, p: Palette, text: String, onClick: () -> Unit): Button = Button(ctx).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        background = roundedBg(ctx, p.accent, 11f)
        setPadding(dp(ctx, 16f), dp(ctx, 10f), dp(ctx, 16f), dp(ctx, 10f))
        minimumHeight = dp(ctx, 42f)
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    fun secondaryButton(ctx: Context, p: Palette, text: String, onClick: () -> Unit): Button = Button(ctx).apply {
        this.text = text
        isAllCaps = false
        setTextColor(p.text)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        background = roundedBg(ctx, p.elevated, 10f, p.border)
        setPadding(dp(ctx, 12f), dp(ctx, 8f), dp(ctx, 12f), dp(ctx, 8f))
        minimumHeight = dp(ctx, 36f)
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    fun input(ctx: Context, p: Palette, hint: String, password: Boolean = false): EditText = EditText(ctx).apply {
        this.hint = hint
        setHintTextColor(p.muted)
        setTextColor(p.text)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = roundedBg(ctx, p.elevated, 10f, p.border)
        setPadding(dp(ctx, 12f), dp(ctx, 10f), dp(ctx, 12f), dp(ctx, 10f))
        isSingleLine = true
        inputType = if (password) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
    }

    @Suppress("UseSwitchCompatOrMaterialCode")
    fun switchRow(
        ctx: Context,
        p: Palette,
        titleText: String,
        subtitleText: String? = null,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(ctx, 8f), 0, dp(ctx, 8f))
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(ctx, 12f)
            }
            addView(label(ctx, p, titleText, 14.5f, muted = false))
            if (!subtitleText.isNullOrEmpty()) {
                addView(label(ctx, p, subtitleText, 12.5f, muted = true))
            }
        }
        val sw = Switch(ctx).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        addView(textCol)
        addView(sw)
    }

    fun divider(ctx: Context, p: Palette): View = View(ctx).apply {
        setBackgroundColor(p.border)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1f))
    }

    fun spacer(ctx: Context, heightDp: Float): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, heightDp))
    }
}
