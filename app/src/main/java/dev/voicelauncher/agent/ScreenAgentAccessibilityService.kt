package dev.voicelauncher.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Choreographer
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.voicelauncher.AppFontManager
import dev.voicelauncher.R
import java.io.ByteArrayOutputStream
import java.util.Locale

class CapturedScreenshot(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val mimeType: String = "image/jpeg",
    val gridPixels: IntArray? = null,
    val gridWidth: Int = 0,
    val gridHeight: Int = 0,
    val waitedForMotionMs: Long = 0L,
)

enum class VerticalScrollState {
    UNKNOWN,
    CAN_SCROLL_DOWN,
    AT_BOTTOM,
}

data class ResolvedTapTarget(
    val x: Int,
    val y: Int,
    val targetLabel: String?,
    val snappedFromX: Int? = null,
    val snappedFromY: Int? = null,
    val snappedFromLabel: String? = null,
    val labelMismatch: Boolean = false,
) {
    val wasSnapped: Boolean
        get() = snappedFromX != null && snappedFromY != null
}

class ScreenAgentAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var overlayView: View? = null
    private var overlayShadowLayout: OverlayShadowLayout? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null
    private var overlayStatusText: TextView? = null
    private var overlayDotDrawable: GradientDrawable? = null
    private var bottomStopOverlayView: View? = null
    private var bottomStopLayoutParams: WindowManager.LayoutParams? = null
    @Volatile private var bottomStopSuppressedForChoice = false
    private var choiceOverlay: AgentChoiceOverlay? = null
    private var onStopCallback: (() -> Unit)? = null
    @Volatile private var lastScreenshotSrcW: Int = 0
    @Volatile private var lastScreenshotSrcH: Int = 0
    @Volatile private var lastUiEventElapsedMs: Long = 0L
    @Volatile private var lastWindowChangeElapsedMs: Long = 0L
    @Volatile private var lastScrollEventElapsedMs: Long = 0L
    @Volatile private var lastSubmitElapsedMs: Long = 0L

    private fun activeAppRoot(): AccessibilityNodeInfo? {
        val activeRoot = rootInActiveWindow
        val activePkg = activeRoot?.packageName?.toString()
        if (activeRoot != null && activePkg != packageName) {
            return activeRoot
        }
        val appWinRoot = runCatching {
            val appWins = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            (appWins.firstOrNull { it.isActive } ?: appWins.maxByOrNull { it.layer })?.root
        }.getOrNull()
        return appWinRoot ?: activeRoot
    }

    fun currentPackageName(): String? = activeAppRoot()?.packageName?.toString()

    fun lastUiEventElapsedMs(): Long = lastUiEventElapsedMs

    fun lastWindowChangeElapsedMs(): Long = lastWindowChangeElapsedMs

    fun lastScrollEventElapsedMs(): Long = lastScrollEventElapsedMs

    fun lastSubmitElapsedMs(): Long = lastSubmitElapsedMs

    fun isImeVisible(): Boolean = runCatching {
        windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    }.getOrDefault(false)

    /**
     * Language-agnostic structural check for whether an active, unoccluded editable text input
     * (e.g. search bar, query box, form field) is currently present in the foreground screen.
     * Filters out background-fragment EditTexts occluded by a full-screen foreground layer in
     * single-Activity apps.
     */
    fun hasVisibleEditableInput(): Boolean {
        val root = activeAppRoot() ?: return false
        val (w, h) = fullScreenSize()
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (focused != null && isUnoccludedEditable(focused, w, h)) {
            return true
        }
        return findUnoccludedEditable(root, w, h) != null
    }

    private fun isUnoccludedEditable(
        node: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
    ): Boolean {
        if (!node.isVisibleToUser || !isEditable(node)) return false
        if (screenW <= 0 || screenH <= 0) return true
        return !isOccludedByLaterForegroundLayer(node, screenW, screenH)
    }

    private fun isOccludedByLaterForegroundLayer(
        target: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
    ): Boolean {
        val tr = Rect()
        target.getBoundsInScreen(tr)
        if (tr.width() <= 0 || tr.height() <= 0) return true
        val cx = tr.centerX()
        val cy = tr.centerY()
        val minLayerW = (screenW * 0.70f).toInt()
        val minLayerH = (screenH * 0.50f).toInt()

        var cur: AccessibilityNodeInfo? = target
        var depth = 0
        while (cur != null && depth < 64) {
            val parent = cur.parent ?: break
            var curIdx = -1
            val count = parent.childCount
            for (i in 0 until count) {
                if (parent.getChild(i) == cur) {
                    curIdx = i
                    break
                }
            }
            if (curIdx >= 0) {
                val curDo = cur.drawingOrder
                for (i in 0 until count) {
                    if (i == curIdx) continue
                    val sib = parent.getChild(i) ?: continue
                    if (!sib.isVisibleToUser) continue
                    val sibDo = sib.drawingOrder
                    val drawnAbove = if (curDo > 0 && sibDo > 0 && curDo != sibDo) {
                        sibDo > curDo
                    } else {
                        i > curIdx
                    }
                    if (!drawnAbove) continue
                    val sr = Rect()
                    sib.getBoundsInScreen(sr)
                    if (sr.width() >= minLayerW && sr.height() >= minLayerH &&
                        sr.contains(cx, cy) && hasOpaqueContentCoveringPoint(sib, cx, cy, minLayerW, minLayerH)
                    ) {
                        return true
                    }
                }
            }
            cur = parent
            depth++
        }
        return false
    }

    private fun hasOpaqueContentCoveringPoint(
        node: AccessibilityNodeInfo,
        cx: Int,
        cy: Int,
        minLayerW: Int,
        minLayerH: Int,
    ): Boolean {
        var textNodes = 0
        var coversPointWithConcreteView = false
        var visited = 0
        val r = Rect()
        fun dfs(n: AccessibilityNodeInfo) {
            if ((coversPointWithConcreteView && textNodes >= 3) || visited >= 140 || !n.isVisibleToUser) return
            visited++
            val hasLabel = !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank()
            if (hasLabel) textNodes++
            if (!coversPointWithConcreteView && (n.isScrollable || n.isClickable || hasLabel)) {
                n.getBoundsInScreen(r)
                if (r.contains(cx, cy) &&
                    (hasLabel || ((n.isScrollable || n.isClickable) && r.width() >= minLayerW && r.height() >= minLayerH))
                ) {
                    coversPointWithConcreteView = true
                }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                dfs(c)
                if (coversPointWithConcreteView && textNodes >= 3) return
            }
        }
        dfs(node)
        return coversPointWithConcreteView && textNodes >= 3
    }

    /**
     * Language-agnostic structural inspection of vertical scrollability in the active window.
     * Supports native RecyclerView/NestedScrollView (ACTION_SCROLL_DOWN/UP), WebView/Flutter/hybrid
     * vertical scrollers (ACTION_SCROLL_FORWARD/BACKWARD on non-horizontal containers), and a
     * bounded off-screen descendant fallback when scrollable/WebView containers omit scroll actions.
     */
    fun inspectVerticalScrollState(): VerticalScrollState {
        val root = activeAppRoot() ?: return VerticalScrollState.UNKNOWN
        val (w, h) = fullScreenSize()
        if (w <= 0 || h <= 0) return VerticalScrollState.UNKNOWN

        val scrollDownId = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        val scrollUpId = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
        val scrollLeftId = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
        val scrollRightId = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
        val scrollForwardId = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id
        val scrollBackwardId = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id

        var explicitCanDown = false
        var explicitCanUp = false
        var genericCanDown = false
        var genericCanUp = false
        var fallbackCanDown = false
        var fallbackCanUp = false

        fun dfs(node: AccessibilityNodeInfo) {
            if (explicitCanDown || !node.isVisibleToUser) return
            val actions = node.actionList
            var hasDown = false
            var hasUp = false
            var hasLeft = false
            var hasRight = false
            var hasForward = false
            var hasBackward = false
            for (action in actions) {
                when (action.id) {
                    scrollDownId -> hasDown = true
                    scrollUpId -> hasUp = true
                    scrollLeftId -> hasLeft = true
                    scrollRightId -> hasRight = true
                    scrollForwardId -> hasForward = true
                    scrollBackwardId -> hasBackward = true
                }
            }
            val cls = node.className?.toString().orEmpty()
            val isWebView = cls.contains("WebView", ignoreCase = true)
            val hasExplicitVert = hasDown || hasUp
            val hasGenericScroll = hasForward || hasBackward
            val shouldInspectBounds = hasExplicitVert || hasGenericScroll || node.isScrollable || isWebView

            if (shouldInspectBounds) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val nw = r.width().coerceAtLeast(0)
                val nh = r.height().coerceAtLeast(0)
                val isPrimaryViewport = nw >= w * 0.55f && nh >= h * 0.30f
                if (isPrimaryViewport && !isOccludedByLaterForegroundLayer(node, w, h)) {
                    if (hasExplicitVert) {
                        if (hasDown) {
                            explicitCanDown = true
                            return
                        }
                        if (hasUp) {
                            explicitCanUp = true
                        }
                    } else {
                        val isExplicitHoriz = hasLeft || hasRight ||
                            cls.contains("Horizontal", ignoreCase = true) ||
                            cls.contains("ViewPager", ignoreCase = true) ||
                            cls.contains("TabLayout", ignoreCase = true)
                        if (!isExplicitHoriz && !isLikelyHorizontalContainer(node, r)) {
                            if (hasGenericScroll) {
                                if (hasForward) genericCanDown = true
                                if (hasBackward) genericCanUp = true
                            } else if ((node.isScrollable || isWebView) && !genericCanDown && !fallbackCanDown) {
                                val (below, above) = inspectOffscreenVerticalDescendants(node, r, w, h)
                                if (below) fallbackCanDown = true
                                if (above) fallbackCanUp = true
                            }
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                dfs(c)
                if (explicitCanDown) return
            }
        }
        runCatching { dfs(root) }
        return when {
            explicitCanDown || genericCanDown || fallbackCanDown -> VerticalScrollState.CAN_SCROLL_DOWN
            explicitCanUp || genericCanUp || fallbackCanUp -> VerticalScrollState.AT_BOTTOM
            else -> VerticalScrollState.UNKNOWN
        }
    }

    private fun isLikelyHorizontalContainer(node: AccessibilityNodeInfo, containerRect: Rect): Boolean {
        val count = node.childCount.coerceAtMost(12)
        if (count < 2) return false
        var minCx = Int.MAX_VALUE
        var maxCx = Int.MIN_VALUE
        var minCy = Int.MAX_VALUE
        var maxCy = Int.MIN_VALUE
        var horizOverflow = false
        var vertOverflow = false
        var sampled = 0
        val r = Rect()
        for (i in 0 until count) {
            val c = node.getChild(i) ?: continue
            if (!c.isVisibleToUser) continue
            c.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) continue
            sampled++
            val cx = r.centerX()
            val cy = r.centerY()
            if (cx < minCx) minCx = cx
            if (cx > maxCx) maxCx = cx
            if (cy < minCy) minCy = cy
            if (cy > maxCy) maxCy = cy
            if (r.right > containerRect.right + 16 || r.left < containerRect.left - 16) horizOverflow = true
            if (r.bottom > containerRect.bottom + 16 || r.top < containerRect.top - 16) vertOverflow = true
        }
        if (sampled < 2) return false
        if (horizOverflow && !vertOverflow) return true
        val spreadX = maxCx - minCx
        val spreadY = maxCy - minCy
        return spreadX > containerRect.width() * 0.45f && spreadY < containerRect.height() * 0.12f
    }

    private fun inspectOffscreenVerticalDescendants(
        container: AccessibilityNodeInfo,
        containerRect: Rect,
        screenW: Int,
        screenH: Int,
    ): Pair<Boolean, Boolean> {
        val visibleBottom = minOf(containerRect.bottom, screenH)
        val visibleTop = maxOf(containerRect.top, 0)
        val marginPx = (screenH * 0.03f).toInt().coerceAtLeast(24)
        var hasBelow = false
        var hasAbove = false
        var visited = 0
        val r = Rect()

        fun scan(node: AccessibilityNodeInfo) {
            if ((hasBelow && hasAbove) || visited >= 240) return
            visited++
            val hasSemanticContent = !node.text.isNullOrBlank() ||
                !node.contentDescription.isNullOrBlank() ||
                node.isClickable ||
                node.isCheckable
            if (hasSemanticContent) {
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 && r.right > 0 && r.left < screenW) {
                    if (r.bottom > visibleBottom + marginPx) {
                        hasBelow = true
                    }
                    if (r.top < visibleTop - marginPx) {
                        hasAbove = true
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                scan(c)
                if (hasBelow && hasAbove) return
            }
        }

        for (i in 0 until container.childCount) {
            val c = container.getChild(i) ?: continue
            scan(c)
            if (hasBelow && hasAbove) break
        }
        return hasBelow to hasAbove
    }

    /**
     * Returns the full physical screen pixel dimensions matching takeScreenshot() coordinates.
     * Avoids resources.displayMetrics.heightPixels, which excludes system bars/cutouts and
     * causes a 100-220px vertical offset on edge-to-edge Android 15/16 devices.
     */
    private fun fullScreenSize(): Pair<Int, Int> {
        val sw = lastScreenshotSrcW
        val sh = lastScreenshotSrcH
        if (sw > 0 && sh > 0) return sw to sh
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
            val b = wm?.maximumWindowMetrics?.bounds
            if (b != null && b.width() > 0 && b.height() > 0) {
                return b.width() to b.height()
            }
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "ScreenAgentAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        // Ignore our own status/choice overlay updates.
        if (pkg == packageName) return
        val type = event.eventType
        // Ignore periodic SystemUI status-bar ticks while keeping window state transitions.
        if (pkg == "com.android.systemui" && type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val now = SystemClock.elapsedRealtime()
        when (type) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastWindowChangeElapsedMs = now
                lastUiEventElapsedMs = now
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                lastUiEventElapsedMs = now
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                lastScrollEventElapsedMs = now
                lastUiEventElapsedMs = now
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "ScreenAgentAccessibilityService interrupted")
    }

    override fun onDestroy() {
        hideAgentOverlay()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun showAgentOverlay(status: String, onStop: () -> Unit) {
        onStopCallback = onStop
        choiceOverlay?.dismiss(notifyCancel = false)
        mainHandler.post {
            val existing = overlayStatusText
            if (overlayView != null && existing != null) {
                existing.text = status
                bottomStopSuppressedForChoice = false
                ensureBottomStopOverlayOnMain()
                return@post
            }
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@post
            val density = resources.displayMetrics.density
            val uiContext = ContextThemeWrapper(this, R.style.Theme_VoiceLauncher)

            val dotDrawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#33BCCC"))
            }
            val dot = View(uiContext).apply {
                background = dotDrawable
            }
            val textView = TextView(uiContext).apply {
                text = status
                textSize = 13f
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val topStopSizePx = (28 * density).toInt()
            val stopBtn = createAgentStopButton(uiContext, diameterDp = 28f) {
                onStopCallback?.invoke()
            }

            val pillCornerRadius = 24f * density
            val pillDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = pillCornerRadius
                setColor(OVERLAY_BG)
            }
            val pill = LinearLayout(uiContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (16 * density).toInt(),
                    (10 * density).toInt(),
                    (10 * density).toInt(),
                    (10 * density).toInt(),
                )
                background = pillDrawable
                addView(
                    dot,
                    LinearLayout.LayoutParams((8 * density).toInt(), (8 * density).toInt()).apply {
                        marginEnd = (10 * density).toInt()
                    },
                )
                addView(
                    textView,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (12 * density).toInt()
                    },
                )
                addView(
                    stopBtn,
                    LinearLayout.LayoutParams(topStopSizePx, topStopSizePx),
                )
            }

            val shadowPadH = (22 * density).toInt()
            val shadowPadTop = (16 * density).toInt()
            val shadowPadBottom = (32 * density).toInt()
            val screenW = resources.displayMetrics.widthPixels
            val pillWidth = ((screenW * 0.88f).toInt())
                .coerceAtMost((screenW - shadowPadH * 2).coerceAtLeast((200 * density).toInt()))
            val shadowHost = OverlayShadowLayout(uiContext, cornerRadiusPx = pillCornerRadius).apply {
                setShadowProfile(
                    ambientBlurDp = 14f,
                    ambientOffsetYDp = 6f,
                    ambientAlpha = 155,
                    contactBlurDp = 5f,
                    contactOffsetYDp = 2f,
                    contactAlpha = 125,
                )
                setPadding(shadowPadH, shadowPadTop, shadowPadH, shadowPadBottom)
                addView(
                    pill,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }

            val lp = WindowManager.LayoutParams(
                pillWidth + shadowPadH * 2,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (44 * density - shadowPadTop).toInt().coerceAtLeast(0)
            }

            runCatching {
                AppFontManager.applyToTree(shadowHost)
                if (safeAddOverlayView(wm, shadowHost, lp)) {
                    overlayView = shadowHost
                    overlayShadowLayout = shadowHost
                    overlayLayoutParams = lp
                    overlayStatusText = textView
                    overlayDotDrawable = dotDrawable
                }
            }.onFailure {
                Log.e(TAG, "Failed to attach agent overlay", it)
            }

            bottomStopSuppressedForChoice = false
            ensureBottomStopOverlayOnMain()
        }
    }

    private fun isAddedToWindowManager(view: View?): Boolean =
        view != null && (view.parent != null || view.isAttachedToWindow)

    private fun safeAddOverlayView(wm: WindowManager, view: View, lp: WindowManager.LayoutParams): Boolean {
        if (isAddedToWindowManager(view)) return true
        return runCatching {
            wm.addView(view, lp)
            true
        }.onFailure {
            Log.e(TAG, "Failed to add overlay view to WindowManager", it)
        }.getOrDefault(false)
    }

    private fun safeRemoveOverlayView(wm: WindowManager, view: View?): Boolean {
        if (view == null || !isAddedToWindowManager(view)) return false
        return runCatching {
            wm.removeViewImmediate(view)
            true
        }.recoverCatching {
            wm.removeView(view)
            true
        }.onFailure {
            Log.w(TAG, "Failed to remove overlay view from WindowManager: ${it.message}")
        }.getOrDefault(false)
    }

    private fun resolveBottomBarInsetPx(wm: WindowManager, density: Float): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metricsResult = runCatching {
                val insets = wm.currentWindowMetrics.windowInsets
                val nav = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                val status = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())
                val gesture = insets.getInsetsIgnoringVisibility(WindowInsets.Type.mandatorySystemGestures())
                val tappable = insets.getInsetsIgnoringVisibility(WindowInsets.Type.tappableElement())
                val cutout = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
                val bottomMax = maxOf(nav.bottom, gesture.bottom, tappable.bottom, cutout.bottom)
                val hasAnySystemInsets =
                    bottomMax > 0 || nav.left > 0 || nav.right > 0 || status.top > 0
                if (hasAnySystemInsets) bottomMax else null
            }.getOrNull()
            if (metricsResult != null) return metricsResult
        }
        return (36 * density).toInt()
    }

    private fun ensureBottomStopOverlayOnMain() {
        if (bottomStopSuppressedForChoice || overlayView == null) return
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
        val existing = bottomStopOverlayView
        val existingLp = bottomStopLayoutParams
        if (existing != null && existingLp != null) {
            safeAddOverlayView(wm, existing, existingLp)
            return
        }
        val density = resources.displayMetrics.density
        val uiContext = ContextThemeWrapper(this, R.style.Theme_VoiceLauncher)
        val btnDiameterDp = 56f
        val btnSizePx = (btnDiameterDp * density).toInt()
        val stopBtn = createAgentStopButton(uiContext, diameterDp = btnDiameterDp) {
            onStopCallback?.invoke()
        }
        val shadowPadH = (22 * density).toInt()
        val shadowPadTop = (16 * density).toInt()
        val shadowPadBottom = (30 * density).toInt()
        val shadowHost = OverlayShadowLayout(uiContext, cornerRadiusPx = btnSizePx * 0.5f).apply {
            setShadowProfile(
                ambientBlurDp = 16f,
                ambientOffsetYDp = 7f,
                ambientAlpha = 175,
                contactBlurDp = 5.5f,
                contactOffsetYDp = 2.5f,
                contactAlpha = 135,
            )
            setPadding(shadowPadH, shadowPadTop, shadowPadH, shadowPadBottom)
            addView(
                stopBtn,
                FrameLayout.LayoutParams(btnSizePx, btnSizePx),
            )
        }
        val bottomBarInsetPx = resolveBottomBarInsetPx(wm, density)
        val bottomClearancePx = (24 * density).toInt()
        val lp = WindowManager.LayoutParams(
            btnSizePx + shadowPadH * 2,
            btnSizePx + shadowPadTop + shadowPadBottom,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (bottomBarInsetPx + bottomClearancePx - shadowPadBottom).coerceAtLeast(0)
        }
        if (safeAddOverlayView(wm, shadowHost, lp)) {
            bottomStopOverlayView = shadowHost
            bottomStopLayoutParams = lp
        }
    }

    private fun setBottomStopSuppressedForChoice(suppressed: Boolean) {
        mainHandler.post {
            bottomStopSuppressedForChoice = suppressed
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@post
            if (suppressed) {
                safeRemoveOverlayView(wm, bottomStopOverlayView)
            } else {
                ensureBottomStopOverlayOnMain()
            }
        }
    }

    fun updateAgentOverlay(status: String) {
        mainHandler.post {
            overlayStatusText?.text = status
        }
    }

    fun setOverlayWaitingForUser(waiting: Boolean) {
        mainHandler.post {
            if (waiting) {
                overlayDotDrawable?.setColor(Color.parseColor("#DCC372"))
                overlayStatusText?.typeface = AppFontManager.bold(this)
                overlayShadowLayout?.setShadowProfile(
                    ambientBlurDp = 18f,
                    ambientOffsetYDp = 8f,
                    ambientAlpha = 185,
                    contactBlurDp = 6f,
                    contactOffsetYDp = 2.5f,
                    contactAlpha = 140,
                )
            } else {
                overlayDotDrawable?.setColor(Color.parseColor("#33BCCC"))
                overlayStatusText?.typeface = AppFontManager.regular(this)
                overlayShadowLayout?.setShadowProfile(
                    ambientBlurDp = 14f,
                    ambientOffsetYDp = 6f,
                    ambientAlpha = 155,
                    contactBlurDp = 5f,
                    contactOffsetYDp = 2f,
                    contactAlpha = 125,
                )
            }
        }
    }

    fun showUserChoice(
        question: String,
        options: List<String>,
        onResult: (UserChoiceResult) -> Unit,
    ) {
        showUserChoices(
            questions = listOf(UserChoiceQuestion(question = question, options = options)),
            onStepChanged = null,
            onResult = onResult,
        )
    }

    fun showUserChoices(
        questions: List<UserChoiceQuestion>,
        onStepChanged: ((stepIndex: Int, current: UserChoiceQuestion) -> Unit)? = null,
        onResult: (UserChoiceResult) -> Unit,
    ) {
        setBottomStopSuppressedForChoice(true)
        val overlay = choiceOverlay ?: AgentChoiceOverlay(
            ContextThemeWrapper(this, R.style.Theme_VoiceLauncher),
            mainHandler,
        ).also { choiceOverlay = it }
        overlay.show(questions, onStepChanged) { result ->
            onResult(result)
            if (result is UserChoiceResult.Selected || result is UserChoiceResult.SelectedBatch) {
                setBottomStopSuppressedForChoice(false)
            }
        }
    }

    fun showAgentFailure(reason: String) {
        setBottomStopSuppressedForChoice(true)
        val overlay = choiceOverlay ?: AgentChoiceOverlay(
            ContextThemeWrapper(this, R.style.Theme_VoiceLauncher),
            mainHandler,
        ).also { choiceOverlay = it }
        overlay.showFailure(reason)
    }

    fun showAgentResult(answer: String) {
        setBottomStopSuppressedForChoice(true)
        val overlay = choiceOverlay ?: AgentChoiceOverlay(
            ContextThemeWrapper(this, R.style.Theme_VoiceLauncher),
            mainHandler,
        ).also { choiceOverlay = it }
        overlay.showResult(answer)
    }

    fun dismissUserChoice(notifyCancel: Boolean = false) {
        choiceOverlay?.dismiss(notifyCancel = notifyCancel)
        if (!notifyCancel) {
            setBottomStopSuppressedForChoice(false)
        }
    }

    fun hideAgentOverlay(dismissBottomOverlay: Boolean = true) {
        onStopCallback = null
        if (dismissBottomOverlay) {
            choiceOverlay?.dismiss(notifyCancel = true)
        }
        mainHandler.post {
            bottomStopSuppressedForChoice = false
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
            val topView = overlayView
            overlayView = null
            overlayShadowLayout = null
            overlayLayoutParams = null
            overlayStatusText = null
            overlayDotDrawable = null
            val bottomView = bottomStopOverlayView
            bottomStopOverlayView = null
            bottomStopLayoutParams = null
            if (wm != null) {
                safeRemoveOverlayView(wm, topView)
                safeRemoveOverlayView(wm, bottomView)
            }
        }
    }

    private class DetachedFloatingOverlays(
        val topView: View?,
        val topLp: WindowManager.LayoutParams?,
        val bottomView: View?,
        val bottomLp: WindowManager.LayoutParams?,
    ) {
        val anyDetached: Boolean
            get() = topView != null || bottomView != null
    }

    private fun detachFloatingOverlaysOnMain(wm: WindowManager?): DetachedFloatingOverlays {
        if (wm == null) return DetachedFloatingOverlays(null, null, null, null)
        var dTop: View? = null
        var dTopLp: WindowManager.LayoutParams? = null
        var dBottom: View? = null
        var dBottomLp: WindowManager.LayoutParams? = null
        val ov = overlayView
        val lp = overlayLayoutParams
        if (ov != null && lp != null && safeRemoveOverlayView(wm, ov)) {
            dTop = ov
            dTopLp = lp
        }
        val bv = bottomStopOverlayView
        val blp = bottomStopLayoutParams
        if (bv != null && blp != null && safeRemoveOverlayView(wm, bv)) {
            dBottom = bv
            dBottomLp = blp
        }
        return DetachedFloatingOverlays(dTop, dTopLp, dBottom, dBottomLp)
    }

    private fun restoreFloatingOverlaysOnMain(wm: WindowManager?, detached: DetachedFloatingOverlays?) {
        if (wm == null || detached == null) return
        val topToRestore = detached.topView
        val topLpToRestore = detached.topLp
        if (topToRestore != null && topLpToRestore != null && overlayView === topToRestore) {
            safeAddOverlayView(wm, topToRestore, topLpToRestore)
        }
        val bottomToRestore = detached.bottomView
        val bottomLpToRestore = detached.bottomLp
        if (bottomToRestore != null && bottomLpToRestore != null &&
            !bottomStopSuppressedForChoice &&
            bottomStopOverlayView === bottomToRestore
        ) {
            safeAddOverlayView(wm, bottomToRestore, bottomLpToRestore)
        }
    }

    private class RawCapturedFrame(
        val bitmap: Bitmap,
        val width: Int,
        val height: Int,
        val gridPixels: IntArray?,
    )

    private fun grabRawFrame(maxHeight: Int, allowRateLimitRetry: Boolean = true): RawCapturedFrame? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = java.util.concurrent.CountDownLatch(1)
        var frame: RawCapturedFrame? = null
        var failureCode = 0
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hb = screenshot.hardwareBuffer
                        try {
                            val hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                            if (hwBmp != null) {
                                val srcW = hwBmp.width
                                val srcH = hwBmp.height
                                lastScreenshotSrcW = srcW
                                lastScreenshotSrcH = srcH
                                val scale = (maxHeight.toFloat() / srcH.coerceAtLeast(1)).coerceAtMost(1f)
                                val dstW = (srcW * scale).toInt().coerceAtLeast(1)
                                val dstH = (srcH * scale).toInt().coerceAtLeast(1)
                                val soft = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                hwBmp.recycle()
                                if (soft != null) {
                                    val scaled = Bitmap.createScaledBitmap(soft, dstW, dstH, true)
                                    if (scaled !== soft) soft.recycle()
                                    val gridPixels = runCatching {
                                        val thumb = Bitmap.createScaledBitmap(scaled, DIFF_GRID_W, DIFF_GRID_H, true)
                                        val pixels = IntArray(DIFF_GRID_W * DIFF_GRID_H)
                                        thumb.getPixels(pixels, 0, DIFF_GRID_W, 0, 0, DIFF_GRID_W, DIFF_GRID_H)
                                        if (thumb !== scaled) thumb.recycle()
                                        pixels
                                    }.getOrNull()
                                    frame = RawCapturedFrame(
                                        bitmap = scaled,
                                        width = dstW,
                                        height = dstH,
                                        gridPixels = gridPixels,
                                    )
                                }
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "Screenshot processing failed: ${t.message}")
                        } finally {
                            runCatching { hb.close() }
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        failureCode = errorCode
                        Log.w(TAG, "takeScreenshot failed: errorCode=$errorCode")
                        latch.countDown()
                    }
                },
            )
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "takeScreenshot exception: ${t.message}")
        }
        if (frame == null && allowRateLimitRetry &&
            failureCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT &&
            !Thread.currentThread().isInterrupted
        ) {
            runCatching { Thread.sleep(220L) }
            return grabRawFrame(maxHeight, allowRateLimitRetry = false)
        }
        return frame
    }

    private fun computeFrameMotionFrac(
        prev: IntArray,
        curr: IntArray,
        w: Int,
        h: Int,
        startRowFrac: Float = 0.06f,
        endRowFrac: Float = 0.96f,
    ): Float {
        val expected = w * h
        if (w <= 0 || h <= 0 || prev.size != expected || curr.size != expected) return 0f
        // Exclude top status bar (and optionally top status overlay) and bottom gesture pill.
        val startRow = (h * startRowFrac).toInt().coerceIn(0, h - 1)
        val endRow = (h * endRowFrac).toInt().coerceIn(startRow + 1, h)
        var total = 0
        var changed = 0
        for (y in startRow until endRow) {
            val offset = y * w
            for (x in 0 until w) {
                val idx = offset + x
                val c1 = prev[idx]
                val c2 = curr[idx]
                val dr = kotlin.math.abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
                val dg = kotlin.math.abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
                val db = kotlin.math.abs((c1 and 0xFF) - (c2 and 0xFF))
                if (maxOf(dr, dg, db) >= MOTION_CHANNEL_THRESHOLD) {
                    changed++
                }
                total++
            }
        }
        return if (total > 0) changed.toFloat() / total.toFloat() else 0f
    }

    /**
     * Fast lightweight 32x64 visual grid probe (without detaching overlays or JPEG-encoding)
     * used between batched actions to detect unexpected page transitions, dialogs, or auto-scrolls.
     */
    fun captureVisualGridProbe(): IntArray? {
        val frame = grabRawFrame(maxHeight = 512, allowRateLimitRetry = false) ?: return null
        frame.bitmap.recycle()
        return frame.gridPixels
    }

    /**
     * Compares two 32x64 visual grids over the main body region (excluding the top status-pill band
     * and bottom gesture bar) to detect significant screen layout shifts between batched actions.
     */
    fun computeBodyLayoutDiffFrac(prevGrid: IntArray, currGrid: IntArray): Float {
        return computeFrameMotionFrac(
            prev = prevGrid,
            curr = currGrid,
            w = DIFF_GRID_W,
            h = DIFF_GRID_H,
            startRowFrac = 0.14f,
            endRowFrac = 0.95f,
        )
    }

    /**
     * Captures a downscaled JPEG screenshot (API 30+) while fully detaching the agent status overlay
     * and waiting for SurfaceFlinger to composite a clean frame so the overlay never obscures top
     * app bars or search inputs in the image sent to the VLM.
     * When [waitForVisualStability] is true, probes lightweight 32x64 thumbnails until consecutive
     * frames stop moving so slow programmatic smooth-scrolls or sheet animations settle completely
     * before returning the final encoded screenshot.
     */
    fun captureScreenshot(
        maxHeight: Int = 1024,
        waitForVisualStability: Boolean = false,
    ): CapturedScreenshot? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val t0 = System.currentTimeMillis()
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        val choiceOv = choiceOverlay
        var detached: DetachedFloatingOverlays? = null
        var hidChoiceOverlay = false

        val hideLatch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            val d = detachFloatingOverlaysOnMain(wm)
            detached = d
            if (choiceOv != null && choiceOv.setTemporarilyHiddenOnMain(true)) {
                hidChoiceOverlay = true
            }
            if (d.anyDetached || hidChoiceOverlay) {
                val choreographer = Choreographer.getInstance()
                choreographer.postFrameCallback {
                    choreographer.postFrameCallback {
                        hideLatch.countDown()
                    }
                }
            } else {
                hideLatch.countDown()
            }
        }
        hideLatch.await(250, java.util.concurrent.TimeUnit.MILLISECONDS)
        val detachedOverlay = detached?.anyDetached == true
        if (detachedOverlay || hidChoiceOverlay) {
            // Allow SurfaceFlinger to commit the overlay-free display frame before takeScreenshot().
            runCatching { Thread.sleep(35) }
        }

        val overlaysRestored = java.util.concurrent.atomic.AtomicBoolean(false)
        fun restoreOverlaysOnce() {
            if (!overlaysRestored.compareAndSet(false, true)) return
            val toRestore = detached
            if (toRestore?.anyDetached != true && !hidChoiceOverlay) return
            val restoreAction = Runnable {
                restoreFloatingOverlaysOnMain(wm, toRestore)
                if (hidChoiceOverlay) {
                    choiceOv?.setTemporarilyHiddenOnMain(false)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                restoreAction.run()
            } else {
                mainHandler.post(restoreAction)
            }
        }

        var currentFrame: RawCapturedFrame? = null
        var motionWaitMs = 0L
        return try {
            currentFrame = grabRawFrame(maxHeight)
            if (waitForVisualStability && currentFrame?.gridPixels != null) {
                val motionStart = SystemClock.elapsedRealtime()
                while (!Thread.currentThread().isInterrupted &&
                    SystemClock.elapsedRealtime() - motionStart < MOTION_MAX_WAIT_MS
                ) {
                    try {
                        Thread.sleep(MOTION_PROBE_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    val nextFrame = grabRawFrame(maxHeight) ?: break
                    val prevGrid = currentFrame?.gridPixels
                    val nextGrid = nextFrame.gridPixels
                    val changedFrac = if (prevGrid != null && nextGrid != null) {
                        computeFrameMotionFrac(prevGrid, nextGrid, DIFF_GRID_W, DIFF_GRID_H)
                    } else {
                        0f
                    }
                    currentFrame?.bitmap?.recycle()
                    currentFrame = nextFrame
                    if (changedFrac < MOTION_CHANGED_FRAC_THRESHOLD) {
                        break
                    }
                    motionWaitMs = SystemClock.elapsedRealtime() - motionStart
                    Log.i(
                        TAG,
                        "Visual motion detected (changed=${"%.3f".format(Locale.ROOT, changedFrac)}), waiting (${motionWaitMs}ms)",
                    )
                }
            }
            restoreOverlaysOnce()
            val finalFrame = currentFrame ?: return null
            currentFrame = null
            val baos = ByteArrayOutputStream()
            finalFrame.bitmap.compress(Bitmap.CompressFormat.JPEG, SCREENSHOT_JPEG_QUALITY, baos)
            finalFrame.bitmap.recycle()
            val bytes = baos.toByteArray()
            val motionTag = if (motionWaitMs > 0L) " motionWait=${motionWaitMs}ms" else ""
            Log.i(
                TAG,
                "Screenshot ${finalFrame.width}x${finalFrame.height} (${bytes.size / 1024}KB jpeg) in ${System.currentTimeMillis() - t0}ms detachedOverlay=$detachedOverlay$motionTag",
            )
            CapturedScreenshot(
                bytes = bytes,
                width = finalFrame.width,
                height = finalFrame.height,
                mimeType = "image/jpeg",
                gridPixels = finalFrame.gridPixels,
                gridWidth = if (finalFrame.gridPixels != null) DIFF_GRID_W else 0,
                gridHeight = if (finalFrame.gridPixels != null) DIFF_GRID_H else 0,
                waitedForMotionMs = motionWaitMs,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "captureScreenshot exception: ${t.message}")
            null
        } finally {
            currentFrame?.bitmap?.recycle()
            restoreOverlaysOnce()
        }
    }

    private fun imageCoordToScreenPx(x: Int, y: Int, imgW: Int, imgH: Int): Pair<Float, Float> {
        val (w, h) = fullScreenSize()
        val safeW = imgW.coerceAtLeast(1)
        val safeH = imgH.coerceAtLeast(1)
        val sx = ((x.coerceIn(0, safeW - 1) + 0.5f) / safeW.toFloat()) * w
        val sy = ((y.coerceIn(0, safeH - 1) + 0.5f) / safeH.toFloat()) * h
        return sx to sy
    }

    private fun screenPxToImageCoord(px: Float, py: Float, imgW: Int, imgH: Int): Pair<Int, Int> {
        val (w, h) = fullScreenSize()
        val safeScreenW = w.coerceAtLeast(1).toFloat()
        val safeScreenH = h.coerceAtLeast(1).toFloat()
        val ix = ((px / safeScreenW) * imgW).toInt().coerceIn(0, (imgW - 1).coerceAtLeast(0))
        val iy = ((py / safeScreenH) * imgH).toInt().coerceIn(0, (imgH - 1).coerceAtLeast(0))
        return ix to iy
    }

    /**
     * Language-agnostic Accessibility-grounded tap resolver.
     * Inspects the visible unoccluded UI element at screenshot pixel ([x], [y]). When [expectedLabel]
     * is provided and the element at ([x], [y]) does NOT match [expectedLabel], searches visible
     * unoccluded interactive nodes on screen for an unambiguous match and snaps to its center so
     * VLM spatial/column drift (e.g. tapping the adjacent column in a 2-column grid) hits the
     * intended option on the first attempt.
     */
    fun resolveTapTarget(
        x: Int,
        y: Int,
        imgW: Int,
        imgH: Int,
        expectedLabel: String?,
    ): ResolvedTapTarget {
        val root = activeAppRoot()
            ?: return ResolvedTapTarget(x = x, y = y, targetLabel = null)
        val (w, h) = fullScreenSize()
        if (w <= 0 || h <= 0) {
            return ResolvedTapTarget(x = x, y = y, targetLabel = null)
        }
        val (sx, sy) = imageCoordToScreenPx(x, y, imgW, imgH)
        val px = sx.toInt()
        val py = sy.toInt()

        val deepestAtPoint = findDeepestVisibleNodeAt(root, px, py, w, h)
        val deepestLabel = deepestAtPoint?.let { directNodeLabel(it) }
        val hitContainer = deepestAtPoint?.let { findCompactInteractiveContainer(it, w, h) }
        val hitSubLabels = if (hitContainer != null) collectSubLabels(hitContainer) else emptyList()
        val hitCombined = hitSubLabels.joinToString(" ").trim().ifEmpty { null }
        val actualLabel = (deepestLabel ?: hitCombined ?: labelAtImageCoord(x, y, imgW, imgH))
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.ifEmpty { null }

        val cleanExpected = expectedLabel?.trim().orEmpty()
        if (cleanExpected.isEmpty()) {
            return ResolvedTapTarget(x = x, y = y, targetLabel = actualLabel)
        }

        val hitCheckLabels = buildList {
            if (!deepestLabel.isNullOrEmpty()) add(deepestLabel)
            addAll(hitSubLabels)
        }
        val hitScore = TapLabelMatcher.scoreMatch(
            expectedLabel = cleanExpected,
            candidateText = hitCombined ?: actualLabel.orEmpty(),
            subLabels = hitCheckLabels,
        )
        if (hitScore.isMatch) {
            return ResolvedTapTarget(x = x, y = y, targetLabel = actualLabel)
        }

        // Element at (x, y) does not match expectedLabel; scan visible unoccluded screen elements.
        val expCompact = TapLabelMatcher.compact(TapLabelMatcher.normalize(cleanExpected))
        if (expCompact.isEmpty()) {
            return ResolvedTapTarget(x = x, y = y, targetLabel = actualLabel)
        }

        data class SnapCandidate(
            val cx: Float,
            val cy: Float,
            val displayLabel: String,
            val score: TapLabelMatcher.MatchScore,
            val interactive: Boolean,
            val distSq: Float,
        )

        val safeScreen = Rect(0, (h * 0.04f).toInt(), w, (h * 0.97f).toInt())
        val candidates = mutableListOf<SnapCandidate>()
        val seenBounds = HashSet<String>()
        val tmpRect = Rect()
        val visRect = Rect()

        fun scanCandidates(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            node.getBoundsInScreen(tmpRect)
            if (tmpRect.width() <= 0 || tmpRect.height() <= 0) return

            val isHugeWrapper = tmpRect.height() > h * 0.45f ||
                (tmpRect.width() > w * 0.96f && tmpRect.height() > h * 0.35f)
            val selfInteractive = isNodeInteractive(node)

            if (!isHugeWrapper) {
                visRect.set(tmpRect)
                if (visRect.intersect(safeScreen) && visRect.width() >= 16 && visRect.height() >= 16) {
                    val direct = directNodeLabel(node)
                    val score: TapLabelMatcher.MatchScore
                    val display: String?
                    if (selfInteractive) {
                        val subs = collectSubLabels(node)
                        val combined = subs.joinToString(" ").trim().ifEmpty { direct.orEmpty() }
                        score = TapLabelMatcher.scoreMatch(cleanExpected, combined, subs)
                        display = direct ?: combined.ifEmpty { null }
                    } else if (direct != null && tmpRect.height() <= h * 0.25f) {
                        // Only evaluate non-interactive leaf when it has no compact interactive ancestor
                        // (otherwise its interactive ancestor is scored directly above).
                        val compactParent = findCompactInteractiveContainer(node, w, h)
                        if (compactParent == null) {
                            score = TapLabelMatcher.scoreMatch(cleanExpected, direct)
                            display = direct
                        } else {
                            score = TapLabelMatcher.NO_MATCH
                            display = null
                        }
                    } else {
                        score = TapLabelMatcher.NO_MATCH
                        display = null
                    }

                    if (score.isMatch && !display.isNullOrBlank() &&
                        !isOccludedByLaterForegroundLayer(node, w, h)
                    ) {
                        val key = "${visRect.left},${visRect.top},${visRect.right},${visRect.bottom}"
                        if (seenBounds.add(key)) {
                            val cx = visRect.exactCenterX()
                            val cy = visRect.exactCenterY()
                            val dx = cx - sx
                            val dy = cy - sy
                            candidates.add(
                                SnapCandidate(
                                    cx = cx,
                                    cy = cy,
                                    displayLabel = display.replace(Regex("\\s+"), " ").trim(),
                                    score = score,
                                    interactive = selfInteractive,
                                    distSq = dx * dx + dy * dy,
                                ),
                            )
                        }
                    }
                }
            }

            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                scanCandidates(c)
            }
        }
        runCatching { scanCandidates(root) }

        if (candidates.isEmpty()) {
            return ResolvedTapTarget(
                x = x,
                y = y,
                targetLabel = actualLabel,
                labelMismatch = !actualLabel.isNullOrBlank(),
            )
        }

        // Prefer interactive controls strictly over static non-clickable text, then best match score,
        // then closest target to the VLM's aimed coordinate.
        candidates.sortWith(
            compareByDescending<SnapCandidate> { it.interactive }
                .thenByDescending { it.score }
                .thenBy { it.distSq },
        )
        val best = candidates.first()
        val runnerUp = candidates.getOrNull(1)
        val appExposesClickableControls = hitContainer != null
        val acceptSnap = when {
            best.interactive && best.score.tier >= TapLabelMatcher.TIER_SEGMENT -> true
            !best.interactive && !appExposesClickableControls && best.score.tier == TapLabelMatcher.TIER_EXACT -> true
            best.score.tier == TapLabelMatcher.TIER_SUBSTRING && best.interactive -> {
                val maxAllowedExtra = maxOf(20, expCompact.length * 3)
                val reasonableLength = best.score.extraLen <= maxAllowedExtra
                val unambiguous = runnerUp == null ||
                    !runnerUp.interactive ||
                    runnerUp.score < best.score
                reasonableLength && unambiguous
            }
            else -> false
        }

        if (!acceptSnap) {
            return ResolvedTapTarget(
                x = x,
                y = y,
                targetLabel = actualLabel,
                labelMismatch = !actualLabel.isNullOrBlank(),
            )
        }

        val (snappedX, snappedY) = screenPxToImageCoord(best.cx, best.cy, imgW, imgH)
        Log.i(
            TAG,
            "resolveTapTarget: snapped ($x,$y '${actualLabel ?: "-"}') -> ($snappedX,$snappedY '${best.displayLabel.take(32)}') for label='$cleanExpected' tier=${best.score.tier} extra=${best.score.extraLen} interactive=${best.interactive}",
        )
        return ResolvedTapTarget(
            x = snappedX,
            y = snappedY,
            targetLabel = best.displayLabel,
            snappedFromX = x,
            snappedFromY = y,
            snappedFromLabel = actualLabel,
            labelMismatch = false,
        )
    }

    private fun isNodeInteractive(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable || node.isCheckable) return true
        val clickId = AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id
        return node.actionList.any { it.id == clickId }
    }

    private fun directNodeLabel(node: AccessibilityNodeInfo): String? {
        return node.text?.toString()?.trim()?.ifEmpty { null }
            ?: node.contentDescription?.toString()?.trim()?.ifEmpty { null }
    }

    private fun findDeepestVisibleNodeAt(
        node: AccessibilityNodeInfo,
        px: Int,
        py: Int,
        screenW: Int,
        screenH: Int,
    ): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val r = Rect()
        node.getBoundsInScreen(r)
        if (!r.contains(px, py)) return null
        val childCount = node.childCount
        if (childCount > 0) {
            val ordered = ArrayList<Pair<Int, AccessibilityNodeInfo>>(childCount)
            for (i in 0 until childCount) {
                val c = node.getChild(i) ?: continue
                ordered.add(i to c)
            }
            ordered.sortWith(
                compareByDescending<Pair<Int, AccessibilityNodeInfo>> { it.second.drawingOrder }
                    .thenByDescending { it.first },
            )
            for ((_, c) in ordered) {
                val found = findDeepestVisibleNodeAt(c, px, py, screenW, screenH)
                if (found != null) return found
            }
        }
        return if (!isOccludedByLaterForegroundLayer(node, screenW, screenH)) node else null
    }

    private fun findCompactInteractiveContainer(
        start: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
    ): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = start
        var depth = 0
        val r = Rect()
        while (cur != null && depth <= 4) {
            cur.getBoundsInScreen(r)
            val tooLarge = r.height() > screenH * 0.42f ||
                (r.width() > screenW * 0.96f && r.height() > screenH * 0.35f)
            if (tooLarge) return null
            if (isNodeInteractive(cur)) return cur
            cur = cur.parent
            depth++
        }
        return null
    }

    private fun collectSubLabels(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        var visited = 0
        var totalChars = 0
        fun dfs(n: AccessibilityNodeInfo) {
            if (visited >= 24 || totalChars >= 180 || !n.isVisibleToUser) return
            visited++
            val lbl = directNodeLabel(n)
            if (!lbl.isNullOrEmpty()) {
                val clean = lbl.replace(Regex("\\s+"), " ").trim()
                if (clean.isNotEmpty() && clean !in out) {
                    out.add(clean)
                    totalChars += clean.length
                }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                dfs(c)
                if (visited >= 24 || totalChars >= 180) return
            }
        }
        dfs(root)
        return out
    }

    /**
     * Taps pixel coordinates of the captured screenshot (0..imgW-1, 0..imgH-1) mapped to physical screen pixels.
     */
    fun tapAtImageCoord(x: Int, y: Int, imgW: Int, imgH: Int): Boolean {
        val (w, h) = fullScreenSize()
        val (sx, sy) = imageCoordToScreenPx(x, y, imgW, imgH)
        Log.i(TAG, "tapAtImageCoord($x,$y in ${imgW}x$imgH) -> px=(${sx.toInt()},${sy.toInt()}) screen=${w}x$h")
        return dispatchTap(sx, sy)
    }

    /**
     * Returns the deepest visible Accessibility text/contentDescription containing screenshot pixel (x, y),
     * used for status labels and action history logging on coordinate taps.
     */
    fun labelAtImageCoord(x: Int, y: Int, imgW: Int, imgH: Int): String? {
        val root = activeAppRoot() ?: return null
        val (sx, sy) = imageCoordToScreenPx(x, y, imgW, imgH)
        val px = sx.toInt()
        val py = sy.toInt()
        var bestLabel: String? = null
        var bestArea = Long.MAX_VALUE
        fun dfs(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            val r = Rect()
            node.getBoundsInScreen(r)
            if (!r.contains(px, py)) return
            val label = node.text?.toString()?.trim()?.ifEmpty { null }
                ?: node.contentDescription?.toString()?.trim()?.ifEmpty { null }
            val area = r.width().toLong() * r.height().toLong()
            if (label != null && area <= bestArea) {
                bestArea = area
                bestLabel = label
            }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                dfs(c)
            }
        }
        dfs(root)
        return bestLabel?.replace(Regex("\\s+"), " ")?.trim()?.ifEmpty { null }
    }

    /**
     * Detects whether a heads-up notification or system overlay banner (excluding the thin status bar)
     * is currently covering screenshot pixel (x, y), so taps near the top of the screen never
     * accidentally click through an incoming notification and hijack the foreground app.
     */
    fun hasSystemNotificationOverlayAt(x: Int, y: Int, imgW: Int, imgH: Int): Boolean {
        val (w, h) = fullScreenSize()
        if (w <= 0 || h <= 0) return false
        val (sx, sy) = imageCoordToScreenPx(x, y, imgW, imgH)
        val px = sx.toInt()
        val py = sy.toInt()
        val statusBarMaxH = (h * 0.055f).toInt()
        return runCatching {
            val r = Rect()
            windows.any { win ->
                if (win.type != AccessibilityWindowInfo.TYPE_SYSTEM) return@any false
                val pkg = win.root?.packageName?.toString().orEmpty()
                if (pkg == packageName) return@any false
                win.getBoundsInScreen(r)
                val isHeadsUpBanner = r.top < h * 0.25f && r.height() > statusBarMaxH && r.bottom < h * 0.60f
                isHeadsUpBanner && r.contains(px, py)
            }
        }.getOrDefault(false)
    }

    /**
     * Language-agnostic structural check for multiline/message composer inputs using Android
     * AccessibilityNodeInfo / InputType metadata rather than localized hint text.
     */
    private fun isStructuralMessageComposer(node: AccessibilityNodeInfo): Boolean {
        val inputType = node.inputType
        val textClass = inputType and InputType.TYPE_MASK_CLASS
        val flags = inputType and InputType.TYPE_MASK_FLAGS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val isMultiLine = node.isMultiLine ||
            (textClass == InputType.TYPE_CLASS_TEXT && (flags and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0)
        val isMessageVariation = textClass == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE ||
                variation == InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE
            )
        return isMultiLine || isMessageVariation
    }

    private fun isStructuralUriInput(node: AccessibilityNodeInfo): Boolean {
        val inputType = node.inputType
        val textClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return textClass == InputType.TYPE_CLASS_TEXT && variation == InputType.TYPE_TEXT_VARIATION_URI
    }

    /**
     * Taps screenshot pixel (x, y) to focus/activate an input field, injects [text] via ACTION_SET_TEXT,
     * and submits via IME Enter ONLY when [submit] is requested (or the field is structurally a URI bar)
     * and the target is not a structural multiline/message composer.
     */
    fun typeAtImageCoord(
        xImg: Int,
        yImg: Int,
        imgW: Int,
        imgH: Int,
        text: String,
        submit: Boolean = false,
    ): Boolean {
        val (w, h) = fullScreenSize()
        val (initX, initY) = imageCoordToScreenPx(xImg, yImg, imgW, imgH)
        var x = initX
        var y = initY
        var px = x.toInt()
        var py = y.toInt()

        val initRoot = activeAppRoot()
        // If the model aimed slightly off an already-visible unoccluded EditText, snap to the closest
        // one within local proximity (never jumping across screen bands or onto occluded fragments).
        if (initRoot != null && findEditableAtPoint(initRoot, px, py, w, h) == null) {
            val snappedEdit = findNearestEditable(
                root = initRoot,
                px = px,
                py = py,
                screenW = w,
                screenH = h,
                maxDistancePx = h * 0.12f,
                excludeMessageComposers = submit,
            )
            if (snappedEdit != null) {
                val sr = Rect()
                snappedEdit.getBoundsInScreen(sr)
                x = sr.exactCenterX()
                y = sr.exactCenterY()
                px = x.toInt()
                py = y.toInt()
                Log.i(TAG, "typeAtImageCoord($xImg,$yImg in ${imgW}x$imgH): snapped to nearby EditText px=($px,$py)")
            }
        }

        // Skip redundant tap+sleep if an unoccluded editable input field at (px, py) is already focused.
        val existingFocus = initRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?.takeIf { isUnoccludedEditable(it, w, h) }
        val alreadyFocusedHere = existingFocus != null && run {
            val r = Rect()
            existingFocus.getBoundsInScreen(r)
            r.contains(px, py)
        }
        if (!alreadyFocusedHere) {
            dispatchTap(x, y)
            // Poll briefly until the tapped field (or a newly opened foreground EditText) gains input focus.
            var waitedMs = 0
            while (waitedMs < 640) {
                val stepMs = if (waitedMs == 0) 80 else 40
                runCatching { Thread.sleep(stepMs.toLong()) }
                waitedMs += stepMs
                val pollRoot = activeAppRoot() ?: continue
                val focusedNow = pollRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?.takeIf { isUnoccludedEditable(it, w, h) }
                if (focusedNow != null && (existingFocus == null || focusedNow != existingFocus)) {
                    break
                }
                val atPoint = findEditableAtPoint(pollRoot, px, py, w, h)
                if (atPoint != null && (atPoint.isFocused || waitedMs >= 160)) {
                    break
                }
            }
        }

        val freshRoot = activeAppRoot() ?: run {
            Log.w(TAG, "typeAtImageCoord($xImg,$yImg): activeAppRoot is null")
            return false
        }
        val target = findEditableAtPoint(freshRoot, px, py, w, h)
            ?: freshRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?.takeIf { isUnoccludedEditable(it, w, h) }
            ?: findUnoccludedEditable(freshRoot, w, h)
            ?: run {
                Log.w(TAG, "typeAtImageCoord($xImg,$yImg): no unoccluded editable target found")
                return false
            }

        return injectTextAndMaybeSubmit(
            target = target,
            text = text,
            submit = submit,
            logTag = "typeAtImageCoord($xImg,$yImg)",
        )
    }

    /**
     * Injects [text] into the currently focused (or newly opened foreground unoccluded) editable
     * field without tapping coordinates — used for batched `tap(search) -> type(...)` flows.
     * Never falls back to occluded background-fragment EditTexts.
     */
    fun typeIntoFocusedInput(
        text: String,
        submit: Boolean = false,
        waitForFocusMs: Long = 520L,
    ): Boolean {
        val (w, h) = fullScreenSize()
        var target: AccessibilityNodeInfo? = null
        var waitedMs = 0L
        while (waitedMs <= waitForFocusMs) {
            val root = activeAppRoot()
            if (root != null) {
                val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
                    .getOrNull()
                    ?.takeIf { isUnoccludedEditable(it, w, h) }
                if (focused != null) {
                    target = focused
                    break
                }
                if (waitedMs >= 160L) {
                    val unoccluded = findUnoccludedEditable(root, w, h)
                    if (unoccluded != null) {
                        target = unoccluded
                        break
                    }
                }
            }
            if (waitedMs >= waitForFocusMs) break
            val stepMs = if (waitedMs == 0L) 60L else 40L
            runCatching { Thread.sleep(stepMs) }
            waitedMs += stepMs
        }
        val resolved = target ?: run {
            Log.w(TAG, "typeIntoFocusedInput: no focused/unoccluded editable target found")
            return false
        }
        return injectTextAndMaybeSubmit(
            target = resolved,
            text = text,
            submit = submit,
            logTag = "typeIntoFocusedInput",
        )
    }

    private fun findUnoccludedEditable(
        root: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
    ): AccessibilityNodeInfo? {
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        fun dfs(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            if (isEditable(node)) {
                candidates.add(node)
                return
            }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                dfs(c)
            }
        }
        runCatching { dfs(root) }
        if (candidates.isEmpty()) return null
        if (screenW <= 0 || screenH <= 0) return candidates.last()
        // Prefer the last (front-most) unoccluded editable node in draw order.
        return candidates.asReversed().firstOrNull { !isOccludedByLaterForegroundLayer(it, screenW, screenH) }
    }

    private fun injectTextAndMaybeSubmit(
        target: AccessibilityNodeInfo,
        text: String,
        submit: Boolean,
        logTag: String,
    ): Boolean {
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var setOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk) {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            runCatching { Thread.sleep(220) }
            val (w, h) = fullScreenSize()
            val retryRoot = activeAppRoot()
            val retryTarget = retryRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?.takeIf { isUnoccludedEditable(it, w, h) }
                ?: retryRoot?.let { findUnoccludedEditable(it, w, h) }
            if (retryTarget != null) {
                retryTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                setOk = retryTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
        }
        if (!setOk) {
            Log.w(TAG, "$logTag: ACTION_SET_TEXT failed")
            return false
        }

        runCatching { target.refresh() }
        val isComposer = isStructuralMessageComposer(target)
        val shouldSubmit = !isComposer && (submit || isStructuralUriInput(target))
        if (!shouldSubmit) {
            Log.i(TAG, "$logTag: setText=ok submit=false composer=$isComposer")
            return true
        }

        runCatching { Thread.sleep(120) }
        val freshTarget = activeAppRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: target.also { runCatching { it.refresh() } }
        var imeEnterOk = false
        // NEVER press IME Enter on structural multiline/message composers; submit only when requested or URI input.
        lastSubmitElapsedMs = SystemClock.elapsedRealtime()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            imeEnterOk = freshTarget.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        var imeStillOpen = false
        var waitedIme = 0
        while (waitedIme < 240) {
            runCatching { Thread.sleep(60) }
            waitedIme += 60
            imeStillOpen = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            if (imeEnterOk && !imeStillOpen) break
        }
        if (!imeEnterOk || imeStillOpen) {
            lastSubmitElapsedMs = SystemClock.elapsedRealtime()
            val tappedIme = submitViaImeWindow(allowCornerFallback = true)
            Log.i(TAG, "$logTag: imeEnter=$imeEnterOk imeStillOpen=$imeStillOpen tappedIme=$tappedIme")
        } else {
            Log.i(TAG, "$logTag: imeEnter=$imeEnterOk imeStillOpen=false submit=true")
        }
        return true
    }

    private fun findEditableAtPoint(
        node: AccessibilityNodeInfo,
        px: Int,
        py: Int,
        screenW: Int,
        screenH: Int,
    ): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val r = Rect()
        node.getBoundsInScreen(r)
        if (!r.contains(px, py)) return null
        val childCount = node.childCount
        if (childCount > 0) {
            val orderedChildren = ArrayList<Pair<Int, AccessibilityNodeInfo>>(childCount)
            for (i in 0 until childCount) {
                val c = node.getChild(i) ?: continue
                orderedChildren.add(i to c)
            }
            orderedChildren.sortWith(
                compareByDescending<Pair<Int, AccessibilityNodeInfo>> { it.second.drawingOrder }
                    .thenByDescending { it.first },
            )
            for ((_, c) in orderedChildren) {
                val found = findEditableAtPoint(c, px, py, screenW, screenH)
                if (found != null) return found
            }
        }
        return if (isUnoccludedEditable(node, screenW, screenH)) node else null
    }

    private fun findNearestEditable(
        root: AccessibilityNodeInfo,
        px: Int,
        py: Int,
        screenW: Int,
        screenH: Int,
        maxDistancePx: Float,
        excludeMessageComposers: Boolean,
    ): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestDistSq = maxDistancePx * maxDistancePx
        fun dfs(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            if (isUnoccludedEditable(node, screenW, screenH) &&
                (!excludeMessageComposers || !isStructuralMessageComposer(node))
            ) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() >= 20 && r.height() >= 20) {
                    val dx = when {
                        px < r.left -> (r.left - px).toFloat()
                        px > r.right -> (px - r.right).toFloat()
                        else -> 0f
                    }
                    val dy = when {
                        py < r.top -> (r.top - py).toFloat()
                        py > r.bottom -> (py - r.bottom).toFloat()
                        else -> 0f
                    }
                    val distSq = dx * dx + dy * dy
                    if (distSq <= bestDistSq) {
                        bestDistSq = distSq
                        best = node
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                dfs(c)
            }
        }
        dfs(root)
        return best
    }

    private fun submitViaImeWindow(allowCornerFallback: Boolean): Boolean {
        val imeWin = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            ?: return false
        val imeRect = Rect()
        imeWin.getBoundsInScreen(imeRect)
        if (imeRect.width() <= 0 || imeRect.height() <= 0) return false

        val imeRoot = imeWin.root
        if (imeRoot != null) {
            val actionKey = findBottomRightImeActionKey(imeRoot, imeRect)
            if (actionKey != null) {
                if (actionKey.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                val r = Rect()
                actionKey.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    return dispatchTap(r.exactCenterX(), r.exactCenterY())
                }
            }
        }
        if (allowCornerFallback) {
            // Standard bottom-right IME action key (Search / Go / Done) on Android keyboards
            val x = imeRect.right - imeRect.width() * 0.085f
            val y = imeRect.bottom - imeRect.height() * 0.135f
            return dispatchTap(x, y)
        }
        return false
    }

    /**
     * Language-agnostic structural lookup for the bottom-right IME action key (Search/Go/Done/Enter)
     * based on window geometry and clickability, without matching localized key labels.
     */
    private fun findBottomRightImeActionKey(
        root: AccessibilityNodeInfo,
        imeRect: Rect,
    ): AccessibilityNodeInfo? {
        val anchorX = imeRect.right - imeRect.width() * 0.085f
        val anchorY = imeRect.bottom - imeRect.height() * 0.135f
        val minCx = imeRect.right - imeRect.width() * 0.24f
        val minCy = imeRect.bottom - imeRect.height() * 0.30f
        val maxNodeW = imeRect.width() * 0.35f
        val maxNodeH = imeRect.height() * 0.40f

        var best: AccessibilityNodeInfo? = null
        var bestDistSq = Float.MAX_VALUE
        fun dfs(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            val r = Rect()
            node.getBoundsInScreen(r)
            if (node.isClickable && r.width() > 0 && r.height() > 0 &&
                r.width() <= maxNodeW && r.height() <= maxNodeH
            ) {
                val cx = r.exactCenterX()
                val cy = r.exactCenterY()
                if (cx >= minCx && cy >= minCy) {
                    val dx = cx - anchorX
                    val dy = cy - anchorY
                    val distSq = dx * dx + dy * dy
                    if (distSq < bestDistSq) {
                        bestDistSq = distSq
                        best = node
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                dfs(c)
            }
        }
        dfs(root)
        return best
    }

    /**
     * Scrolls in the content-reveal direction using a controlled zero-fling drag
     * (smooth drag followed by a short stationary hold before finger-up so Android's
     * VelocityTracker drops to ~0 and inertial flinging never skips unseen items):
     * - "down": reveal content below (drag upward)
     * - "up": reveal content above (drag downward)
     * - "right": reveal content to the right (drag leftward)
     * - "left": reveal content to the left (drag rightward)
     *
     * Optional [anchorX]/[anchorY] (in screenshot pixels) targets a specific pane, tab bar, or carousel.
     * Optional [amount] controls drag span: "small", "medium" (default, ~half viewport with overlap), or "large".
     */
    fun scrollDirection(
        dir: String,
        anchorX: Int? = null,
        anchorY: Int? = null,
        imgW: Int = 0,
        imgH: Int = 0,
        amount: String = "medium",
    ): Boolean {
        val (w, h) = fullScreenSize()
        // Never start/end a scroll swipe on top of an open soft keyboard (IME),
        // which would otherwise accidentally flick-type random characters into search fields.
        val imeTop = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.let { win ->
            val r = Rect()
            win.getBoundsInScreen(r)
            r.top.takeIf { it in 200 until h }
        }
        val safeMinY = h * 0.14f
        val safeMaxY = if (imeTop != null) (imeTop - 60f).coerceAtLeast(h * 0.34f) else h * 0.84f
        val availH = (safeMaxY - safeMinY).coerceAtLeast(h * 0.16f)

        val normDir = dir.trim().lowercase(Locale.ROOT)
        val normAmount = amount.trim().lowercase(Locale.ROOT)
        val vertFrac = when (normAmount) {
            "small" -> 0.22f
            "large" -> 0.58f
            else -> 0.40f
        }
        val horizFrac = when (normAmount) {
            "small" -> 0.28f
            "large" -> 0.62f
            else -> 0.52f
        }
        val dragDurationMs = when (normAmount) {
            "small" -> 220L
            "large" -> 380L
            else -> 300L
        }

        val anchorPx = if (anchorX != null && anchorY != null && imgW > 0 && imgH > 0) {
            imageCoordToScreenPx(anchorX, anchorY, imgW, imgH)
        } else {
            null
        }
        val scrollX = (anchorPx?.first ?: (w * 0.5f)).coerceIn(w * 0.14f, w * 0.86f)
        val vertSpan = (h * vertFrac).coerceAtMost(availH * 0.88f)
        val midY = (safeMinY + safeMaxY) * 0.5f

        val safeMinX = w * 0.18f
        val safeMaxX = w * 0.82f
        val horizSpan = (w * horizFrac).coerceAtMost(safeMaxX - safeMinX)
        val xLeft = (w * 0.5f - horizSpan * 0.5f).coerceAtLeast(safeMinX)
        val xRight = (w * 0.5f + horizSpan * 0.5f).coerceAtMost(safeMaxX)
        val maxHorizY = if (imeTop != null) (imeTop - 40f).coerceAtLeast(h * 0.15f) else h * 0.90f
        val scrollY = (anchorPx?.second ?: midY).coerceIn(h * 0.08f, maxHorizY)

        val (xStart, yStart, xEnd, yEnd) = when (normDir) {
            "up" -> {
                if (anchorPx != null) {
                    val ay = anchorPx.second.coerceIn(safeMinY, safeMaxY)
                    val startY = (ay - vertSpan * 0.25f)
                        .coerceIn(safeMinY, (safeMaxY - minOf(vertSpan * 0.45f, h * 0.16f)).coerceAtLeast(safeMinY))
                    val endY = (startY + vertSpan).coerceAtMost(safeMaxY)
                    listOf(scrollX, startY, scrollX, endY)
                } else {
                    val startY = (midY - vertSpan * 0.5f).coerceAtLeast(safeMinY)
                    val endY = (startY + vertSpan).coerceAtMost(safeMaxY)
                    listOf(scrollX, startY, scrollX, endY)
                }
            }
            "right" -> listOf(xRight, scrollY, xLeft, scrollY)
            "left" -> listOf(xLeft, scrollY, xRight, scrollY)
            else -> {
                if (anchorPx != null) {
                    val ay = anchorPx.second.coerceIn(safeMinY, safeMaxY)
                    val startY = (ay + vertSpan * 0.25f)
                        .coerceIn((safeMinY + minOf(vertSpan * 0.45f, h * 0.16f)).coerceAtMost(safeMaxY), safeMaxY)
                    val endY = (startY - vertSpan).coerceAtLeast(safeMinY)
                    listOf(scrollX, startY, scrollX, endY)
                } else {
                    val startY = (midY + vertSpan * 0.5f).coerceAtMost(safeMaxY)
                    val endY = (startY - vertSpan).coerceAtLeast(safeMinY)
                    listOf(scrollX, startY, scrollX, endY)
                }
            }
        }
        Log.i(
            TAG,
            "scrollDirection($normDir, amount=$normAmount, anchor=${anchorX ?: "-"},${anchorY ?: "-"}) -> (${xStart.toInt()},${yStart.toInt()})->(${xEnd.toInt()},${yEnd.toInt()}) dur=${dragDurationMs}ms+${SCROLL_HOLD_MS}ms screen=${w}x$h",
        )
        return dispatchControlledDragHidingOverlay(
            xStart = xStart,
            yStart = yStart,
            xEnd = xEnd,
            yEnd = yEnd,
            dragDurationMs = dragDurationMs,
            holdDurationMs = SCROLL_HOLD_MS,
            maxW = w.toFloat(),
            maxH = h.toFloat(),
        )
    }

    /**
     * Dispatches a two-phase continued stroke (drag with willContinue=true, then a short
     * near-stationary hold stroke with willContinue=false) while keeping the overlay detached.
     * Holding the pointer for >100ms before ACTION_UP zeroes out VelocityTracker so lists
     * stop cleanly at the exact dragged distance instead of flinging past unseen items.
     */
    private fun dispatchControlledDragHidingOverlay(
        xStart: Float,
        yStart: Float,
        xEnd: Float,
        yEnd: Float,
        dragDurationMs: Long,
        holdDurationMs: Long,
        maxW: Float,
        maxH: Float,
    ): Boolean {
        val dragPath = Path().apply {
            moveTo(xStart, yStart)
            lineTo(xEnd, yEnd)
        }
        val dx = xEnd - xStart
        val dy = yEnd - yStart
        val epsX = when {
            dx > 1f -> 1f
            dx < -1f -> -1f
            else -> 0f
        }
        val epsY = when {
            dy > 1f -> 1f
            dy < -1f -> -1f
            else -> 0f
        }
        val holdEndX = (xEnd + epsX).coerceIn(0f, (maxW - 1f).coerceAtLeast(0f))
        val holdEndY = (yEnd + epsY).coerceIn(0f, (maxH - 1f).coerceAtLeast(0f))
        val holdPath = Path().apply {
            moveTo(xEnd, yEnd)
            lineTo(holdEndX, holdEndY)
        }

        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        var detached: DetachedFloatingOverlays? = null
        if (wm != null) {
            val hideLatch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                detached = detachFloatingOverlaysOnMain(wm)
                hideLatch.countDown()
            }
            hideLatch.await(150, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (detached?.anyDetached == true) {
                runCatching { Thread.sleep(OVERLAY_DETACH_SETTLE_MS) }
            }
        }
        val detachedOverlay = detached?.anyDetached == true

        val doneLatch = java.util.concurrent.CountDownLatch(1)
        var completed = false
        var dispatched = false
        try {
            val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, dragDurationMs, true)
            val dragGesture = GestureDescription.Builder().addStroke(dragStroke).build()
            dispatched = dispatchGesture(
                dragGesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        val holdDispatched = runCatching {
                            val holdStroke = dragStroke.continueStroke(holdPath, 0L, holdDurationMs, false)
                            val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
                            dispatchGesture(
                                holdGesture,
                                object : GestureResultCallback() {
                                    override fun onCompleted(gestureDescription: GestureDescription?) {
                                        completed = true
                                        doneLatch.countDown()
                                    }

                                    override fun onCancelled(gestureDescription: GestureDescription?) {
                                        Log.w(TAG, "scroll hold stroke cancelled")
                                        doneLatch.countDown()
                                    }
                                },
                                mainHandler,
                            )
                        }.getOrDefault(false)
                        if (!holdDispatched) {
                            Log.w(TAG, "scroll hold stroke failed to dispatch")
                            doneLatch.countDown()
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        Log.w(TAG, "scroll drag stroke cancelled")
                        doneLatch.countDown()
                    }
                },
                mainHandler,
            )
            if (dispatched) {
                doneLatch.await(dragDurationMs + holdDurationMs + 500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            Log.i(TAG, "dispatchControlledDrag dispatched=$dispatched completed=$completed detachedOverlay=$detachedOverlay")
        } finally {
            val toRestore = detached
            if (toRestore?.anyDetached == true && wm != null) {
                mainHandler.post {
                    restoreFloatingOverlaysOnMain(wm, toRestore)
                }
            }
        }
        return dispatched && completed
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    private fun dispatchTap(x: Float, y: Float): Boolean {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGestureHidingOverlay(gesture, waitMs = 300L)
    }

    /**
     * Fully detaches floating overlays from WindowManager during synthetic gestures so Android's
     * InputDispatcher does not mark touches with FLAG_WINDOW_IS_PARTIALLY_OBSCURED on
     * security-hardened apps (e.g. GitHub, banking apps, permission dialogs).
     */
    private fun dispatchGestureHidingOverlay(gesture: GestureDescription, waitMs: Long): Boolean {
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        var detached: DetachedFloatingOverlays? = null
        if (wm != null) {
            val hideLatch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                detached = detachFloatingOverlaysOnMain(wm)
                hideLatch.countDown()
            }
            hideLatch.await(150, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (detached?.anyDetached == true) {
                runCatching { Thread.sleep(OVERLAY_DETACH_SETTLE_MS) }
            }
        }
        val detachedOverlay = detached?.anyDetached == true
        val doneLatch = java.util.concurrent.CountDownLatch(1)
        var completed = false
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed = true
                    doneLatch.countDown()
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.w(TAG, "dispatchGesture cancelled")
                    doneLatch.countDown()
                }
            },
            null,
        )
        if (dispatched) {
            doneLatch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        Log.i(TAG, "dispatchGesture dispatched=$dispatched completed=$completed detachedOverlay=$detachedOverlay")
        val toRestore = detached
        if (toRestore?.anyDetached == true && wm != null) {
            mainHandler.post {
                restoreFloatingOverlaysOnMain(wm, toRestore)
            }
        }
        return dispatched && completed
    }

    private fun isEditable(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) return true
        val c = node.className?.toString() ?: return false
        return c.contains("EditText", ignoreCase = true) ||
            c.contains("AutoCompleteTextView", ignoreCase = true)
    }

    companion object {
        private const val TAG = "ScreenAgentA11y"
        private const val DIFF_GRID_W = 32
        private const val DIFF_GRID_H = 64
        private const val MOTION_CHANNEL_THRESHOLD = 16
        private const val MOTION_CHANGED_FRAC_THRESHOLD = 0.025f
        private const val MOTION_PROBE_INTERVAL_MS = 300L
        private const val MOTION_MAX_WAIT_MS = 2200L
        private const val SCREENSHOT_JPEG_QUALITY = 85
        private const val OVERLAY_DETACH_SETTLE_MS = 35L
        private const val SCROLL_HOLD_MS = 120L
        private val OVERLAY_BG = Color.BLACK

        @Volatile
        var instance: ScreenAgentAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}
