package dev.voicelauncher.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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
) {
    fun toCompactPrompt(): String {
        val sb = StringBuilder()
        sb.append("app=").append(packageName)
            .append(" scrollable=").append(scrollable).append('\n')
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
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun captureSnapshot(maxElements: Int = 55): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString() ?: "unknown"
        val elements = mutableListOf<ScreenElement>()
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

        fun walk(node: AccessibilityNodeInfo) {
            if (elements.size >= maxElements) return
            if (!node.isVisibleToUser) return
            if (node.isScrollable) scrollable = true

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) return

            val cls = node.className?.toString()?.substringAfterLast('.') ?: ""
            val isEdit = node.isEditable || cls.contains("EditText", ignoreCase = true)
            val isClick = node.isClickable
            val isCheck = node.isCheckable

            // Merge clickable row containers (like Settings list items with title + Switch)
            // into a single clean element so small LLMs see the label and ON/OFF state together.
            if (isClick || isEdit || isCheck) {
                val texts = mutableListOf<String>()
                collectText(node, texts)
                val checkNode = if (isCheck) node else findCheckableChild(node)
                val label = texts.joinToString(" / ").take(80).trim()
                if (label.isNotEmpty() || isEdit) {
                    val key = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                    if (seenBounds.add(key)) {
                        val role = when {
                            isEdit -> "edit"
                            checkNode != null -> "switch"
                            cls.contains("Button", ignoreCase = true) -> "btn"
                            else -> "item"
                        }
                        elements.add(
                            ScreenElement(
                                id = elements.size + 1,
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
                    // Don't recurse into already-merged leaf row containers unless it has multiple clickable children
                    var clickableChildren = 0
                    for (i in 0 until node.childCount) {
                        val c = node.getChild(i) ?: continue
                        if (c.isClickable && !c.isCheckable) clickableChildren++
                    }
                    if (clickableChildren <= 1) return
                }
            } else {
                // Non-clickable visible text (headings, dialog messages)
                val ownText = node.text?.toString()?.trim()
                    ?: node.contentDescription?.toString()?.trim()
                if (!ownText.isNullOrEmpty() && node.childCount == 0) {
                    val key = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                    if (seenBounds.add(key)) {
                        elements.add(
                            ScreenElement(
                                id = elements.size + 1,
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
        return ScreenSnapshot(
            packageName = pkg,
            scrollable = scrollable,
            elements = elements,
        )
    }

    fun tapElement(el: ScreenElement): Boolean {
        val cx = el.bounds.exactCenterX()
        val cy = el.bounds.exactCenterY()
        return dispatchTap(cx, cy)
    }

    fun typeIntoElement(el: ScreenElement, text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = findNodeAtBounds(root, el.bounds)
        if (target != null) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true
            }
        }
        return dispatchTap(el.bounds.exactCenterX(), el.bounds.exactCenterY())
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
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun findNodeAtBounds(node: AccessibilityNodeInfo, target: Rect): AccessibilityNodeInfo? {
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r == target && (node.isEditable || node.isClickable)) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val found = findNodeAtBounds(c, target)
            if (found != null) return found
        }
        return null
    }

    companion object {
        private const val TAG = "ScreenAgentA11y"

        @Volatile
        var instance: ScreenAgentAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}
