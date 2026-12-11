package dev.voicelauncher.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayOutputStream

data class ScreenElement(
    val id: Int,
    val role: String,
    val label: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
)

data class ScreenSnapshot(
    val packageName: String,
    val scrollable: Boolean,
    val elements: List<ScreenElement>,
    val pageTexts: List<String> = emptyList(),
) {
    fun toCompactPrompt(): String {
        val sb = StringBuilder()
        sb.append("app=").append(packageName)
            .append(" scrollable=").append(scrollable).append('\n')
        if (pageTexts.isNotEmpty()) {
            sb.append("texts: ")
                .append(pageTexts.joinToString(" | ") { it.replace('\n', ' ') })
                .append('\n')
        }
        for (el in elements) {
            sb.append('[').append(el.id).append("] ")
                .append(el.role).append(" \"")
                .append(el.label.replace("\"", "'").replace('\n', ' '))
                .append('"')
            if (el.checkable) {
                sb.append(if (el.checked) " [ON]" else " [OFF]")
            }
            sb.append('\n')
        }
        return sb.toString()
    }
}

class ScreenAgentAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var overlayView: View? = null
    private var overlayStatusText: TextView? = null
    private var onStopCallback: (() -> Unit)? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "ScreenAgentAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Pulled on demand during agent loop.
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
        mainHandler.post {
            val existing = overlayStatusText
            if (overlayView != null && existing != null) {
                existing.text = status
                return@post
            }
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@post
            val density = resources.displayMetrics.density

            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#00E5FF"))
                }
            }
            val textView = TextView(this).apply {
                text = status
                textSize = 13f
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val stopBtn = TextView(this).apply {
                text = "停止"
                textSize = 12f
                setTextColor(Color.parseColor("#FF8A80"))
                setPadding(
                    (10 * density).toInt(),
                    (4 * density).toInt(),
                    (10 * density).toInt(),
                    (4 * density).toInt(),
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12 * density
                    setColor(Color.argb(55, 255, 82, 82))
                }
                setOnClickListener {
                    onStopCallback?.invoke()
                }
            }

            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (14 * density).toInt(),
                    (8 * density).toInt(),
                    (10 * density).toInt(),
                    (8 * density).toInt(),
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 24 * density
                    setColor(Color.argb(225, 18, 22, 28))
                    setStroke((1.5f * density).toInt(), Color.argb(180, 0, 229, 255))
                }
                elevation = 8 * density
                addView(
                    dot,
                    LinearLayout.LayoutParams((8 * density).toInt(), (8 * density).toInt()).apply {
                        marginEnd = (8 * density).toInt()
                    },
                )
                addView(
                    textView,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (10 * density).toInt()
                    },
                )
                addView(stopBtn)
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (44 * density).toInt()
                width = (resources.displayMetrics.widthPixels * 0.88f).toInt()
            }

            runCatching {
                wm.addView(pill, lp)
                overlayView = pill
                overlayStatusText = textView
            }.onFailure {
                Log.e(TAG, "Failed to attach agent overlay", it)
            }
        }
    }

    fun updateAgentOverlay(status: String) {
        mainHandler.post {
            overlayStatusText?.text = status
        }
    }

    fun hideAgentOverlay() {
        onStopCallback = null
        mainHandler.post {
            val view = overlayView ?: return@post
            overlayView = null
            overlayStatusText = null
            val wm = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return@post
            runCatching { wm.removeView(view) }
        }
    }

    fun captureSnapshot(maxElements: Int = 40): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString() ?: "unknown"
        val dm = resources.displayMetrics
        val topBarY = (dm.heightPixels * 0.14f).toInt()
        val bottomBarY = (dm.heightPixels * 0.86f).toInt()

        data class RawElement(
            val priority: Int,
            val role: String,
            val label: String,
            val bounds: Rect,
            val clickable: Boolean,
            val editable: Boolean,
            val checkable: Boolean,
            val checked: Boolean,
        )

        val raw = mutableListOf<RawElement>()
        var scrollable = false
        val seenBounds = HashSet<String>()

        fun collectText(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int = 0) {
            if (depth > 4) return
            val t = node.text?.toString()?.trim()
            val d = node.contentDescription?.toString()?.trim()
            if (!t.isNullOrEmpty() && t !in out) out.add(t)
            else if (!d.isNullOrEmpty() && d !in out) out.add(d)
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                collectText(c, out, depth + 1)
            }
        }

        fun findCheckableChild(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
            if (depth > 3) return null
            if (node.isCheckable) return node
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                val found = findCheckableChild(c, depth + 1)
                if (found != null) return found
            }
            return null
        }

        fun isEditableNode(node: AccessibilityNodeInfo): Boolean {
            if (node.isEditable) return true
            val c = node.className?.toString() ?: ""
            if (c.contains("EditText", ignoreCase = true) ||
                c.contains("AutoCompleteTextView", ignoreCase = true)
            ) {
                return true
            }
            val desc = node.contentDescription?.toString() ?: ""
            return desc.contains("edit field", ignoreCase = true)
        }

        fun hasEditableChild(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
            if (depth > 3) return false
            if (isEditableNode(node)) return true
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                if (hasEditableChild(c, depth + 1)) return true
            }
            return false
        }

        fun hasInteractiveDescendant(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
            if (depth > 5) return false
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                if (!c.isVisibleToUser) continue
                if ((c.isClickable && !c.isCheckable) || isEditableNode(c)) return true
                if (hasInteractiveDescendant(c, depth + 1)) return true
            }
            return false
        }

        fun walk(node: AccessibilityNodeInfo) {
            if (raw.size >= 220) return
            if (!node.isVisibleToUser) return
            if (node.isScrollable) scrollable = true

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) return

            val cls = node.className?.toString()?.substringAfterLast('.') ?: ""
            val isEdit = isEditableNode(node) || (node.isClickable && hasEditableChild(node))
            val isClick = node.isClickable
            val isCheck = node.isCheckable
            val inNavBar = rect.bottom >= bottomBarY || rect.top <= topBarY

            // If this clickable container wraps nested clickable/editable children (e.g. a bottom
            // sheet/nav bar container), skip merging it and recurse so each real button/tab gets
            // its own accurate bounds and ID.
            if (isClick && !isEdit && !isCheck && hasInteractiveDescendant(node)) {
                for (i in 0 until node.childCount) {
                    val c = node.getChild(i) ?: continue
                    walk(c)
                }
                return
            }

            // Merge clickable leaf row containers (like Settings list items with title + Switch)
            // into a single clean element so small LLMs see the label and ON/OFF state together.
            if (isClick || isEdit || isCheck) {
                val texts = mutableListOf<String>()
                collectText(node, texts)
                val checkNode = if (isCheck) node else findCheckableChild(node)
                val label = texts.joinToString(" / ").take(36).trim()
                if (label.isNotEmpty() || isEdit) {
                    val key = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                    if (seenBounds.add(key)) {
                        val role = when {
                            isEdit -> "edit"
                            checkNode != null -> "switch"
                            cls.contains("Button", ignoreCase = true) -> "btn"
                            else -> "item"
                        }
                        val priority = when {
                            isEdit || checkNode != null || role == "btn" || inNavBar -> 0
                            else -> 1
                        }
                        raw.add(
                            RawElement(
                                priority = priority,
                                role = role,
                                label = label.ifEmpty { "(input)" },
                                bounds = rect,
                                clickable = true,
                                editable = isEdit,
                                checkable = checkNode != null,
                                checked = checkNode?.isChecked == true,
                            ),
                        )
                    }
                    return
                }
            } else {
                // Non-clickable visible text (headings, dialog messages)
                val ownText = node.text?.toString()?.trim()
                    ?: node.contentDescription?.toString()?.trim()
                if (!ownText.isNullOrEmpty() && node.childCount == 0) {
                    val key = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                    if (seenBounds.add(key)) {
                        raw.add(
                            RawElement(
                                priority = 2,
                                role = "text",
                                label = ownText.take(80),
                                bounds = rect,
                                clickable = false,
                                editable = false,
                                checkable = false,
                                checked = false,
                            ),
                        )
                    }
                }
            }

            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                walk(c)
            }
        }

        walk(root)

        // Prioritize inputs, switches, buttons, and top/bottom navigation bars so dense feeds
        // never push Search tabs or action buttons out of the snapshot.
        // Non-clickable texts (priority == 2) are placed in pageTexts WITHOUT numeric IDs so
        // small LLMs never mistakenly tap or type into static page titles like "Search".
        val selected = mutableListOf<RawElement>()
        val seenLabels = HashSet<String>()
        val p0 = raw.filter { r ->
            if (r.priority != 0) return@filter false
            if (r.editable) true else seenLabels.add("${r.role}:${r.label}")
        }
        val p1 = raw.filter { r ->
            if (r.priority != 1) return@filter false
            if (r.editable) true else seenLabels.add("${r.role}:${r.label}")
        }
        val pageTexts = raw.filter { it.priority == 2 }
            .map { it.label }
            .distinct()
            .take(6)

        selected.addAll(p0.take(maxElements))
        if (selected.size < maxElements) {
            selected.addAll(p1.take(maxElements - selected.size))
        }

        val ordered = selected.sortedWith(compareBy<RawElement> { it.bounds.top / 48 }.thenBy { it.bounds.left })
        val elements = ordered.mapIndexed { idx, r ->
            ScreenElement(
                id = idx + 1,
                role = r.role,
                label = r.label,
                bounds = r.bounds,
                clickable = r.clickable,
                editable = r.editable,
                checkable = r.checkable,
                checked = r.checked,
            )
        }
        return ScreenSnapshot(
            packageName = pkg,
            scrollable = scrollable,
            elements = elements,
            pageTexts = pageTexts,
        )
    }

    /**
     * Captures a downscaled RGB screenshot (API 30+) and draws Set-of-Mark numbered bounding boxes
     * matching [elements] IDs so multimodal VLMs see both visual layout/icons and exact element IDs.
     */
    fun captureAnnotatedScreenshot(
        elements: List<ScreenElement>,
        maxHeight: Int = 512,
    ): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val t0 = System.currentTimeMillis()
        val ov = overlayView
        var hidOverlay = false
        if (ov != null) {
            val hideLatch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                ov.visibility = View.INVISIBLE
                hideLatch.countDown()
            }
            hideLatch.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            hidOverlay = true
        }

        val latch = java.util.concurrent.CountDownLatch(1)
        var resultBytes: ByteArray? = null
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        if (hidOverlay && ov != null && overlayView === ov) {
                            ov.visibility = View.VISIBLE
                        }
                        val hb = screenshot.hardwareBuffer
                        try {
                            val hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                            if (hwBmp != null) {
                                val srcW = hwBmp.width
                                val srcH = hwBmp.height
                                val scale = (maxHeight.toFloat() / srcH.coerceAtLeast(1)).coerceAtMost(1f)
                                val dstW = (srcW * scale).toInt().coerceAtLeast(1)
                                val dstH = (srcH * scale).toInt().coerceAtLeast(1)
                                val soft = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                hwBmp.recycle()
                                if (soft != null) {
                                    val scaled = Bitmap.createScaledBitmap(soft, dstW, dstH, true)
                                    if (scaled !== soft) soft.recycle()
                                    val annotated = scaled.copy(Bitmap.Config.ARGB_8888, true)
                                    scaled.recycle()
                                    drawSetOfMarks(annotated, elements, scale)
                                    val baos = ByteArrayOutputStream()
                                    annotated.compress(Bitmap.CompressFormat.PNG, 90, baos)
                                    annotated.recycle()
                                    resultBytes = baos.toByteArray()
                                    Log.i(TAG, "Screenshot ${dstW}x${dstH} (${resultBytes!!.size / 1024}KB) in ${System.currentTimeMillis() - t0}ms")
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
                        if (hidOverlay && ov != null && overlayView === ov) {
                            ov.visibility = View.VISIBLE
                        }
                        Log.w(TAG, "takeScreenshot failed: errorCode=$errorCode")
                        latch.countDown()
                    }
                },
            )
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "takeScreenshot exception: ${t.message}")
            if (hidOverlay && ov != null) {
                mainHandler.post { if (overlayView === ov) ov.visibility = View.VISIBLE }
            }
        }
        return resultBytes
    }

    private fun drawSetOfMarks(bitmap: Bitmap, elements: List<ScreenElement>, scale: Float) {
        val canvas = Canvas(bitmap)
        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(215, 16, 18, 24)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        val maxW = bitmap.width.toFloat()
        val maxH = bitmap.height.toFloat()
        val rect = RectF()
        val badge = RectF()

        for (el in elements) {
            val l = (el.bounds.left * scale).coerceIn(0f, maxW - 1f)
            val t = (el.bounds.top * scale).coerceIn(0f, maxH - 1f)
            val r = (el.bounds.right * scale).coerceIn(l + 1f, maxW)
            val b = (el.bounds.bottom * scale).coerceIn(t + 1f, maxH)
            boxPaint.color = when {
                el.editable -> Color.rgb(0, 229, 255)
                el.role == "btn" || el.checkable -> Color.rgb(255, 82, 82)
                else -> Color.rgb(255, 215, 64)
            }
            rect.set(l, t, r, b)
            canvas.drawRect(rect, boxPaint)

            val label = el.id.toString()
            val tw = textPaint.measureText(label)
            val padX = 3f
            val badgeW = tw + padX * 2f
            val badgeH = 14f
            val bx = l.coerceIn(0f, (maxW - badgeW).coerceAtLeast(0f))
            val by = t.coerceIn(0f, (maxH - badgeH).coerceAtLeast(0f))
            badge.set(bx, by, bx + badgeW, by + badgeH)
            canvas.drawRoundRect(badge, 3f, 3f, bgPaint)
            canvas.drawText(label, bx + padX, by + badgeH - 3f, textPaint)
        }
    }

    fun tapElement(el: ScreenElement): Boolean {
        val root = rootInActiveWindow
        if (root != null) {
            val target = findClickableNodeAtBounds(root, el.bounds)
            if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        val cx = el.bounds.exactCenterX()
        val cy = el.bounds.exactCenterY()
        return dispatchTap(cx, cy)
    }

    private fun findClickableNodeAtBounds(node: AccessibilityNodeInfo, target: Rect): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r == target && (node.isClickable || node.isCheckable)) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val found = findClickableNodeAtBounds(c, target)
            if (found != null) return found
        }
        return null
    }

    fun typeIntoElement(el: ScreenElement, text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        var target = findEditableNodeAtBounds(root, el.bounds)
        val exactClickable = findClickableNodeAtBounds(root, el.bounds)
        val isProxyTrigger = exactClickable != null && !isEditable(exactClickable)

        // Many apps (e.g. SearchView / collapsed search bars with a dummyView trigger) do not open
        // their active search screen / IME until the clickable trigger is actually clicked first.
        if (target == null || !target.isFocused || isProxyTrigger) {
            val clicked = exactClickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            if (!clicked) {
                dispatchTap(el.bounds.exactCenterX(), el.bounds.exactCenterY())
            }
            runCatching { Thread.sleep(550) }
            val freshRoot = rootInActiveWindow ?: return false
            target = findFocusedOrFirstEditable(freshRoot)
                ?: findEditableNodeAtBounds(freshRoot, el.bounds)
        }

        if (target != null) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                runCatching { Thread.sleep(260) }
                // Submit search / confirm input via IME Enter action (API 30+) on the fresh focused node
                val freshTarget = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: target.also { runCatching { it.refresh() } }
                var imeEnterOk = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    imeEnterOk = freshTarget.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                val lowHint = (el.label + " " + (freshTarget.hintText ?: "") + " " + (freshTarget.contentDescription ?: ""))
                    .lowercase(java.util.Locale.ROOT)
                val looksLikeSearch = lowHint.contains("search") ||
                    lowHint.contains("検索") ||
                    lowHint.contains("探す") ||
                    lowHint.contains("url") ||
                    lowHint.contains("address") ||
                    lowHint.contains("artists") ||
                    lowHint.contains("songs")
                runCatching { Thread.sleep(300) }
                val imeStillOpen = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                if ((!imeEnterOk || imeStillOpen) && looksLikeSearch) {
                    val tappedIme = submitViaImeWindow(allowCornerFallback = true)
                    Log.i(TAG, "typeIntoElement: imeEnter=$imeEnterOk imeStillOpen=$imeStillOpen tappedIme=$tappedIme")
                } else {
                    Log.i(TAG, "typeIntoElement: imeEnter=$imeEnterOk imeStillOpen=$imeStillOpen search=$looksLikeSearch")
                }
                return true
            }
        }
        return false
    }

    private fun submitViaImeWindow(allowCornerFallback: Boolean): Boolean {
        val imeWin = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            ?: return false
        val imeRoot = imeWin.root
        if (imeRoot != null) {
            val actionKey = findImeSubmitKey(imeRoot)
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
            val r = Rect()
            imeWin.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                // Standard bottom-right IME action key (Search / Go / Done) on Android keyboards
                val x = r.right - r.width() * 0.085f
                val y = r.bottom - r.height() * 0.135f
                return dispatchTap(x, y)
            }
        }
        return false
    }

    private fun findImeSubmitKey(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val label = ((node.contentDescription?.toString() ?: "") + " " + (node.text?.toString() ?: ""))
            .lowercase(java.util.Locale.ROOT)
            .trim()
        if (label.isNotEmpty() && !label.contains("newline") && !label.contains("改行") && !label.contains("voice") && !label.contains("音声")) {
            val isSubmit = label == "search" || label == "go" || label == "enter" || label == "done" ||
                label == "検索" || label == "移動" || label == "実行" || label == "確定" ||
                label.contains("search") || label.contains("検索")
            if (isSubmit && node.isClickable) return node
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val found = findImeSubmitKey(c)
            if (found != null) return found
        }
        return null
    }

    fun scrollScreen(down: Boolean): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val yStart = if (down) dm.heightPixels * 0.76f else dm.heightPixels * 0.28f
        val yEnd = if (down) dm.heightPixels * 0.26f else dm.heightPixels * 0.76f
        val path = Path().apply {
            moveTo(x, yStart)
            lineTo(x, yEnd)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 260))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    private fun dispatchTap(x: Float, y: Float): Boolean {
        val ov = overlayView
        var hidOverlay = false
        if (ov != null) {
            val loc = IntArray(2)
            ov.getLocationOnScreen(loc)
            val pad = 16
            if (x >= loc[0] - pad && x <= loc[0] + ov.width + pad &&
                y >= loc[1] - pad && y <= loc[1] + ov.height + pad
            ) {
                val latch = java.util.concurrent.CountDownLatch(1)
                mainHandler.post {
                    ov.visibility = View.GONE
                    latch.countDown()
                }
                latch.await(150, java.util.concurrent.TimeUnit.MILLISECONDS)
                hidOverlay = true
            }
        }
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        if (hidOverlay && ov != null) {
            mainHandler.postDelayed({
                if (overlayView === ov) ov.visibility = View.VISIBLE
            }, 140)
        }
        return ok
    }

    private fun isEditable(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) return true
        val c = node.className?.toString() ?: return false
        return c.contains("EditText", ignoreCase = true) ||
            c.contains("AutoCompleteTextView", ignoreCase = true)
    }

    private fun findEditableNodeAtBounds(node: AccessibilityNodeInfo, target: Rect): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val r = Rect()
        node.getBoundsInScreen(r)
        if (isEditable(node) && (r == target || target.contains(r.centerX(), r.centerY()))) {
            return node
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val found = findEditableNodeAtBounds(c, target)
            if (found != null) return found
        }
        return null
    }

    private fun findFocusedOrFirstEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && isEditable(focused)) return focused

        fun dfs(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!node.isVisibleToUser) return null
            if (isEditable(node)) return node
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                val found = dfs(c)
                if (found != null) return found
            }
            return null
        }
        return dfs(root)
    }

    companion object {
        private const val TAG = "ScreenAgentA11y"

        @Volatile
        var instance: ScreenAgentAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}
