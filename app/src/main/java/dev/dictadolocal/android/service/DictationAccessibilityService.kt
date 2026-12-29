package dev.dictadolocal.android.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.dictadolocal.android.audio.StreamingAudioRecorder
import dev.dictadolocal.android.core.ApiException
import dev.dictadolocal.android.core.AppCategory
import dev.dictadolocal.android.core.AppConfig
import dev.dictadolocal.android.core.HistoryStore
import dev.dictadolocal.android.core.OpenAiCompatibleClient
import dev.dictadolocal.android.core.ParakeetModelManager
import dev.dictadolocal.android.core.SecureKeyStore
import dev.dictadolocal.android.core.SherpaOnnxParakeetEngine
import dev.dictadolocal.android.core.UserDataStore
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servicio de accesibilidad residente (proceso principal de la app):
 * - Escucha eventos de foco y ventanas con debounce de 100 ms.
 * - Muestra la burbuja/cápsula en Canvas puro solo cuando hay campo editable sin contraseña
 *   (o cuando forceShowBubble está activo).
 * - Gestiona cola de dictados, pre-calentamiento, audio en streaming y reintentos sin red.
 */
class DictationAccessibilityService : AccessibilityService(), CanvasOverlayView.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dictado-net").apply { isDaemon = true }
    }
    private val warmupPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dictado-warmup").apply { isDaemon = true }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var historyStore: HistoryStore
    private lateinit var recorder: StreamingAudioRecorder
    private var config: AppConfig = AppConfig()

    private var overlayView: CanvasOverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayAttached = false

    private var lastEditableNode: AccessibilityNodeInfo? = null
    private var lastDestinationApp: String? = null
    private var lastDestinationPackage: String? = null
    private var lastFailedEntryId: Long? = null
    private var pendingFocusCheck: Runnable? = null
    private var pendingFollowUpCheck: Runnable? = null
    private var noticeExpireRunnable: Runnable? = null
    private var imeEverObserved = false

    private val processingJobs = AtomicInteger(0)
    private val destroyed = AtomicBoolean(false)
    private val historyLock = Any()
    private var recordingFile: File? = null
    private var recordingPcmFile: File? = null
    private var recordingContextSnippet: String = ""

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (destroyed.get()) return
            when (intent.action) {
                AppConfig.ACTION_CONFIG_CHANGED -> {
                    config = AppConfig.load(applicationContext)
                    syncOverlayAppearance()
                    scheduleFocusCheck(0L)
                }
                AppConfig.ACTION_TOGGLE_FORCE_BUBBLE -> {
                    config = AppConfig.load(applicationContext)
                    scheduleFocusCheck(0L)
                }
                AppConfig.ACTION_RETRY_ENTRY -> {
                    val entryId = intent.getLongExtra(AppConfig.EXTRA_ENTRY_ID, -1L)
                    if (entryId > 0L) retryEntryById(entryId)
                }
            }
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (destroyed.get()) return
            if (intent.action == Intent.ACTION_SCREEN_OFF &&
                ::recorder.isInitialized && !recorder.isRecording() && processingJobs.get() <= 0
            ) {
                SherpaOnnxParakeetEngine.releaseAsync()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        destroyed.set(false)
        isRunning = true
        Log.i(TAG, "onServiceConnected")
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        historyStore = HistoryStore(applicationContext)
        recorder = StreamingAudioRecorder(applicationContext)
        config = AppConfig.load(applicationContext)
        historyStore.prune(config.retentionDays)
        // Limpiar audios temporales huérfanos de sesiones interrumpidas por muerte de proceso
        File(cacheDir, "audio").listFiles()?.forEach { it.delete() }

        val filter = IntentFilter().apply {
            addAction(AppConfig.ACTION_CONFIG_CHANGED)
            addAction(AppConfig.ACTION_TOGGLE_FORCE_BUBBLE)
            addAction(AppConfig.ACTION_RETRY_ENTRY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(broadcastReceiver, filter, RECEIVER_NOT_EXPORTED)
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(broadcastReceiver, filter)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }
        scheduleFocusCheck(100L)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_VIEW_FOCUSED &&
            type != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            type != AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) return

        if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            type == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
        ) {
            try {
                val src = event.source
                if (src != null) {
                    val pkg = src.packageName?.toString()
                    if (src.isEditable && !src.isPassword && pkg != packageName) {
                        releaseLastNode()
                        lastEditableNode = src
                        lastDestinationPackage = pkg
                        lastDestinationApp = appLabelFor(pkg)
                        scheduleFollowUpCheck(380L)
                    } else {
                        src.recycle()
                    }
                }
            } catch (_: Exception) {}
        }
        scheduleFocusCheck(FOCUS_DEBOUNCE_MS)
    }

    override fun onInterrupt() {
        // Sin estado bloqueante que interrumpir
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncOverlayAppearance()
        updateOverlayPosition()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Desde Android 14 (API 34) los niveles TRIM_MEMORY_RUNNING_* no se entregan;
        // respondemos a TRIM_MEMORY_UI_HIDDEN / TRIM_MEMORY_BACKGROUND en API 34+ y a
        // TRIM_MEMORY_RUNNING_LOW en versiones anteriores, liberando fuera del hilo principal.
        @Suppress("DEPRECATION")
        val shouldRelease = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            level >= TRIM_MEMORY_UI_HIDDEN
        } else {
            level >= TRIM_MEMORY_RUNNING_LOW
        }
        if (shouldRelease && ::recorder.isInitialized && !recorder.isRecording() && processingJobs.get() <= 0) {
            SherpaOnnxParakeetEngine.releaseAsync()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        @Suppress("DEPRECATION")
        super.onLowMemory()
        if (::recorder.isInitialized && !recorder.isRecording() && processingJobs.get() <= 0) {
            SherpaOnnxParakeetEngine.releaseAsync()
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        isRunning = false
        Log.i(TAG, "onDestroy")
        try { unregisterReceiver(broadcastReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(screenOffReceiver) } catch (_: Exception) {}
        mainHandler.removeCallbacksAndMessages(null)
        pendingFocusCheck = null
        pendingFollowUpCheck = null
        noticeExpireRunnable = null

        if (::recorder.isInitialized && recorder.isRecording()) {
            recorder.stop(cancel = true)
        }
        recordingFile?.delete()
        recordingPcmFile?.delete()
        recordingFile = null
        recordingPcmFile = null
        MicForegroundService.stop(applicationContext)

        detachOverlay("onDestroy")
        releaseLastNode()

        // Detener productores y cancelar red antes de cerrar recursos compartidos
        OpenAiCompatibleClient.cancelDictationCalls()
        networkPool.shutdownNow()
        warmupPool.shutdownNow()
        try { networkPool.awaitTermination(300, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        synchronized(historyLock) {
            if (::historyStore.isInitialized) {
                historyStore.close()
            }
        }
        SherpaOnnxParakeetEngine.releaseAsync()
        super.onDestroy()
    }

    // --- Detección eficiente de foco ----------------------------------------

    private fun scheduleFocusCheck(delayMs: Long) {
        pendingFocusCheck?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { evaluateVisibility() }
        pendingFocusCheck = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun scheduleFollowUpCheck(delayMs: Long) {
        pendingFollowUpCheck?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { evaluateVisibility() }
        pendingFollowUpCheck = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun evaluateVisibility() {
        if (destroyed.get()) return
        try {
            evaluateVisibilityUnsafe()
        } catch (err: Throwable) {
            Log.w(TAG, "evaluateVisibility error", err)
        }
    }

    private fun evaluateVisibilityUnsafe() {
        // Nunca ocultar mientras se graba, procesa o hay un aviso activo
        if (recorder.isRecording() || processingJobs.get() > 0 || noticeExpireRunnable != null) {
            ensureOverlayAttached("active-state(rec=${recorder.isRecording()},jobs=${processingJobs.get()},notice=${noticeExpireRunnable != null})")
            return
        }

        val focused = try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Exception) {
            null
        }

        var focusedEditableNow = false
        if (focused != null) {
            if (focused.isPassword) {
                focused.recycle()
                releaseLastNode()
                detachOverlay("password")
                return
            }
            if (focused.isEditable) {
                val pkg = focused.packageName?.toString()
                if (pkg == packageName) {
                    focused.recycle()
                    if (!config.forceShowBubble) {
                        releaseLastNode()
                        detachOverlay("own-app-editable")
                        return
                    }
                } else {
                    focusedEditableNow = true
                    releaseLastNode()
                    lastEditableNode = focused
                    lastDestinationPackage = pkg
                    lastDestinationApp = appLabelFor(pkg)
                }
            } else {
                focused.recycle()
            }
        }

        // Mostrar cuando el teclado está visible, cuando está forzado desde el Quick Settings Tile,
        // o en ROMs (como Xiaomi MIUI/HyperOS) que no exponen TYPE_INPUT_METHOD en getWindows()
        // siempre que haya un campo editable enfocado.
        val imeVisible = isImeWindowVisible()
        if (imeVisible) {
            pendingFollowUpCheck?.let { mainHandler.removeCallbacks(it) }
            pendingFollowUpCheck = null
        }
        val shouldShow = imeVisible || config.forceShowBubble || (!imeEverObserved && focusedEditableNow)
        if (shouldShow) {
            val reason = when {
                imeVisible -> "ime"
                config.forceShowBubble -> "forced"
                else -> "focused-no-ime-api"
            }
            ensureOverlayAttached(reason)
            overlayView?.setBubbleIdle()
            updateOverlayPosition()
        } else {
            releaseLastNode()
            detachOverlay("no-input(ime=$imeVisible,focused=$focusedEditableNow,forced=${config.forceShowBubble},imeObs=$imeEverObserved)")
        }
    }

    private fun isImeWindowVisible(): Boolean {
        return try {
            val metrics = resources.displayMetrics
            val screenW = metrics.widthPixels
            val screenH = metrics.heightPixels
            val rect = Rect()
            val visible = windows?.any { win ->
                if (win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return@any false
                win.getBoundsInScreen(rect)
                rect.intersect(0, 0, screenW, screenH) && rect.height() > 80 && rect.width() > 80
            } == true
            if (visible) imeEverObserved = true
            visible
        } catch (_: Exception) {
            false
        }
    }

    private fun appLabelFor(pkg: String?): String? {
        if (pkg.isNullOrBlank()) return null
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun releaseLastNode() {
        try { lastEditableNode?.recycle() } catch (_: Exception) {}
        lastEditableNode = null
    }

    // --- Gestión del overlay en WindowManager -------------------------------

    private fun resolveDarkTheme(): Boolean = when (config.themeMode) {
        AppConfig.THEME_DARK -> true
        AppConfig.THEME_LIGHT -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun syncOverlayAppearance() {
        overlayView?.let {
            it.holdToTalk = config.inputMode == AppConfig.MODE_HOLD
            it.idleAlpha = config.bubbleIdleAlpha
            it.isDarkTheme = resolveDarkTheme()
            it.squareShape = config.orbShape != AppConfig.SHAPE_PILL
            it.useGestureControl = config.recordControl != AppConfig.CONTROL_BUTTONS
        }
    }

    private fun ensureOverlayAttached(reason: String = "unspecified") {
        if (destroyed.get()) return
        val existing = overlayView
        // WindowManagerGlobal.addView() asigna view.parent síncronamente, mientras que
        // view.isAttachedToWindow solo pasa a true en el siguiente frame de Choreographer.
        // Comprobar ambos evita volver a llamar addView() sobre la misma vista (que lanzaba
        // IllegalStateException y ponía overlayAttached = false dejando la vista zombie en pantalla).
        if (existing != null && (existing.parent != null || existing.isAttachedToWindow)) {
            if (!overlayAttached) {
                Log.w(
                    TAG,
                    "ensureOverlayAttached($reason): resyncing overlayAttached=true (parent=${existing.parent != null}, attached=${existing.isAttachedToWindow})"
                )
                overlayAttached = true
            }
            syncOverlayAppearance()
            return
        }
        if (overlayAttached) {
            Log.w(TAG, "ensureOverlayAttached($reason): overlayAttached was true without parent/window, re-attaching")
            overlayAttached = false
        }
        val view = existing ?: CanvasOverlayView(this, this).also {
            overlayView = it
        }
        syncOverlayAppearance()
        val metrics = resources.displayMetrics
        val marginPx = (10 * metrics.density).toInt()
        val yPx = (metrics.heightPixels * config.bubbleYFraction).toInt()
        val isLeft = config.bubbleSide == AppConfig.SIDE_LEFT

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or (if (isLeft) Gravity.START else Gravity.END)
            x = marginPx
            y = yPx
        }
        overlayParams = params
        try {
            windowManager.addView(view, params)
            overlayAttached = true
            Log.i(TAG, "Overlay attached ($reason, type=ACCESSIBILITY)")
        } catch (err: Exception) {
            if (view.parent != null || view.isAttachedToWindow) {
                overlayAttached = true
                Log.w(TAG, "Overlay already added during attach ($reason)", err)
                return
            }
            Log.w(TAG, "TYPE_ACCESSIBILITY_OVERLAY failed ($reason), trying fallback", err)
            if (Settings.canDrawOverlays(this)) {
                try {
                    params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    windowManager.addView(view, params)
                    overlayAttached = true
                    Log.i(TAG, "Overlay attached ($reason, type=APPLICATION)")
                } catch (fallbackErr: Exception) {
                    Log.w(TAG, "TYPE_APPLICATION_OVERLAY fallback failed ($reason)", fallbackErr)
                    overlayAttached = view.parent != null || view.isAttachedToWindow
                }
            } else {
                overlayAttached = false
            }
        }
    }

    private fun detachOverlay(reason: String = "unspecified") {
        val view = overlayView
        if (view == null) {
            overlayAttached = false
            return
        }
        val inWindowManager = overlayAttached || view.parent != null || view.isAttachedToWindow
        if (!inWindowManager) return
        try {
            windowManager.removeViewImmediate(view)
        } catch (err: Exception) {
            Log.w(TAG, "removeViewImmediate failed ($reason), trying removeView", err)
            try {
                windowManager.removeView(view)
            } catch (err2: Exception) {
                Log.w(TAG, "removeView failed ($reason)", err2)
            }
        }
        val stillAttached = view.parent != null || view.isAttachedToWindow
        overlayAttached = stillAttached
        if (!stillAttached) {
            overlayView = null
            overlayParams = null
            Log.i(TAG, "Overlay detached ($reason)")
        } else {
            Log.w(TAG, "Overlay remained attached after detach attempt ($reason)")
        }
    }

    private fun updateOverlayPosition() {
        if (!overlayAttached) return
        val view = overlayView ?: return
        val params = overlayParams ?: return
        val metrics = resources.displayMetrics
        val shouldCenter = view.isExpandedForLayout() && config.recordPosition == AppConfig.POS_CENTER
        if (shouldCenter) {
            params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            params.x = 0
        } else {
            val isLeft = config.bubbleSide == AppConfig.SIDE_LEFT
            params.gravity = Gravity.TOP or (if (isLeft) Gravity.START else Gravity.END)
            params.x = (8 * metrics.density).toInt()
        }
        val baseY = (metrics.heightPixels * config.bubbleYFraction).toInt()
            .coerceIn((48 * metrics.density).toInt(), (metrics.heightPixels * 0.86f).toInt())
        params.y = (baseY - view.stretchOffsetPx()).coerceAtLeast(0)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {}
    }

    override fun onGestureThresholdHaptic() {
        hapticStrong()
    }

    // --- Callbacks táctiles de la burbuja/cápsula ---------------------------

    override fun onDragDelta(dx: Int, dy: Int) {
        if (!overlayAttached) return
        val view = overlayView ?: return
        val params = overlayParams ?: return
        val isLeft = config.bubbleSide == AppConfig.SIDE_LEFT
        params.x = (params.x + if (isLeft) dx else -dx).coerceAtLeast(0)
        params.y = (params.y + dy).coerceIn(40, resources.displayMetrics.heightPixels - 140)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {}
    }

    override fun onDragEnded() {
        val params = overlayParams ?: return
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val isLeftNow = config.bubbleSide == AppConfig.SIDE_LEFT
        val centerX = if (isLeftNow) params.x else (screenW - params.x)
        val newSide = if (centerX < screenW / 2) AppConfig.SIDE_LEFT else AppConfig.SIDE_RIGHT
        val newYFrac = (params.y.toFloat() / metrics.heightPixels.toFloat()).coerceIn(0.12f, 0.86f)
        config = AppConfig.update(applicationContext, notifyService = false) {
            it.copy(bubbleSide = newSide, bubbleYFraction = newYFrac)
        }
        updateOverlayPosition()
    }

    override fun onStartRecording() {
        if (destroyed.get() || recorder.isRecording()) return
        config = AppConfig.load(applicationContext)

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showNotice(CanvasOverlayView.NoticeKind.MICROPHONE, "Falta permiso de micrófono", 4500L)
            return
        }
        val isLocal = config.backend == AppConfig.BACKEND_LOCAL
        val apiKey = SecureKeyStore.loadApiKey(applicationContext)
        if (isLocal) {
            if (!ParakeetModelManager.isInstalled(applicationContext)) {
                showNotice(CanvasOverlayView.NoticeKind.ALERT, "Descarga Parakeet en Ajustes", 4500L)
                return
            }
        } else if (apiKey.isEmpty()) {
            showNotice(CanvasOverlayView.NoticeKind.ALERT, "Configura tu clave API", 4500L)
            return
        }

        clearNoticeTimer()
        hapticTick(18L)
        recordingContextSnippet = readFocusedContextSnippet()

        // Pre-calentar en paralelo mientras el usuario habla:
        // - En modo local: solo pre-carga Parakeet en RAM (cero tráfico de red).
        // - En modo API: calienta socket TCP+TLS+HTTP/2.
        if (isLocal) {
            warmupPool.execute { SherpaOnnxParakeetEngine.warmup(applicationContext) }
        } else if (apiKey.isNotEmpty()) {
            val cfgSnapshot = config
            warmupPool.execute { OpenAiCompatibleClient.warmup(cfgSnapshot, apiKey) }
        }

        val dir = File(cacheDir, "audio").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val aacFile = File(dir, "rec_$stamp.m4a")
        val pcmFile = if (isLocal) File(dir, "rec_$stamp.pcm") else null
        recordingFile = aacFile
        recordingPcmFile = pcmFile

        MicForegroundService.start(applicationContext, "Grabando dictado…")
        try {
            recorder.start(
                targetFile = aacFile,
                pcmOutFile = pcmFile,
                onMaxDurationReached = { mainHandler.post { if (!destroyed.get()) onStopRecording() } },
                onDeadMic = {
                    mainHandler.post {
                        if (destroyed.get() || !recorder.isRecording()) return@post
                        recorder.stop(cancel = true)
                        recordingFile?.delete()
                        recordingPcmFile?.delete()
                        recordingFile = null
                        recordingPcmFile = null
                        maybeStopForeground()
                        showNotice(CanvasOverlayView.NoticeKind.MICROPHONE, "Revisa el micrófono", 5000L)
                    }
                },
                onCaptureError = { reason ->
                    mainHandler.post {
                        if (destroyed.get() || !recorder.isRecording()) return@post
                        recorder.stop(cancel = true)
                        recordingFile?.delete()
                        recordingPcmFile?.delete()
                        recordingFile = null
                        recordingPcmFile = null
                        maybeStopForeground()
                        showNotice(CanvasOverlayView.NoticeKind.MICROPHONE, reason, 5000L)
                    }
                }
            )
            ensureOverlayAttached("start-recording")
            overlayView?.setRecording(recorder.levels) { recorder.levelsWritePos }
            updateOverlayPosition()
        } catch (_: Exception) {
            if (recorder.isRecording()) {
                recorder.stop(cancel = true)
            }
            recordingFile?.delete()
            recordingPcmFile?.delete()
            recordingFile = null
            recordingPcmFile = null
            maybeStopForeground()
            showNotice(CanvasOverlayView.NoticeKind.MICROPHONE, "Error al abrir micrófono", 4500L)
        }
    }

    private fun readFocusedContextSnippet(): String {
        val node = try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: lastEditableNode
        } catch (_: Exception) {
            lastEditableNode
        } ?: return ""
        return try {
            if (!node.isEditable || node.isPassword || node.isShowingHintText) return ""
            val txt = node.text?.toString()?.trim().orEmpty()
            val hint = node.hintText?.toString()?.trim().orEmpty()
            if (txt.isEmpty() || (hint.isNotEmpty() && txt == hint)) return ""
            txt.takeLast(180)
        } catch (_: Exception) {
            ""
        } finally {
            if (node !== lastEditableNode) {
                try { node.recycle() } catch (_: Exception) {}
            }
        }
    }

    override fun onStopRecording() {
        if (destroyed.get() || !recorder.isRecording()) return
        hapticTick(14L)
        val outcome = recorder.stop(cancel = false)
        recordingFile = null
        recordingPcmFile = null
        // El micrófono ya se liberó: detener el FGS de tipo microphone inmediatamente
        MicForegroundService.stop(applicationContext)

        if (outcome.deadMic) {
            showNotice(CanvasOverlayView.NoticeKind.MICROPHONE, "Revisa el micrófono", 5000L)
            return
        }
        val audioFile = outcome.pcmFile ?: outcome.file
        if (outcome.tooShort || audioFile == null) {
            showNotice(CanvasOverlayView.NoticeKind.NEUTRAL, "Grabación muy corta", 1400L)
            return
        }

        val destLabel = lastDestinationApp
        val destPkg = lastDestinationPackage
        val cfgSnapshot = config
        val duration = outcome.durationSec
        val isPcm = outcome.pcmFile != null
        val contextSnippet = recordingContextSnippet

        enqueueAudioJob(
            audioFile = audioFile,
            isPcmLocal = isPcm,
            durationSec = duration,
            destination = destLabel,
            destinationPkg = destPkg,
            cfg = cfgSnapshot,
            contextSnippet = contextSnippet,
            retryEntryId = null,
        )
    }

    override fun onCancelRecording() {
        if (destroyed.get() || !recorder.isRecording()) return
        hapticTick(10L)
        recorder.stop(cancel = true)
        recordingFile?.delete()
        recordingPcmFile?.delete()
        recordingFile = null
        recordingPcmFile = null
        MicForegroundService.stop(applicationContext)
        showNotice(CanvasOverlayView.NoticeKind.NEUTRAL, "Cancelado", 1200L)
    }

    override fun onRetryFailed() {
        if (destroyed.get()) return
        val id = lastFailedEntryId ?: return
        retryEntryById(id)
    }

    private fun retryEntryById(entryId: Long) {
        if (destroyed.get()) return
        val entry = synchronized(historyLock) {
            if (destroyed.get() || !::historyStore.isInitialized) null else historyStore.getById(entryId)
        } ?: return
        val path = entry.audioPath ?: return
        val file = File(path)
        if (!file.exists()) {
            showNotice(CanvasOverlayView.NoticeKind.ALERT, "Audio temporal no disponible", 3000L)
            return
        }

        val cfgSnapshot = AppConfig.load(applicationContext)
        val isPcm = file.name.endsWith(".pcm")
        enqueueAudioJob(
            audioFile = file,
            isPcmLocal = isPcm,
            durationSec = entry.durationSec ?: 0.0,
            destination = entry.destination,
            destinationPkg = null,
            cfg = cfgSnapshot,
            contextSnippet = "",
            retryEntryId = entryId,
        )
    }

    private fun enqueueAudioJob(
        audioFile: File,
        isPcmLocal: Boolean,
        durationSec: Double,
        destination: String?,
        destinationPkg: String?,
        cfg: AppConfig,
        contextSnippet: String,
        retryEntryId: Long?,
    ) {
        if (destroyed.get()) return
        val count = processingJobs.incrementAndGet()
        if (!recorder.isRecording()) {
            clearNoticeTimer()
            ensureOverlayAttached("enqueue-job")
            overlayView?.setProcessing(count)
            updateOverlayPosition()
        }
        try {
            networkPool.execute {
                processAudioJob(
                    audioFile = audioFile,
                    isPcmLocal = isPcmLocal,
                    durationSec = durationSec,
                    destination = destination,
                    destinationPkg = destinationPkg,
                    cfg = cfg,
                    contextSnippet = contextSnippet,
                    retryEntryId = retryEntryId,
                )
            }
        } catch (err: Throwable) {
            Log.w(TAG, "No se pudo encolar trabajo de transcripción", err)
            finishJob()
            if (retryEntryId == null) {
                persistFailedAudio(audioFile)
            }
            showNotice(CanvasOverlayView.NoticeKind.ALERT, "Servicio detenido", 3000L)
        }
    }

    // --- Pipeline de red / local + corrección + diccionario + snippets ------

    private fun processAudioJob(
        audioFile: File,
        isPcmLocal: Boolean,
        durationSec: Double,
        destination: String?,
        destinationPkg: String?,
        cfg: AppConfig,
        contextSnippet: String,
        retryEntryId: Long?,
    ) {
        var handedOffToMain = false
        try {
            if (destroyed.get()) return
            val apiKey = SecureKeyStore.loadApiKey(applicationContext)
            val dictEntries = UserDataStore.loadDictionary(applicationContext)
            val dictPrompt = UserDataStore.dictionaryAsPrompt(dictEntries)
            val snippets = UserDataStore.loadSnippets(applicationContext)
            val styles = UserDataStore.loadStyles(applicationContext)
            val appStyle = styles.forCategory(AppCategory.forPackage(destinationPkg))

            val stt = if (isPcmLocal) {
                SherpaOnnxParakeetEngine.transcribePcmFile(applicationContext, audioFile)
            } else {
                OpenAiCompatibleClient.transcribe(audioFile, cfg, apiKey, contextSnippet, dictPrompt)
            }
            if (destroyed.get()) return
            if (stt.text.isBlank()) {
                audioFile.delete()
                handedOffToMain = mainHandler.post {
                    try {
                        if (!destroyed.get()) {
                            showNotice(CanvasOverlayView.NoticeKind.NEUTRAL, "Sin texto reconocido", 1800L)
                        }
                    } finally {
                        finishJob()
                    }
                }
                return
            }

            // 1) Alias fonéticos del diccionario (100 % local, <1 ms)
            val afterAliases = UserDataStore.applyDictionaryAliases(stt.text, dictEntries)
            // 2) Snippets locales (100 % local, <1 ms)
            val afterSnippets = UserDataStore.applySnippets(afterAliases, snippets)
            val snippetExpanded = afterSnippets != afterAliases

            // 3) Corrección LLM con estilo por app en español (solo en modo API, nunca en modo local)
            val allowRemoteCorrection = !isPcmLocal && cfg.backend != AppConfig.BACKEND_LOCAL
            val corrected = if (allowRemoteCorrection && !snippetExpanded && cfg.correctionEnabled && apiKey.isNotEmpty()) {
                OpenAiCompatibleClient.correctText(
                    rawText = afterSnippets,
                    config = cfg,
                    apiKey = apiKey,
                    contextSnippet = contextSnippet,
                    dictionaryTerms = dictPrompt,
                    style = appStyle,
                )
            } else {
                null
            }
            if (destroyed.get()) return
            val rawCandidate = corrected?.text ?: UserDataStore.applyLocalStyle(afterSnippets, appStyle)
            val finalText = UserDataStore.applySnippets(
                UserDataStore.applyDictionaryAliases(rawCandidate, dictEntries),
                snippets
            )
            val rawText = if (finalText != stt.text) stt.text else null

            // Borrar audio temporal tras transcribir con éxito
            audioFile.delete()

            handedOffToMain = mainHandler.post {
                var finished = false
                try {
                    if (destroyed.get()) return@post
                    val liveFocused = try {
                        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    } catch (_: Exception) {
                        null
                    }
                    val sameApp = destinationPkg == null ||
                        liveFocused?.packageName?.toString() == destinationPkg
                    val targetNode = when {
                        liveFocused != null && sameApp -> liveFocused
                        destinationPkg == null -> lastEditableNode
                        else -> null // El usuario cambió de app mientras transcribía: ir a portapapeles
                    }
                    val result = TextInserter.insert(
                        context = applicationContext,
                        targetNode = targetNode,
                        text = finalText,
                        autoInsert = cfg.autoInsert
                    )
                    if (liveFocused != null && liveFocused !== lastEditableNode) {
                        try { liveFocused.recycle() } catch (_: Exception) {}
                    }

                    synchronized(historyLock) {
                        if (!destroyed.get() && ::historyStore.isInitialized) {
                            try {
                                if (retryEntryId != null) {
                                    historyStore.updateAfterRetry(
                                        entryId = retryEntryId,
                                        text = finalText,
                                        state = result.state,
                                        reason = result.reason,
                                        raw = rawText
                                    )
                                } else {
                                    historyStore.add(
                                        text = finalText,
                                        state = result.state,
                                        reason = result.reason,
                                        destination = destination,
                                        durationSec = durationSec,
                                        raw = rawText
                                    )
                                }
                            } catch (dbErr: Exception) {
                                Log.w(TAG, "Error guardando historial tras transcripción", dbErr)
                            }
                        }
                    }
                    lastFailedEntryId = null
                    finished = true
                    finishJob()
                    hapticTick(22L)

                    when (result.state) {
                        HistoryStore.STATE_INSERTED ->
                            showNotice(CanvasOverlayView.NoticeKind.INSERTED, "Escrito", 1200L)
                        HistoryStore.STATE_PASTED ->
                            showNotice(CanvasOverlayView.NoticeKind.PASTED, "Pegado", 2000L)
                        else ->
                            showNotice(CanvasOverlayView.NoticeKind.CLIPBOARD, "Copiado al portapapeles", 4500L)
                    }
                } catch (err: Throwable) {
                    Log.w(TAG, "Error finalizando transcripción en hilo principal", err)
                } finally {
                    if (!finished) finishJob()
                }
            }
        } catch (err: Throwable) {
            if (destroyed.get()) return
            // Nunca dejar escapar una excepción en el servicio (evita que Android desactive Accesibilidad)
            val isFatal = (err as? ApiException)?.fatal == true
            val savedPath = if (isFatal) null else persistFailedAudio(audioFile)
            if (savedPath == null) audioFile.delete()
            val errMsg = when (err) {
                is ApiException -> err.message ?: "Error al transcribir"
                is OutOfMemoryError -> "Sin memoria suficiente"
                else -> "Error: ${err.message?.take(48) ?: err.javaClass.simpleName}"
            }
            val entryId = synchronized(historyLock) {
                if (destroyed.get() || !::historyStore.isInitialized) {
                    null
                } else {
                    try {
                        if (retryEntryId != null) {
                            historyStore.updateAfterRetry(retryEntryId, "", HistoryStore.STATE_FAILED, errMsg, null)
                            retryEntryId
                        } else {
                            historyStore.add(
                                text = "",
                                state = HistoryStore.STATE_FAILED,
                                reason = errMsg,
                                destination = destination,
                                durationSec = durationSec,
                                audioPath = savedPath
                            )
                        }
                    } catch (dbErr: Exception) {
                        Log.w(TAG, "Error guardando fallo en historial", dbErr)
                        null
                    }
                }
            }
            handedOffToMain = mainHandler.post {
                var finished = false
                try {
                    if (destroyed.get()) return@post
                    lastFailedEntryId = if (savedPath != null && entryId != null) entryId else null
                    finished = true
                    finishJob()
                    val label = if (savedPath != null && entryId != null) "$errMsg · Reintentar" else errMsg
                    val kind = if (savedPath != null && entryId != null) {
                        CanvasOverlayView.NoticeKind.ERROR_RETRY
                    } else {
                        CanvasOverlayView.NoticeKind.ALERT
                    }
                    showNotice(kind, label, if (savedPath != null && entryId != null) 7500L else 5500L)
                } catch (uiErr: Throwable) {
                    Log.w(TAG, "Error mostrando aviso de fallo", uiErr)
                } finally {
                    if (!finished) finishJob()
                }
            }
        } finally {
            if (!handedOffToMain) {
                val posted = mainHandler.post { finishJob() }
                if (!posted) {
                    processingJobs.decrementAndGet().coerceAtLeast(0)
                }
            }
        }
    }

    private fun persistFailedAudio(source: File): String? {
        if (!source.exists()) return null
        return try {
            val dir = File(filesDir, "failed_audio").apply { mkdirs() }
            val dest = File(dir, source.name)
            if (source.renameTo(dest)) {
                dest.absolutePath
            } else {
                source.copyTo(dest, overwrite = true)
                source.delete()
                dest.absolutePath
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun finishJob() {
        val remaining = processingJobs.decrementAndGet().coerceAtLeast(0)
        if (destroyed.get()) return
        if (remaining > 0) {
            if (!recorder.isRecording()) {
                overlayView?.setProcessing(remaining)
                updateOverlayPosition()
            }
        } else if (!recorder.isRecording() && noticeExpireRunnable == null) {
            evaluateVisibility()
        }
    }

    private fun maybeStopForeground() {
        if (!recorder.isRecording()) {
            MicForegroundService.stop(applicationContext)
        }
    }

    // --- Avisos y háptica ---------------------------------------------------

    private fun clearNoticeTimer() {
        noticeExpireRunnable?.let { mainHandler.removeCallbacks(it) }
        noticeExpireRunnable = null
    }

    private fun showNotice(kind: CanvasOverlayView.NoticeKind, text: String, durationMs: Long) {
        // Nunca pisar una grabación en curso ni resucitar overlay tras onDestroy()
        if (destroyed.get() || recorder.isRecording()) return
        clearNoticeTimer()
        ensureOverlayAttached("notice-$kind")
        overlayView?.setNotice(kind, text)
        updateOverlayPosition()
        val r = Runnable {
            noticeExpireRunnable = null
            if (recorder.isRecording()) return@Runnable
            val remaining = processingJobs.get()
            if (remaining > 0) {
                ensureOverlayAttached("notice-expired-processing")
                overlayView?.setProcessing(remaining)
                updateOverlayPosition()
            } else {
                evaluateVisibility()
            }
        }
        noticeExpireRunnable = r
        mainHandler.postDelayed(r, durationMs)
    }

    @Suppress("DEPRECATION")
    private fun hapticStrong() {
        if (!config.hapticsEnabled) return
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
        } catch (_: Exception) {
            hapticTick(28L)
        }
    }

    @Suppress("DEPRECATION")
    private fun hapticTick(durationMs: Long) {
        if (!config.hapticsEnabled) return
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "DictadoAccessibility"
        private const val FOCUS_DEBOUNCE_MS = 100L
        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
