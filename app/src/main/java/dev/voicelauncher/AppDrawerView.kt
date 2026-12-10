package dev.voicelauncher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class AppDrawerView(
    context: Context,
    private val scope: CoroutineScope,
    private val isPinned: (String) -> Boolean,
    private val onAppSelected: (LaunchableApp) -> Unit,
    private val onAppLongPressed: (LaunchableApp, Float, Float) -> Unit,
    private val onDismiss: () -> Unit,
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val pm = context.packageManager
    private val iconCache = ConcurrentHashMap<String, Drawable>()
    private val listView: ListView
    private val adapter = AppListAdapter()
    private var items: List<LaunchableApp> = emptyList()

    private var pullDownStartX = 0f
    private var pullDownStartY = 0f
    private var lastTouchRawX = 0f
    private var lastTouchRawY = 0f
    private var trackingPullDown = false
    private var _isOpen = false

    val isOpen: Boolean
        get() = _isOpen

    init {
        setBackgroundColor(Color.BLACK)
        visibility = GONE
        isClickable = true
        isFocusable = true

        listView = ListView(context).apply {
            divider = null
            dividerHeight = 0
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            isHapticFeedbackEnabled = false
            setPadding(0, (56 * density).toInt(), 0, (48 * density).toInt())
            adapter = this@AppDrawerView.adapter
            setOnItemClickListener { _, _, position, _ ->
                items.getOrNull(position)?.let { app ->
                    onAppSelected(app)
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val app = items.getOrNull(position) ?: return@setOnItemLongClickListener false
                onAppLongPressed(app, lastTouchRawX, lastTouchRawY)
                true
            }
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
                    lastTouchRawX = event.rawX
                    lastTouchRawY = event.rawY
                }
                handlePullDownToClose(v as ListView, event)
                false
            }
        }

        addView(
            listView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
    }

    private fun handlePullDownToClose(lv: ListView, event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullDownStartX = event.rawX
                pullDownStartY = event.rawY
                trackingPullDown = !lv.canScrollVertically(-1)
            }
            MotionEvent.ACTION_MOVE -> {
                if (trackingPullDown && lv.canScrollVertically(-1)) {
                    trackingPullDown = false
                }
            }
            MotionEvent.ACTION_UP -> {
                if (trackingPullDown && !lv.canScrollVertically(-1)) {
                    val dy = event.rawY - pullDownStartY
                    val dx = abs(event.rawX - pullDownStartX)
                    if (dy > 72f * density && dy > dx * 1.4f) {
                        onDismiss()
                    }
                }
                trackingPullDown = false
            }
            MotionEvent.ACTION_CANCEL -> {
                trackingPullDown = false
            }
        }
    }

    fun setApps(apps: List<LaunchableApp>) {
        val collator = Collator.getInstance()
        items = apps.sortedWith { a, b -> collator.compare(a.label, b.label) }
        adapter.notifyDataSetChanged()
    }

    fun refreshPins() {
        adapter.notifyDataSetChanged()
    }

    fun getCachedIcon(pkg: String): Drawable? = iconCache[pkg]

    fun open() {
        if (_isOpen) return
        _isOpen = true
        listView.setSelection(0)
        animate().cancel()
        val startOffset = (height.takeIf { it > 0 }?.toFloat() ?: (280f * density)) * 0.25f
        translationY = startOffset
        alpha = 0f
        visibility = VISIBLE
        animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun close(immediate: Boolean = false) {
        if (!_isOpen && visibility != VISIBLE) return
        _isOpen = false
        animate().cancel()
        if (immediate) {
            visibility = GONE
            translationY = 0f
            alpha = 1f
            return
        }
        val endOffset = (height.takeIf { it > 0 }?.toFloat() ?: (280f * density)) * 0.22f
        animate()
            .translationY(endOffset)
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                visibility = GONE
                translationY = 0f
                alpha = 1f
            }
            .start()
    }

    private class RowHolder(
        val iconView: ImageView,
        val labelView: TextView,
        val pinBadgeView: TextView,
        var boundPkg: String = "",
    )

    private inner class AppListAdapter : BaseAdapter() {
        private val selectableBgResId: Int = TypedValue().also { tv ->
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        }.resourceId

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): LaunchableApp = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row: LinearLayout
            val holder: RowHolder
            if (convertView == null) {
                val iconSize = (40 * density).toInt()
                val iconView = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val labelView = TextView(context).apply {
                    setTextColor(Color.argb(238, 255, 255, 255))
                    textSize = 17f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val pinBadgeView = TextView(context).apply {
                    setTextColor(Color.argb(140, 255, 255, 255))
                    textSize = 14f
                    text = "★"
                    visibility = View.GONE
                }
                row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        (24 * density).toInt(),
                        (11 * density).toInt(),
                        (24 * density).toInt(),
                        (11 * density).toInt(),
                    )
                    if (selectableBgResId != 0) {
                        setBackgroundResource(selectableBgResId)
                    }
                    addView(
                        iconView,
                        LinearLayout.LayoutParams(iconSize, iconSize).apply {
                            rightMargin = (18 * density).toInt()
                        },
                    )
                    addView(
                        labelView,
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    addView(
                        pinBadgeView,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { leftMargin = (12 * density).toInt() },
                    )
                }
                holder = RowHolder(iconView, labelView, pinBadgeView)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as RowHolder
            }

            val app = items[position]
            holder.boundPkg = app.packageName
            holder.labelView.text = app.label
            holder.pinBadgeView.visibility = if (isPinned(app.packageName)) View.VISIBLE else View.GONE

            val cached = iconCache[app.packageName]
            if (cached != null) {
                holder.iconView.setImageDrawable(cached)
            } else {
                holder.iconView.setImageDrawable(null)
                val pkg = app.packageName
                scope.launch(Dispatchers.IO) {
                    val icon = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
                    if (icon != null) {
                        iconCache[pkg] = icon
                        withContext(Dispatchers.Main) {
                            if (holder.boundPkg == pkg) {
                                holder.iconView.setImageDrawable(icon)
                            }
                        }
                    }
                }
            }
            return row
        }
    }
}
