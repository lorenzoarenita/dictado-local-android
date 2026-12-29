package dev.dictadolocal.android.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Overlay flotante con acabado cuidado en Canvas puro (0 fps en reposo, 0 allocations en onDraw):
 * - Superficie con degradado vertical sutil, sombra ambiental en capas y brillo especular superior.
 * - Onda continua suave (curva Bézier reactiva al micrófono) inspirada en dictado_local/capsule.py.
 * - Modo gestos: al arrastrar ↑/↓ despliega suavemente un raíl translúcido vertical con
 *   destinos ✓ (arriba) y ✕ (abajo) y un núcleo táctil que se desliza bajo el dedo con
 *   amortiguación de muelle y encaje magnético + háptica.
 */
class CanvasOverlayView(
    context: Context,
    private val listener: Listener,
) : View(context), Choreographer.FrameCallback {

    interface Listener {
        fun onStartRecording()
        fun onStopRecording()
        fun onCancelRecording()
        fun onRetryFailed()
        fun onDragDelta(dx: Int, dy: Int)
        fun onDragEnded()
        fun onGestureThresholdHaptic()
    }

    enum class Mode { BUBBLE, RECORDING, PROCESSING, NOTICE }
    enum class NoticeKind { INSERTED, PASTED, CLIPBOARD, MICROPHONE, ERROR_RETRY, ALERT, NEUTRAL }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    var holdToTalk: Boolean = false
    var useGestureControl: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                invalidate()
            }
        }
    var squareShape: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                invalidate()
            }
        }
    var isDarkTheme: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                cachedGradKey = 0
                applyThemeColors()
                invalidate()
            }
        }
    var idleAlpha: Float = 0.56f
        set(value) {
            val clamped = value.coerceIn(0.30f, 1.0f)
            if (field != clamped) {
                field = clamped
                syncViewAlpha()
            }
        }

    private var mode: Mode = Mode.BUBBLE
    private var processingCount: Int = 0
    private var noticeKind: NoticeKind = NoticeKind.NEUTRAL
    private var noticeText: String = ""
    private var levelsBuffer: FloatArray? = null
    private var levelsPosProvider: (() -> Int)? = null

    private var animRunning = false
    private var lastFrameNs = 0L
    private var elapsedSec = 0f

    // Dimensiones refinadas
    private val squareSize = dp(44f)
    private val squareRadius = dp(13.5f)
    private val pillW = dp(48f)
    private val pillH = dp(34f)
    private val capsuleH = dp(42f)
    private val shadowPad = dp(8f)

    // Raíl vertical de gestos (florece suavemente al tocar y arrastrar mientras graba)
    private val railHalfExtend = dp(34f) // Altura total al abrirse: 44 + 68 = 112 dp
    private val puckMaxOffset = dp(32f)
    private val gestureThreshold = dp(28f)

    // Variables animadas con muelle exponencial suave (60/120 fps)
    private var railOpen = 0f         // 0 = compacto, 1 = raíl desplegado
    private var railTarget = 0f
    private var puckOffset = 0f       // -puckMaxOffset (✓) .. +puckMaxOffset (✕)
    private var puckTarget = 0f
    private var smoothLevel = 0f
    private var gestureThresholdArmed = false

    // Objetos gráficos pre-alojados
    private val bodyRect = RectF()
    private val shadowRect = RectF()
    private val puckRect = RectF()
    private val cancelRect = RectF()
    private val okRect = RectF()
    private val wavePath = Path()
    private val iconPath = Path()

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.9f)
    }
    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.0f)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val puckPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val mutedCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.0f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.0f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(12.8f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private var cachedGradKey = 0
    private var bodyGradient: LinearGradient? = null
    private var glowShader: RadialGradient? = null
    private var cachedGlowCx = -1f
    private var cachedGlowCy = -1f

    private var colorText = COLOR_TEXT_LIGHT
    private var colorMuted = COLOR_MUTED_LIGHT
    private var colorInk = COLOR_INK_LIGHT
    private var colorInkSoft = COLOR_INK_SOFT_LIGHT

    // Estado táctil
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dragging = false
    private var touching = false
    private var holdStartedHere = false

    init {
        applyThemeColors()
        syncViewAlpha()
    }

    private fun applyThemeColors() {
        if (isDarkTheme) {
            borderPaint.color = Color.argb(34, 255, 255, 255)
            specularPaint.color = Color.argb(46, 255, 255, 255)
            mutedCirclePaint.color = Color.argb(24, 255, 255, 255)
            colorInk = COLOR_INK_DARK
            colorInkSoft = COLOR_INK_SOFT_DARK
            colorText = COLOR_TEXT_DARK
            colorMuted = COLOR_MUTED_DARK
        } else {
            borderPaint.color = Color.argb(26, 15, 23, 42)
            specularPaint.color = Color.argb(180, 255, 255, 255)
            mutedCirclePaint.color = Color.argb(16, 15, 23, 42)
            colorInk = COLOR_INK_LIGHT
            colorInkSoft = COLOR_INK_SOFT_LIGHT
            colorText = COLOR_TEXT_LIGHT
            colorMuted = COLOR_MUTED_LIGHT
        }
        accentPaint.color = colorInk
        wavePaint.color = colorInk
        textPaint.color = colorText
    }

    private fun ensureBodyGradient(top: Float, bottom: Float) {
        val key = (top.roundToInt() * 31 + bottom.roundToInt()) * 2 + if (isDarkTheme) 1 else 0
        if (key == cachedGradKey && bodyGradient != null) return
        cachedGradKey = key
        bodyGradient = if (isDarkTheme) {
            LinearGradient(
                0f, top, 0f, bottom,
                intArrayOf(Color.argb(242, 38, 42, 52), Color.argb(244, 24, 27, 34), Color.argb(246, 18, 20, 26)),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            LinearGradient(
                0f, top, 0f, bottom,
                intArrayOf(Color.argb(248, 255, 255, 255), Color.argb(244, 247, 249, 252), Color.argb(242, 238, 242, 248)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        bodyPaint.shader = bodyGradient
    }

    private fun syncViewAlpha() {
        alpha = if (mode == Mode.BUBBLE && !touching && !dragging) idleAlpha else 0.98f
    }

    fun isExpandedForLayout(): Boolean = when (mode) {
        Mode.BUBBLE -> false
        Mode.RECORDING -> !useGestureControl
        Mode.PROCESSING -> !useGestureControl
        Mode.NOTICE -> !isCompactNotice()
    }

    fun hasVerticalStretchCanvas(): Boolean = useGestureControl && mode == Mode.RECORDING

    fun stretchOffsetPx(): Int = if (hasVerticalStretchCanvas()) railHalfExtend.roundToInt() else 0

    private fun isCompactNotice(): Boolean =
        useGestureControl && (noticeKind == NoticeKind.INSERTED || noticeKind == NoticeKind.PASTED)

    fun setBubbleIdle() {
        mode = Mode.BUBBLE
        processingCount = 0
        resetGesture()
        stopAnim()
        syncViewAlpha()
        requestLayout()
        invalidate()
    }

    fun setRecording(levels: FloatArray, posProvider: () -> Int) {
        mode = Mode.RECORDING
        levelsBuffer = levels
        levelsPosProvider = posProvider
        resetGesture()
        syncViewAlpha()
        startAnim()
        requestLayout()
        invalidate()
    }

    fun setProcessing(count: Int) {
        mode = Mode.PROCESSING
        processingCount = count.coerceAtLeast(1)
        resetGesture()
        syncViewAlpha()
        startAnim()
        requestLayout()
        invalidate()
    }

    fun setNotice(kind: NoticeKind, text: String) {
        mode = Mode.NOTICE
        noticeKind = kind
        noticeText = text
        resetGesture()
        stopAnim()
        syncViewAlpha()
        requestLayout()
        invalidate()
    }

    fun currentMode(): Mode = mode

    private fun resetGesture() {
        railTarget = 0f
        railOpen = 0f
        puckTarget = 0f
        puckOffset = 0f
        gestureThresholdArmed = false
    }

    private fun startAnim() {
        if (animRunning) return
        animRunning = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopAnim() {
        if (!animRunning) return
        animRunning = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!animRunning) return
        val dt = if (lastFrameNs == 0L) 0.016f else ((frameTimeNanos - lastFrameNs) / 1e9f).coerceAtMost(0.05f)
        lastFrameNs = frameTimeNanos
        elapsedSec += dt

        val railLerp = 1f - exp(-dt / 0.055f)
        railOpen += (railTarget - railOpen) * railLerp
        if (abs(railTarget - railOpen) < 0.005f) railOpen = railTarget

        val puckLerp = 1f - exp(-dt / 0.038f)
        puckOffset += (puckTarget - puckOffset) * puckLerp
        if (abs(puckTarget - puckOffset) < 0.2f) puckOffset = puckTarget

        val rawLevel = latestMicLevel()
        smoothLevel += (rawLevel - smoothLevel) * (1f - exp(-dt / 0.055f))

        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        stopAnim()
        super.onDetachedFromWindow()
    }

    private fun idleW(): Float = if (squareShape) squareSize else pillW
    private fun idleH(): Float = if (squareShape) squareSize else pillH
    private fun idleRadius(): Float = if (squareShape) squareRadius else pillH * 0.5f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val contentW: Float
        val contentH: Float
        val extraV = if (hasVerticalStretchCanvas()) railHalfExtend else 0f
        when (mode) {
            Mode.BUBBLE -> {
                contentW = idleW()
                contentH = idleH()
            }
            Mode.RECORDING -> {
                if (useGestureControl) {
                    contentW = idleW()
                    contentH = idleH()
                } else {
                    contentW = dp(196f)
                    contentH = capsuleH
                }
            }
            Mode.PROCESSING -> {
                if (useGestureControl) {
                    contentW = idleW()
                    contentH = idleH()
                } else {
                    val label = processingLabel()
                    contentW = dp(44f) + textPaint.measureText(label) + dp(16f)
                    contentH = capsuleH
                }
            }
            Mode.NOTICE -> {
                if (isCompactNotice()) {
                    contentW = idleW()
                    contentH = idleH()
                } else {
                    contentW = dp(42f) + textPaint.measureText(noticeText) + dp(18f)
                    contentH = capsuleH
                }
            }
        }
        setMeasuredDimension(
            (contentW + shadowPad * 2f).roundToInt(),
            (contentH + (shadowPad + extraV) * 2f).roundToInt()
        )
    }

    private fun processingLabel(): String =
        if (processingCount > 1) "Transcribiendo · $processingCount" else "Transcribiendo"

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val extraV = if (hasVerticalStretchCanvas()) railHalfExtend else 0f
        val railDelta = if (hasVerticalStretchCanvas()) railHalfExtend * railOpen else 0f

        val top = shadowPad + extraV - railDelta
        val bottom = h - shadowPad - extraV + railDelta
        bodyRect.set(shadowPad, top, w - shadowPad, bottom)

        val baseR = if (!isExpandedForLayout()) idleRadius() else bodyRect.height() * 0.5f
        val radius = if (hasVerticalStretchCanvas() && railOpen > 0.01f) {
            baseR + (bodyRect.width() * 0.5f - baseR) * railOpen
        } else {
            baseR
        }

        // Sombra ambiental multicapa suave (como en dictado_local/capsule.py)
        val shadowBaseAlpha = if (isDarkTheme) 16 else 9
        for (layer in 4 downTo 1) {
            val spread = dp(layer * 1.15f)
            shadowRect.set(
                bodyRect.left - spread * 0.55f,
                bodyRect.top + dp(1.2f) + spread * 0.25f,
                bodyRect.right + spread * 0.55f,
                bodyRect.bottom + dp(1.8f) + spread * 0.75f
            )
            shadowPaint.color = Color.argb(shadowBaseAlpha, 8, 12, 24)
            canvas.drawRoundRect(shadowRect, radius + spread * 0.4f, radius + spread * 0.4f, shadowPaint)
        }

        // Cuerpo con degradado sutil + borde hairline + brillo especular superior
        ensureBodyGradient(bodyRect.top, bodyRect.bottom)
        canvas.drawRoundRect(bodyRect, radius, radius, bodyPaint)
        canvas.drawRoundRect(bodyRect, radius, radius, borderPaint)

        // Brillo especular fino en el labio superior
        val specInset = dp(1.1f)
        canvas.save()
        canvas.clipRect(bodyRect.left, bodyRect.top, bodyRect.right, bodyRect.top + dp(4f))
        canvas.drawRoundRect(
            bodyRect.left + specInset,
            bodyRect.top + specInset,
            bodyRect.right - specInset,
            bodyRect.bottom - specInset,
            (radius - specInset).coerceAtLeast(1f),
            (radius - specInset).coerceAtLeast(1f),
            specularPaint
        )
        canvas.restore()

        val cx = bodyRect.centerX()
        val cy = h * 0.5f

        when (mode) {
            Mode.BUBBLE -> drawIdleRibbon(canvas, cx, cy)
            Mode.RECORDING -> {
                if (useGestureControl) {
                    drawCompactRecordingWithRail(canvas, cx, cy)
                } else {
                    drawExpandedRecording(canvas, bodyRect.centerY())
                }
            }
            Mode.PROCESSING -> {
                if (useGestureControl) {
                    drawProcessingDots(canvas, cx, cy)
                } else {
                    drawExpandedProcessing(canvas, bodyRect.centerY())
                }
            }
            Mode.NOTICE -> {
                if (isCompactNotice()) {
                    drawCompactCheck(canvas, cx, cy)
                } else {
                    drawExpandedNotice(canvas, bodyRect.centerY())
                }
            }
        }
    }

    /**
     * Símbolo de reposo: pequeña cinta de onda continua elegante (no palos genéricos).
     */
    private fun drawIdleRibbon(canvas: Canvas, cx: Float, cy: Float) {
        val halfSpan = dp(11.5f)
        val x0 = cx - halfSpan
        val x1 = cx + halfSpan
        wavePath.reset()
        val steps = 20
        for (i in 0..steps) {
            val f = i.toFloat() / steps
            val x = x0 + (x1 - x0) * f
            val env = sin(Math.PI * f).toFloat().pow(1.4f)
            val y = cy - dp(6.5f) * env * sin(f * Math.PI.toFloat() * 3.0f)
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        wavePaint.color = colorInk
        wavePaint.strokeWidth = dp(2.0f)
        canvas.drawPath(wavePath, wavePaint)
    }

    private fun drawCompactRecordingWithRail(canvas: Canvas, cx: Float, cy: Float) {
        // 1) Cuando el raíl está desplegado (arrastrando), mostrar los dos destinos sutiles arriba (✓) y abajo (✕)
        if (railOpen > 0.08f) {
            val topTargetY = cy - puckMaxOffset
            val botTargetY = cy + puckMaxOffset
            val upFocus = (-puckOffset / puckMaxOffset).coerceIn(0f, 1f)
            val downFocus = (puckOffset / puckMaxOffset).coerceIn(0f, 1f)

            // Icono ✓ superior (sutil hasta acercarse el núcleo)
            val okAlpha = ((railOpen * (0.45f + 0.55f * upFocus)) * 255).roundToInt().coerceIn(0, 255)
            iconStrokePaint.color = Color.argb(okAlpha, Color.red(colorInk), Color.green(colorInk), Color.blue(colorInk))
            iconPath.reset()
            iconPath.moveTo(cx - dp(4.5f), topTargetY + dp(0.5f))
            iconPath.lineTo(cx - dp(1.2f), topTargetY + dp(3.6f))
            iconPath.lineTo(cx + dp(4.8f), topTargetY - dp(3.2f))
            canvas.drawPath(iconPath, iconStrokePaint)

            // Icono ✕ inferior
            val cancelAlpha = ((railOpen * (0.45f + 0.55f * downFocus)) * 255).roundToInt().coerceIn(0, 255)
            iconStrokePaint.color = Color.argb(cancelAlpha, Color.red(COLOR_ERROR), Color.green(COLOR_ERROR), Color.blue(COLOR_ERROR))
            val half = dp(4.2f)
            canvas.drawLine(cx - half, botTargetY - half, cx + half, botTargetY + half, iconStrokePaint)
            canvas.drawLine(cx + half, botTargetY - half, cx - half, botTargetY + half, iconStrokePaint)

            // Núcleo deslizante táctil (puck) que sigue al dedo dentro del raíl
            val puckY = cy + puckOffset
            val puckR = dp(15.5f)
            val pColor = when {
                upFocus > 0.15f -> blendColor(colorInk, COLOR_CONFIRM, upFocus)
                downFocus > 0.15f -> blendColor(colorInk, COLOR_ERROR, downFocus)
                else -> colorInk
            }
            puckPaint.color = pColor
            puckRect.set(cx - puckR, puckY - puckR, cx + puckR, puckY + puckR)
            canvas.drawOval(puckRect, puckPaint)

            // Glifo blanco dentro del núcleo
            iconStrokePaint.color = Color.WHITE
            when {
                upFocus > 0.55f -> {
                    iconPath.reset()
                    iconPath.moveTo(cx - dp(4.8f), puckY + dp(0.4f))
                    iconPath.lineTo(cx - dp(1.2f), puckY + dp(4f))
                    iconPath.lineTo(cx + dp(5.2f), puckY - dp(3.5f))
                    canvas.drawPath(iconPath, iconStrokePaint)
                }
                downFocus > 0.55f -> {
                    val xh = dp(4.4f)
                    canvas.drawLine(cx - xh, puckY - xh, cx + xh, puckY + xh, iconStrokePaint)
                    canvas.drawLine(cx + xh, puckY - xh, cx - xh, puckY + xh, iconStrokePaint)
                }
                else -> {
                    // Mini onda blanca viva dentro del núcleo
                    drawLiveMiniWave(canvas, cx, puckY, dp(8.5f), Color.WHITE)
                }
            }
            return
        }

        // 2) En reposo grabando (sin arrastrar): halo radial suave respirando + onda continua real
        val pulse = 0.5f + 0.5f * sin(elapsedSec * 4.0f)
        val glowR = dp(16f + 3.5f * pulse + 4.5f * smoothLevel)
        if (cachedGlowCx != cx || cachedGlowCy != cy || glowShader == null) {
            cachedGlowCx = cx
            cachedGlowCy = cy
            glowShader = RadialGradient(
                cx, cy, dp(22f),
                intArrayOf(
                    Color.argb(if (isDarkTheme) 72 else 44, Color.red(colorInk), Color.green(colorInk), Color.blue(colorInk)),
                    Color.argb(0, Color.red(colorInk), Color.green(colorInk), Color.blue(colorInk))
                ),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            glowPaint.shader = glowShader
        }
        canvas.drawCircle(cx, cy, glowR, glowPaint)
        drawLiveMiniWave(canvas, cx, cy, dp(13f), colorInk)
    }

    private fun drawLiveMiniWave(canvas: Canvas, cx: Float, cy: Float, halfSpan: Float, color: Int) {
        val x0 = cx - halfSpan
        val x1 = cx + halfSpan
        val amp = dp(3.2f + 7.5f * smoothLevel.pow(0.9f))
        val steps = 22
        wavePath.reset()
        for (i in 0..steps) {
            val f = i.toFloat() / steps
            val x = x0 + (x1 - x0) * f
            val taper = sin(Math.PI * f).toFloat().pow(1.1f)
            val carrier = sin(f * 11f + elapsedSec * 7.5f) + 0.35f * sin(f * 19f - elapsedSec * 4.2f)
            val y = cy + amp * taper * carrier / 1.25f
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        wavePaint.color = color
        wavePaint.strokeWidth = dp(2.0f)
        canvas.drawPath(wavePath, wavePaint)
    }

    private fun drawProcessingDots(canvas: Canvas, cx: Float, cy: Float) {
        val gap = dp(7.5f)
        for (i in -1..1) {
            val phase = elapsedSec * 5.2f - i * 0.9f
            val lift = dp(2.4f) * sin(phase)
            val alphaDot = (145 + 110 * (0.5f + 0.5f * sin(phase))).roundToInt()
            accentPaint.color = Color.argb(alphaDot, Color.red(colorInk), Color.green(colorInk), Color.blue(colorInk))
            canvas.drawCircle(cx + i * gap, cy - lift, dp(2.4f), accentPaint)
        }
        accentPaint.color = colorInk
    }

    private fun drawCompactCheck(canvas: Canvas, cx: Float, cy: Float) {
        accentPaint.color = colorInk
        canvas.drawCircle(cx, cy, dp(11f), accentPaint)
        iconStrokePaint.color = Color.WHITE
        iconPath.reset()
        iconPath.moveTo(cx - dp(4.5f), cy + dp(0.5f))
        iconPath.lineTo(cx - dp(1.1f), cy + dp(3.8f))
        iconPath.lineTo(cx + dp(5f), cy - dp(3.2f))
        canvas.drawPath(iconPath, iconStrokePaint)
    }

    private fun latestMicLevel(): Float {
        val buf = levelsBuffer ?: return 0f
        val pos = levelsPosProvider?.invoke() ?: 0
        if (pos <= 0 || buf.isEmpty()) return 0f
        var sum = 0f
        var n = 0
        for (k in 0..3) {
            val idx = pos - 1 - k
            if (idx >= 0) {
                sum += buf[idx % buf.size]
                n++
            }
        }
        return if (n > 0) (sum / n).coerceIn(0f, 1f) else 0f
    }

    private fun drawExpandedRecording(canvas: Canvas, cy: Float) {
        val btnR = dp(13.5f)
        val cancelCx = bodyRect.left + dp(20f)
        val okCx = bodyRect.right - dp(20f)

        cancelRect.set(cancelCx - btnR - dp(6f), bodyRect.top, cancelCx + btnR + dp(6f), bodyRect.bottom)
        okRect.set(okCx - btnR - dp(6f), bodyRect.top, okCx + btnR + dp(6f), bodyRect.bottom)

        canvas.drawCircle(cancelCx, cy, btnR, mutedCirclePaint)
        val xHalf = dp(4.2f)
        iconStrokePaint.color = colorMuted
        canvas.drawLine(cancelCx - xHalf, cy - xHalf, cancelCx + xHalf, cy + xHalf, iconStrokePaint)
        canvas.drawLine(cancelCx + xHalf, cy - xHalf, cancelCx - xHalf, cy + xHalf, iconStrokePaint)

        accentPaint.color = colorInk
        canvas.drawCircle(okCx, cy, btnR, accentPaint)
        iconStrokePaint.color = Color.WHITE
        iconPath.reset()
        iconPath.moveTo(okCx - dp(4.6f), cy + dp(0.4f))
        iconPath.lineTo(okCx - dp(1.2f), cy + dp(3.8f))
        iconPath.lineTo(okCx + dp(5f), cy - dp(3.2f))
        canvas.drawPath(iconPath, iconStrokePaint)

        val waveStart = cancelCx + btnR + dp(9f)
        val waveEnd = okCx - btnR - dp(15f)
        val dotX = okCx - btnR - dp(6.5f)
        drawWave(canvas, waveStart, waveEnd, cy)

        val pulse = 0.5f + 0.5f * sin(elapsedSec * 4.5f)
        canvas.drawCircle(dotX, cy, dp(2.5f) + dp(0.6f) * pulse, accentPaint)
    }

    private fun drawWave(canvas: Canvas, xStart: Float, xEnd: Float, cy: Float) {
        val span = xEnd - xStart
        if (span <= dp(8f)) return
        val buf = levelsBuffer
        val writePos = levelsPosProvider?.invoke() ?: 0
        val cap = buf?.size ?: 0
        val count = 28
        val maxAmp = dp(9.5f)

        wavePath.reset()
        for (i in 0 until count) {
            val f = i.toFloat() / (count - 1)
            var env = 0f
            if (buf != null && cap > 0) {
                val offsetFromEnd = (count - 1 - i) * 2
                var sum = 0f
                var samples = 0
                for (k in -2..2) {
                    val idx = writePos - 1 - offsetFromEnd + k
                    if (idx >= 0) {
                        sum += buf[idx % cap]
                        samples++
                    }
                }
                if (samples > 0) env = sum / samples
            }
            val carrier = sin(f * 16f + elapsedSec * 6.5f) + 0.35f * sin(f * 28f - elapsedSec * 3.8f)
            val taper = sin(Math.PI * min(1f, f * 1.02f)).toFloat().pow(0.7f)
            val y = cy + maxAmp * (0.06f + env.pow(1.2f)) * carrier * taper / 1.25f
            val x = xStart + span * f
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        wavePaint.color = colorInk
        canvas.drawPath(wavePath, wavePaint)
    }

    private fun drawExpandedProcessing(canvas: Canvas, cy: Float) {
        drawProcessingDots(canvas, bodyRect.left + dp(21f), cy)
        val label = processingLabel()
        val baseline = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(label, bodyRect.left + dp(40f), baseline, textPaint)
    }

    private fun drawExpandedNotice(canvas: Canvas, cy: Float) {
        val iconCx = bodyRect.left + dp(20f)
        when (noticeKind) {
            NoticeKind.INSERTED, NoticeKind.PASTED -> {
                accentPaint.color = colorInk
                canvas.drawCircle(iconCx, cy, dp(8.5f), accentPaint)
                iconStrokePaint.color = Color.WHITE
                iconPath.reset()
                iconPath.moveTo(iconCx - dp(3.6f), cy + dp(0.4f))
                iconPath.lineTo(iconCx - dp(0.9f), cy + dp(3.1f))
                iconPath.lineTo(iconCx + dp(4f), cy - dp(2.6f))
                canvas.drawPath(iconPath, iconStrokePaint)
            }
            NoticeKind.CLIPBOARD -> {
                iconStrokePaint.color = COLOR_AMBER
                canvas.drawRoundRect(
                    iconCx - dp(6f), cy - dp(7f), iconCx + dp(6f), cy + dp(7f),
                    dp(2.2f), dp(2.2f), iconStrokePaint
                )
            }
            NoticeKind.MICROPHONE, NoticeKind.ERROR_RETRY, NoticeKind.ALERT -> {
                iconStrokePaint.color = COLOR_ERROR
                canvas.drawCircle(iconCx, cy, dp(8f), iconStrokePaint)
                canvas.drawLine(iconCx, cy - dp(3.6f), iconCx, cy + dp(0.8f), iconStrokePaint)
                canvas.drawPoint(iconCx, cy + dp(3.6f), iconStrokePaint)
            }
            NoticeKind.NEUTRAL -> {
                iconStrokePaint.color = colorMuted
                canvas.drawCircle(iconCx, cy, dp(7f), iconStrokePaint)
            }
        }
        val baseline = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(noticeText, bodyRect.left + dp(36f), baseline, textPaint)
    }

    private fun blendColor(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val r = (Color.red(a) + (Color.red(b) - Color.red(a)) * f).roundToInt()
        val g = (Color.green(a) + (Color.green(b) - Color.green(a)) * f).roundToInt()
        val bl = (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).roundToInt()
        return Color.rgb(r, g, bl)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = downRawX
                lastRawY = downRawY
                dragging = false
                touching = true
                holdStartedHere = false
                gestureThresholdArmed = false
                syncViewAlpha()

                if (holdToTalk && (mode == Mode.BUBBLE || mode == Mode.PROCESSING ||
                        (mode == Mode.NOTICE && noticeKind != NoticeKind.ERROR_RETRY))
                ) {
                    holdStartedHere = true
                    listener.onStartRecording()
                    if (mode == Mode.RECORDING) {
                        if (useGestureControl) railTarget = 1f
                    } else {
                        holdStartedHere = false
                    }
                } else if (mode == Mode.RECORDING && useGestureControl) {
                    railTarget = 1f
                    puckTarget = 0f
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dyTotal = event.rawY - downRawY
                val totalDist = hypot(event.rawX - downRawX, dyTotal)

                if (mode == Mode.RECORDING && useGestureControl) {
                    railTarget = 1f
                    // Encaje magnético suave cerca de los extremos ✓ y ✕
                    val clamped = dyTotal.coerceIn(-puckMaxOffset * 1.15f, puckMaxOffset * 1.15f)
                    puckTarget = if (abs(dyTotal) >= gestureThreshold) {
                        if (dyTotal < 0f) -puckMaxOffset else puckMaxOffset
                    } else {
                        clamped * 0.78f
                    }
                    val crossed = abs(dyTotal) >= gestureThreshold
                    if (crossed && !gestureThresholdArmed) {
                        gestureThresholdArmed = true
                        listener.onGestureThresholdHaptic()
                    } else if (!crossed && gestureThresholdArmed) {
                        gestureThresholdArmed = false
                    }
                    return true
                }

                if (mode == Mode.BUBBLE && !holdStartedHere) {
                    if (!dragging && totalDist > touchSlop) dragging = true
                    if (dragging) {
                        val dx = (event.rawX - lastRawX).toInt()
                        val dy = (event.rawY - lastRawY).toInt()
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                        if (dx != 0 || dy != 0) listener.onDragDelta(dx, dy)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                touching = false
                val dyTotal = event.rawY - downRawY

                if (holdStartedHere) {
                    holdStartedHere = false
                    val cancel = dyTotal >= gestureThreshold || abs(event.rawX - downRawX) > dp(72f)
                    resetGesture()
                    if (cancel) listener.onCancelRecording() else listener.onStopRecording()
                    syncViewAlpha()
                    return true
                }
                if (dragging) {
                    dragging = false
                    listener.onDragEnded()
                    syncViewAlpha()
                    return true
                }

                when (mode) {
                    Mode.BUBBLE -> if (!holdToTalk) listener.onStartRecording()
                    Mode.RECORDING -> {
                        if (useGestureControl) {
                            val shouldCancel = dyTotal >= gestureThreshold
                            resetGesture()
                            if (shouldCancel) {
                                listener.onCancelRecording()
                            } else {
                                listener.onStopRecording()
                            }
                        } else {
                            if (cancelRect.contains(event.x, event.y)) {
                                listener.onCancelRecording()
                            } else {
                                listener.onStopRecording()
                            }
                        }
                    }
                    Mode.NOTICE -> {
                        if (noticeKind == NoticeKind.ERROR_RETRY) {
                            listener.onRetryFailed()
                        } else if (!holdToTalk) {
                            listener.onStartRecording()
                        }
                    }
                    Mode.PROCESSING -> if (!holdToTalk) listener.onStartRecording()
                }
                syncViewAlpha()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                if (holdStartedHere) {
                    holdStartedHere = false
                    listener.onCancelRecording()
                }
                dragging = false
                resetGesture()
                syncViewAlpha()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        private val COLOR_INK_DARK = Color.rgb(91, 141, 245)
        private val COLOR_INK_SOFT_DARK = Color.rgb(126, 170, 255)
        private val COLOR_INK_LIGHT = Color.rgb(37, 99, 235)
        private val COLOR_INK_SOFT_LIGHT = Color.rgb(96, 165, 250)
        private val COLOR_CONFIRM = Color.rgb(22, 163, 74)
        private val COLOR_AMBER = Color.rgb(217, 119, 6)
        private val COLOR_ERROR = Color.rgb(220, 38, 38)
        private val COLOR_TEXT_DARK = Color.rgb(241, 243, 248)
        private val COLOR_TEXT_LIGHT = Color.rgb(17, 24, 39)
        private val COLOR_MUTED_DARK = Color.rgb(167, 174, 187)
        private val COLOR_MUTED_LIGHT = Color.rgb(107, 114, 128)
    }
}
