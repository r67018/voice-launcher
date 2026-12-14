package dev.voicelauncher.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.voicelauncher.AppFontManager
import dev.voicelauncher.AppHaptics
import dev.voicelauncher.R
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class UserChoiceQuestion(
    val question: String,
    val options: List<String>,
)

sealed class UserChoiceResult {
    data class Selected(val label: String) : UserChoiceResult()
    data class SelectedBatch(val answers: List<Pair<String, String>>) : UserChoiceResult()
    data object Cancelled : UserChoiceResult()
    data object TimedOut : UserChoiceResult()
}

/**
 * Floating bottom-anchored selection, result & failure card rendered via TYPE_ACCESSIBILITY_OVERLAY.
 */
class AgentChoiceOverlay(
    private val context: Context,
    private val mainHandler: Handler,
) {
    private val showGeneration = AtomicLong(0L)
    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var pendingCallback: ((UserChoiceResult) -> Unit)? = null
    private var pendingDelivered: AtomicBoolean? = null
    private var pendingTransientRunnable: Runnable? = null

    fun show(
        question: String,
        options: List<String>,
        onResult: (UserChoiceResult) -> Unit,
    ) {
        show(
            questions = listOf(UserChoiceQuestion(question = question, options = options)),
            onStepChanged = null,
            onResult = onResult,
        )
    }

    fun show(
        questions: List<UserChoiceQuestion>,
        onStepChanged: ((stepIndex: Int, current: UserChoiceQuestion) -> Unit)? = null,
        onResult: (UserChoiceResult) -> Unit,
    ) {
        if (questions.isEmpty()) {
            onResult(UserChoiceResult.Cancelled)
            return
        }
        val gen = showGeneration.incrementAndGet()
        mainHandler.post {
            if (showGeneration.get() != gen) {
                onResult(UserChoiceResult.Cancelled)
                return@post
            }
            dismissInternal(notifyCancel = true)

            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm == null) {
                onResult(UserChoiceResult.Cancelled)
                return@post
            }

            val delivered = AtomicBoolean(false)
            pendingCallback = onResult
            pendingDelivered = delivered

            fun deliver(result: UserChoiceResult) {
                if (!delivered.compareAndSet(false, true)) return
                pendingCallback = null
                pendingDelivered = null
                removeAttachedView(wm)
                onResult(result)
            }

            val isMultiStep = questions.size > 1
            var currentIndex = 0
            val selectedAnswers = arrayOfNulls<String>(questions.size)

            val density = context.resources.displayMetrics.density
            val dm = context.resources.displayMetrics
            val cardCornerRadius = 24f * density
            val shadowPadH = (22 * density).toInt()
            val shadowPadTop = (18 * density).toInt()
            val shadowPadBottom = (30 * density).toInt()
            val availableCardW = (dm.widthPixels - shadowPadH * 2).coerceAtLeast((220 * density).toInt())
            val cardWidth = minOf(
                (dm.widthPixels * 0.92f).toInt(),
                (440 * density).toInt(),
                availableCardW,
            )
            val screenHeightPx = resolveScreenHeightPx(wm, dm)
            val bottomBarInsetPx = resolveBottomBarInsetPx(wm, density)
            val bottomClearancePx = (24 * density).toInt()
            val baseBottomY = (bottomBarInsetPx + bottomClearancePx - shadowPadBottom).coerceAtLeast(0)
            val topSafePx = (148 * density).toInt()
            val fixedMaxCardHeightPx = (screenHeightPx * 0.56f).toInt()
                .coerceAtLeast((320 * density).toInt())

            fun computeMaxCardHeight(imeBottomPx: Int): Int {
                val bottomReserved = if (imeBottomPx > 0) {
                    imeBottomPx + shadowPadBottom
                } else {
                    bottomBarInsetPx + bottomClearancePx
                }
                val available = (screenHeightPx - topSafePx - bottomReserved - shadowPadTop)
                    .coerceAtLeast((160 * density).toInt())
                return minOf(available, fixedMaxCardHeightPx)
            }

            val maxScrollRatioPx = computeMaxCardHeight(imeBottomPx = 0)
            val cardPadHPx = (8.5f * density).toInt()
            val innerInsetPx = (11.5f * density).toInt()

            @Suppress("DEPRECATION")
            val softInput = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
            val lp = WindowManager.LayoutParams(
                cardWidth + shadowPadH * 2,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = WindowInsets.Type.ime()
                }
                y = baseBottomY
                softInputMode = softInput
            }

            lateinit var shadowHost: OverlayShadowLayout
            lateinit var card: BoundedCardLayout
            lateinit var handleContainer: FrameLayout
            lateinit var handleBarDrawable: GradientDrawable
            lateinit var stepHeaderRow: LinearLayout
            lateinit var stepCounterView: TextView
            lateinit var backStepBtn: View
            lateinit var summaryView: TextView
            lateinit var questionView: YellowUnderlinedTextView
            lateinit var scrollViewport: FrameLayout
            lateinit var scroll: MaxHeightScrollView
            lateinit var optionsContainer: LinearLayout
            lateinit var customEditText: EditText
            lateinit var sendBtn: TextView
            lateinit var footerRow: LinearLayout

            var collapsed = false
            var wasImeVisible = false
            var lastImeBottomPx = 0
            var pendingShowIme = false
            var layoutUpdateScheduled = false
            var lockedMultiStepHeightPx: Int? = null

            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager

            fun scheduleLayoutUpdate() {
                if (layoutUpdateScheduled) return
                val view = rootView ?: return
                layoutUpdateScheduled = true
                view.post {
                    layoutUpdateScheduled = false
                    if (rootView === view && view.isAttachedToWindow) {
                        runCatching { wm.updateViewLayout(view, lp) }
                    }
                }
            }

            fun setWindowFocusable(focusable: Boolean) {
                val currentFlags = lp.flags
                val nextFlags = if (focusable) {
                    currentFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                } else {
                    currentFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                }
                if (nextFlags != currentFlags) {
                    lp.flags = nextFlags
                    scheduleLayoutUpdate()
                }
            }

            fun updateCardBounds() {
                val useFixedHeight = isMultiStep && !collapsed && lastImeBottomPx == 0 && lockedMultiStepHeightPx != null
                val nextFixed = if (useFixedHeight) lockedMultiStepHeightPx else null
                val nextMaxCard = computeMaxCardHeight(lastImeBottomPx)
                val nextMaxScroll = if (lastImeBottomPx > 0) {
                    minOf(nextMaxCard, (screenHeightPx * 0.24f).toInt())
                } else {
                    nextMaxCard
                }
                var changed = false
                if (card.fixedCardHeightPx != nextFixed) {
                    card.fixedCardHeightPx = nextFixed
                    changed = true
                }
                if (card.maxCardHeightPx != nextMaxCard || card.maxScrollHeightPx != nextMaxScroll) {
                    card.maxCardHeightPx = nextMaxCard
                    card.maxScrollHeightPx = nextMaxScroll
                    changed = true
                }
                val svLp = scrollViewport.layoutParams as? LinearLayout.LayoutParams
                if (svLp != null) {
                    val desiredH = if (useFixedHeight) 0 else LinearLayout.LayoutParams.WRAP_CONTENT
                    val desiredW = if (useFixedHeight) 1f else 0f
                    if (svLp.height != desiredH || svLp.weight != desiredW) {
                        svLp.height = desiredH
                        svLp.weight = desiredW
                        scrollViewport.layoutParams = svLp
                        changed = true
                    }
                }
                if (changed) {
                    card.requestLayout()
                }
            }

            fun showImeForCustomEdit() {
                if (collapsed) return
                customEditText.requestFocus()
                customEditText.setSelection(customEditText.text?.length ?: 0)
                customEditText.post {
                    if (!collapsed && customEditText.isAttachedToWindow) {
                        runCatching { imm?.showSoftInput(customEditText, InputMethodManager.SHOW_IMPLICIT) }
                    }
                }
            }

            fun requestFocusAndShowIme() {
                pendingShowIme = true
                setWindowFocusable(true)
                if (shadowHost.hasWindowFocus()) {
                    pendingShowIme = false
                    showImeForCustomEdit()
                } else {
                    customEditText.requestFocus()
                    customEditText.postDelayed(
                        {
                            if (pendingShowIme && !collapsed && customEditText.isAttachedToWindow) {
                                pendingShowIme = false
                                showImeForCustomEdit()
                            }
                        },
                        160L,
                    )
                }
            }

            fun hideImeAndReleaseFocus() {
                pendingShowIme = false
                if (customEditText.isAttachedToWindow) {
                    runCatching { imm?.hideSoftInputFromWindow(customEditText.windowToken, 0) }
                }
                customEditText.clearFocus()
                setWindowFocusable(false)
            }

            fun animateCardBackToRest() {
                card.animate().cancel()
                card.animate()
                    .translationY(0f)
                    .setDuration(170L)
                    .setInterpolator(DecelerateInterpolator())
                    .setUpdateListener { shadowHost.invalidate() }
                    .withEndAction { shadowHost.invalidate() }
                    .start()
            }

            fun setCollapsed(nextCollapsed: Boolean) {
                if (collapsed == nextCollapsed) {
                    animateCardBackToRest()
                    return
                }
                collapsed = nextCollapsed
                AppHaptics.playHeavyThud(context)
                val qLp = questionView.layoutParams as LinearLayout.LayoutParams
                if (collapsed) {
                    hideImeAndReleaseFocus()
                    stepHeaderRow.visibility = View.GONE
                    questionView.maxLines = 1
                    qLp.bottomMargin = (2 * density).toInt()
                    questionView.layoutParams = qLp
                    card.setPadding(
                        cardPadHPx,
                        (4 * density).toInt(),
                        cardPadHPx,
                        (12 * density).toInt(),
                    )
                    scrollViewport.visibility = View.GONE
                    footerRow.visibility = View.GONE
                    updateCardBounds()
                } else {
                    stepHeaderRow.visibility = if (isMultiStep) View.VISIBLE else View.GONE
                    questionView.maxLines = 3
                    qLp.bottomMargin = (14 * density).toInt()
                    questionView.layoutParams = qLp
                    card.setPadding(
                        cardPadHPx,
                        (4 * density).toInt(),
                        cardPadHPx,
                        (14 * density).toInt(),
                    )
                    scrollViewport.visibility = View.VISIBLE
                    footerRow.visibility = View.VISIBLE
                    updateCardBounds()
                    scrollViewport.alpha = 0f
                    scrollViewport.animate()
                        .alpha(1f)
                        .setDuration(150L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
                animateCardBackToRest()
            }

            val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
            val collapseThresholdPx = 28f * density
            val expandThresholdPx = 24f * density
            val flingVelocityThresholdPx = 420f * density
            val maxDragDownPx = 96f * density
            val maxDragUpPx = 56f * density

            card = object : BoundedCardLayout(
                context = context,
                maxCardHeightPx = computeMaxCardHeight(imeBottomPx = 0),
                maxScrollHeightPx = maxScrollRatioPx,
            ) {
                private var downRawX = 0f
                private var downRawY = 0f
                private var startedInHeaderZone = false
                private var draggingSheet = false
                private var velocityTracker: VelocityTracker? = null

                private fun setHandleHighlighted(active: Boolean) {
                    handleBarDrawable.setColor(
                        if (active) Color.argb(190, 255, 255, 255) else Color.argb(115, 255, 255, 255),
                    )
                }

                private fun recycleTracker() {
                    velocityTracker?.recycle()
                    velocityTracker = null
                }

                override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            card.animate().cancel()
                            downRawX = ev.rawX
                            downRawY = ev.rawY
                            draggingSheet = false
                            val headerBottom = questionView.bottom + (8 * density).toInt()
                            startedInHeaderZone = collapsed || ev.y <= headerBottom
                            recycleTracker()
                            velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                            if (startedInHeaderZone) {
                                setHandleHighlighted(true)
                            }
                            return false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            velocityTracker?.addMovement(ev)
                            val dx = ev.rawX - downRawX
                            val dy = ev.rawY - downRawY
                            val absDx = abs(dx)
                            val absDy = abs(dy)
                            val shouldIntercept = if (startedInHeaderZone) {
                                absDy > touchSlopPx && absDy > absDx * 1.15f
                            } else {
                                !collapsed &&
                                    !scroll.canScrollVertically(-1) &&
                                    dy > touchSlopPx * 1.3f &&
                                    dy > absDx * 1.45f
                            }
                            if (shouldIntercept) {
                                draggingSheet = true
                                setHandleHighlighted(true)
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            setHandleHighlighted(false)
                            recycleTracker()
                        }
                    }
                    return super.onInterceptTouchEvent(ev)
                }

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            return startedInHeaderZone || collapsed
                        }
                        MotionEvent.ACTION_MOVE -> {
                            velocityTracker?.addMovement(event)
                            val dy = event.rawY - downRawY
                            if (!draggingSheet && abs(dy) > touchSlopPx) {
                                draggingSheet = true
                            }
                            if (draggingSheet) {
                                translationY = if (!collapsed) {
                                    if (dy >= 0f) {
                                        (dy * 0.65f).coerceAtMost(maxDragDownPx)
                                    } else {
                                        (dy * 0.18f).coerceAtLeast(-12f * density)
                                    }
                                } else {
                                    if (dy <= 0f) {
                                        (dy * 0.65f).coerceAtLeast(-maxDragUpPx)
                                    } else {
                                        (dy * 0.18f).coerceAtMost(12f * density)
                                    }
                                }
                                shadowHost.invalidate()
                            }
                            return true
                        }
                        MotionEvent.ACTION_UP -> {
                            setHandleHighlighted(false)
                            velocityTracker?.addMovement(event)
                            velocityTracker?.computeCurrentVelocity(1000)
                            val vy = velocityTracker?.yVelocity ?: 0f
                            val dy = event.rawY - downRawY
                            recycleTracker()
                            if (draggingSheet) {
                                draggingSheet = false
                                when {
                                    !collapsed && (dy > collapseThresholdPx || (dy > 12f * density && vy > flingVelocityThresholdPx)) -> {
                                        setCollapsed(true)
                                    }
                                    collapsed && (dy < -expandThresholdPx || (dy < -10f * density && vy < -flingVelocityThresholdPx)) -> {
                                        setCollapsed(false)
                                    }
                                    else -> animateCardBackToRest()
                                }
                            } else if (startedInHeaderZone) {
                                setCollapsed(!collapsed)
                            }
                            return true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            setHandleHighlighted(false)
                            draggingSheet = false
                            recycleTracker()
                            animateCardBackToRest()
                            return true
                        }
                    }
                    return super.onTouchEvent(event)
                }
            }.apply {
                clipChildren = true
                clipToPadding = true
                setPadding(
                    cardPadHPx,
                    (4 * density).toInt(),
                    cardPadHPx,
                    (14 * density).toInt(),
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = cardCornerRadius
                    setColor(OVERLAY_SOLID_BG)
                }
            }

            // Top-center drag handle bar (swipe down to collapse options, swipe up to expand)
            handleBarDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 3f * density
                setColor(Color.argb(115, 255, 255, 255))
            }
            val handleBar = View(context).apply {
                background = handleBarDrawable
            }
            handleContainer = FrameLayout(context).apply {
                setPadding(0, (8 * density).toInt(), 0, (10 * density).toInt())
                addView(
                    handleBar,
                    FrameLayout.LayoutParams(
                        (40 * density).toInt(),
                        (4.5f * density).toInt().coerceAtLeast(4),
                        Gravity.CENTER,
                    ),
                )
            }
            card.addView(
                handleContainer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )

            // Multi-question step header (left ← back arrow + inline selected summary + right "1 / 3" progress)
            // Keeping summaryView inline inside this fixed-height row guarantees questionView never shifts
            // vertically between steps 1, 2, 3, ...
            val backArrowTipInsetPx = (9 * density).toInt()
            backStepBtn = BackArrowIconView(context).apply {
                contentDescription = context.getString(R.string.agent_choice_back_desc)
                isClickable = true
                isFocusable = true
                background = createPillRipple(
                    cornerRadiusPx = 15f * density,
                    fillColor = null,
                    rippleColor = Color.argb(48, 255, 255, 255),
                )
                visibility = View.INVISIBLE
            }
            summaryView = TextView(context).apply {
                textSize = 12f
                setTextColor(Color.argb(145, 255, 255, 255))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
            }
            stepCounterView = TextView(context).apply {
                textSize = 12f
                setTextColor(Color.argb(170, 255, 255, 255))
                setTypeface(null, Typeface.BOLD)
            }
            stepHeaderRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = if (isMultiStep) View.VISIBLE else View.GONE
                addView(
                    backStepBtn,
                    LinearLayout.LayoutParams(
                        (32 * density).toInt(),
                        (30 * density).toInt(),
                    ),
                )
                addView(
                    summaryView,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = (4 * density).toInt()
                        marginEnd = (10 * density).toInt()
                    },
                )
                addView(stepCounterView)
            }
            card.addView(
                stepHeaderRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = (innerInsetPx - backArrowTipInsetPx).coerceAtLeast(0)
                    marginEnd = innerInsetPx
                    bottomMargin = (6 * density).toInt()
                },
            )

            questionView = YellowUnderlinedTextView(context).apply {
                text = questions.first().question
                textSize = 16.5f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                setLineSpacing(5f * density, 1.22f)
                setPadding(0, 0, 0, (8 * density).toInt())
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(
                questionView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = innerInsetPx
                    marginEnd = innerInsetPx
                    topMargin = (2 * density).toInt()
                    bottomMargin = (14 * density).toInt()
                },
            )

            // Options grid / list
            optionsContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(
                    innerInsetPx,
                    (4 * density).toInt(),
                    innerInsetPx,
                    (10 * density).toInt(),
                )
            }
            val gapPx = (6 * density).toInt()

            lateinit var renderStep: (index: Int, animateDir: Int) -> Unit

            fun recordAnswerAndAdvance(answer: String) {
                selectedAnswers[currentIndex] = answer
                if (currentIndex + 1 < questions.size) {
                    renderStep(currentIndex + 1, 1)
                } else {
                    hideImeAndReleaseFocus()
                    if (questions.size == 1) {
                        deliver(UserChoiceResult.Selected(answer))
                    } else {
                        val batchAnswers = questions.mapIndexed { idx, q ->
                            q.question to (selectedAnswers[idx] ?: "")
                        }
                        deliver(UserChoiceResult.SelectedBatch(batchAnswers))
                    }
                }
            }

            fun createOptionButton(label: String, isPreviouslySelected: Boolean): TextView {
                return TextView(context).apply {
                    text = label
                    contentDescription = label
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    if (isPreviouslySelected) {
                        setTypeface(null, Typeface.BOLD)
                    }
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    minHeight = (46 * density).toInt()
                    setPadding(
                        (14 * density).toInt(),
                        (11 * density).toInt(),
                        (14 * density).toInt(),
                        (11 * density).toInt(),
                    )
                    background = createPillRipple(
                        cornerRadiusPx = 14f * density,
                        fillColor = if (isPreviouslySelected) OVERLAY_BUTTON_BG_SELECTED else null,
                        rippleColor = Color.argb(56, 255, 255, 255),
                    )
                    isHapticFeedbackEnabled = false
                    setOnClickListener {
                        AppHaptics.playHeavyThud(context)
                        recordAnswerAndAdvance(label)
                    }
                }
            }

            fun populateOptionsFor(stepIndex: Int) {
                optionsContainer.removeAllViews()
                val options = questions[stepIndex].options
                val prevChoice = selectedAnswers[stepIndex]
                options.forEachIndexed { idx, label ->
                    val btn = createOptionButton(label, isPreviouslySelected = prevChoice == label)
                    optionsContainer.addView(
                        btn,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            if (idx > 0) topMargin = gapPx
                        },
                    )
                }
            }

            backStepBtn.isHapticFeedbackEnabled = false
            backStepBtn.setOnClickListener {
                if (currentIndex > 0) {
                    AppHaptics.playHeavyThud(context)
                    renderStep(currentIndex - 1, -1)
                }
            }

            scroll = MaxHeightScrollView(context, maxScrollRatioPx).apply {
                configureOverlayScrollbar(this, density)
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength((20 * density).toInt())
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                clipChildren = true
                clipToPadding = true
                outlineProvider = ViewOutlineProvider.BOUNDS
                clipToOutline = true
                addView(
                    optionsContainer,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            scrollViewport = FrameLayout(context).apply {
                clipChildren = true
                clipToPadding = true
                outlineProvider = ViewOutlineProvider.BOUNDS
                clipToOutline = true
                addView(
                    scroll,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP,
                    ),
                )
            }
            card.boundedScrollView = scroll
            card.boundedScrollHost = scrollViewport
            card.addView(
                scrollViewport,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )

            // Always-visible footer bar: custom answer input + monochrome Send button + stop button
            fun submitCustomText() {
                val entered = customEditText.text?.toString().orEmpty().trim()
                if (entered.isEmpty()) return
                AppHaptics.playHeavyThud(context)
                hideImeAndReleaseFocus()
                customEditText.setText("")
                recordAnswerAndAdvance(entered)
            }

            val customInputBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(OVERLAY_INPUT_BG)
            }
            customEditText = EditText(context).apply {
                hint = context.getString(R.string.agent_choice_custom_hint)
                setHintTextColor(Color.argb(120, 255, 255, 255))
                setTextColor(Color.WHITE)
                textSize = 14f
                isSingleLine = true
                imeOptions = EditorInfo.IME_ACTION_SEND
                minHeight = (42 * density).toInt()
                setPadding(
                    (14 * density).toInt(),
                    (10 * density).toInt(),
                    (14 * density).toInt(),
                    (10 * density).toInt(),
                )
                background = customInputBg
                setOnFocusChangeListener { _, hasFocus ->
                    customInputBg.setColor(if (hasFocus) OVERLAY_INPUT_BG_FOCUSED else OVERLAY_INPUT_BG)
                }
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        val notFocusable = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
                        if (notFocusable || !hasFocus() || !wasImeVisible) {
                            requestFocusAndShowIme()
                        }
                    }
                    false
                }
                setOnEditorActionListener { _, actionId, event ->
                    if (actionId == EditorInfo.IME_ACTION_SEND ||
                        actionId == EditorInfo.IME_ACTION_DONE ||
                        (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP)
                    ) {
                        submitCustomText()
                        true
                    } else {
                        false
                    }
                }
            }
            sendBtn = TextView(context).apply {
                text = context.getString(R.string.agent_choice_send)
                textSize = 13.5f
                setTextColor(Color.argb(120, 255, 255, 255))
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = (42 * density).toInt()
                setPadding(
                    (14 * density).toInt(),
                    (10 * density).toInt(),
                    (14 * density).toInt(),
                    (10 * density).toInt(),
                )
                background = createPillRipple(
                    cornerRadiusPx = 14f * density,
                    fillColor = null,
                    rippleColor = Color.argb(56, 255, 255, 255),
                )
                setOnClickListener { submitCustomText() }
            }
            customEditText.addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val hasText = !s.isNullOrBlank()
                        sendBtn.setTextColor(if (hasText) Color.WHITE else Color.argb(120, 255, 255, 255))
                    }
                },
            )
            val cancelBtnSizePx = (38 * density).toInt()
            val cancelBtn = createAgentStopButton(context, diameterDp = 38f) {
                hideImeAndReleaseFocus()
                deliver(UserChoiceResult.Cancelled)
            }
            footerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(
                    innerInsetPx,
                    (2 * density).toInt(),
                    innerInsetPx,
                    (2 * density).toInt(),
                )
                addView(
                    customEditText,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (8 * density).toInt()
                    },
                )
                addView(
                    sendBtn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginEnd = (10 * density).toInt()
                    },
                )
                addView(
                    cancelBtn,
                    LinearLayout.LayoutParams(cancelBtnSizePx, cancelBtnSizePx),
                )
            }
            card.addView(
                footerRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = (12 * density).toInt()
                },
            )

            renderStep = { index, animateDir ->
                currentIndex = index
                val q = questions[index]
                hideImeAndReleaseFocus()
                customEditText.setText("")
                if (isMultiStep) {
                    stepCounterView.text = "${index + 1} / ${questions.size}"
                    backStepBtn.visibility = if (index > 0) View.VISIBLE else View.INVISIBLE
                    val chosenSoFar = (0 until index).mapNotNull { selectedAnswers[it] }
                    summaryView.text = chosenSoFar.joinToString(" · ")
                }
                questionView.text = q.question
                populateOptionsFor(index)
                AppFontManager.applyToTree(optionsContainer)
                scroll.scrollTo(0, 0)
                if (animateDir != 0) {
                    val shiftPx = animateDir * 18f * density
                    questionView.animate().cancel()
                    scrollViewport.animate().cancel()
                    questionView.translationX = shiftPx
                    questionView.alpha = 0.25f
                    scrollViewport.translationX = shiftPx
                    scrollViewport.alpha = 0.25f
                    questionView.animate()
                        .translationX(0f)
                        .alpha(1f)
                        .setDuration(140L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                    scrollViewport.animate()
                        .translationX(0f)
                        .alpha(1f)
                        .setDuration(140L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
                updateCardBounds()
                onStepChanged?.invoke(index, q)
            }

            // Pre-measure every step in a multi-question flow so all steps lock to the exact same
            // card height (capped at the fixed maximum height) without jumping between questions.
            if (isMultiStep) {
                val maxAllowedH = computeMaxCardHeight(imeBottomPx = 0)
                val widthSpec = View.MeasureSpec.makeMeasureSpec(cardWidth, View.MeasureSpec.EXACTLY)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(maxAllowedH, View.MeasureSpec.AT_MOST)
                var maxStepHeight = 0
                for (idx in questions.indices) {
                    stepCounterView.text = "${idx + 1} / ${questions.size}"
                    backStepBtn.visibility = if (idx > 0) View.VISIBLE else View.INVISIBLE
                    summaryView.text = if (idx > 0) "選択済み" else ""
                    questionView.text = questions[idx].question
                    populateOptionsFor(idx)
                    AppFontManager.applyToTree(card)
                    card.measure(widthSpec, heightSpec)
                    if (card.measuredHeight > maxStepHeight) {
                        maxStepHeight = card.measuredHeight
                    }
                }
                lockedMultiStepHeightPx = maxStepHeight
                    .coerceAtMost(maxAllowedH)
                    .coerceAtLeast((220 * density).toInt())
            }
            renderStep(0, 0)

            shadowHost = object : OverlayShadowLayout(context, cornerRadiusPx = cardCornerRadius) {
                override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                    super.onWindowFocusChanged(hasWindowFocus)
                    if (hasWindowFocus && pendingShowIme && !collapsed) {
                        pendingShowIme = false
                        showImeForCustomEdit()
                    }
                }

                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        val hasFocus = customEditText.hasFocus() ||
                            (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
                        if (wasImeVisible) {
                            pendingShowIme = false
                            runCatching { imm?.hideSoftInputFromWindow(customEditText.windowToken, 0) }
                            return true
                        }
                        if (hasFocus) {
                            hideImeAndReleaseFocus()
                            return true
                        }
                        if (isMultiStep && currentIndex > 0) {
                            renderStep(currentIndex - 1, -1)
                            return true
                        }
                    }
                    return super.dispatchKeyEvent(event)
                }
            }.apply {
                setShadowProfile(
                    ambientBlurDp = 17f,
                    ambientOffsetYDp = 7f,
                    ambientAlpha = 180,
                    contactBlurDp = 6f,
                    contactOffsetYDp = 2.5f,
                    contactAlpha = 135,
                )
                setPadding(shadowPadH, shadowPadTop, shadowPadH, shadowPadBottom)
                addView(
                    card,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                shadowHost.setOnApplyWindowInsetsListener { _, insets ->
                    val imeVisible = insets.isVisible(WindowInsets.Type.ime())
                    val imeBottom = if (imeVisible) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
                    if (wasImeVisible && !imeVisible) {
                        // Release window focus cleanly once IME closes while keeping input text intact.
                        pendingShowIme = false
                        customEditText.clearFocus()
                        setWindowFocusable(false)
                    }
                    wasImeVisible = imeVisible
                    lastImeBottomPx = imeBottom
                    updateCardBounds()
                    val desiredY = if (imeVisible) 0 else baseBottomY
                    if (lp.y != desiredY) {
                        lp.y = desiredY
                        scheduleLayoutUpdate()
                    }
                    insets
                }
            }
            Log.d(
                TAG,
                "Showing choice overlay: questions=${questions.size} firstOptions=${questions.first().options.size} bottomBarInsetPx=$bottomBarInsetPx baseBottomY=$baseBottomY",
            )

            runCatching {
                AppFontManager.applyToTree(shadowHost)
                shadowHost.alpha = 0f
                shadowHost.translationY = 20f * density
                wm.addView(shadowHost, lp)
                rootView = shadowHost
                layoutParams = lp
                shadowHost.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
                playPromptHaptic()
            }.onFailure { t ->
                Log.e(TAG, "Failed to attach choice overlay", t)
                deliver(UserChoiceResult.Cancelled)
            }
        }
    }

    fun showFailure(reason: String) {
        val gen = showGeneration.incrementAndGet()
        val displayReason = reason.trim().ifEmpty { context.getString(R.string.agent_failure_default_reason) }
        mainHandler.post {
            if (showGeneration.get() != gen) return@post
            dismissInternal(notifyCancel = true)

            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            val density = context.resources.displayMetrics.density
            val dm = context.resources.displayMetrics
            val cardCornerRadius = 24f * density
            val shadowPadH = (22 * density).toInt()
            val shadowPadTop = (18 * density).toInt()
            val shadowPadBottom = (30 * density).toInt()
            val availableCardW = (dm.widthPixels - shadowPadH * 2).coerceAtLeast((220 * density).toInt())
            val cardWidth = minOf(
                (dm.widthPixels * 0.92f).toInt(),
                (440 * density).toInt(),
                availableCardW,
            )
            val screenHeightPx = resolveScreenHeightPx(wm, dm)
            val bottomBarInsetPx = resolveBottomBarInsetPx(wm, density)
            val bottomClearancePx = (24 * density).toInt()
            val baseBottomY = (bottomBarInsetPx + bottomClearancePx - shadowPadBottom).coerceAtLeast(0)
            val topSafePx = (148 * density).toInt()
            val maxReasonRatioPx = (screenHeightPx * 0.32f).toInt().coerceAtLeast((100 * density).toInt())
            val cardPadHPx = (8.5f * density).toInt()
            val innerInsetPx = (11.5f * density).toInt()

            fun computeMaxCardHeight(imeBottomPx: Int): Int {
                val bottomReserved = if (imeBottomPx > 0) {
                    imeBottomPx + shadowPadBottom
                } else {
                    bottomBarInsetPx + bottomClearancePx
                }
                return (screenHeightPx - topSafePx - bottomReserved - shadowPadTop)
                    .coerceAtLeast((150 * density).toInt())
            }

            val card = BoundedCardLayout(
                context = context,
                maxCardHeightPx = computeMaxCardHeight(imeBottomPx = 0),
                maxScrollHeightPx = maxReasonRatioPx,
            ).apply {
                clipChildren = true
                clipToPadding = true
                setPadding(
                    cardPadHPx,
                    (16 * density).toInt(),
                    cardPadHPx,
                    (14 * density).toInt(),
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = cardCornerRadius
                    setColor(OVERLAY_SOLID_BG)
                }
            }

            // Header row: coral dot + failure title
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#E69F99"))
                }
            }
            val titleView = TextView(context).apply {
                text = context.getString(R.string.agent_failure_title)
                textSize = 12f
                setTextColor(Color.parseColor("#E69F99"))
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    dot,
                    LinearLayout.LayoutParams((8 * density).toInt(), (8 * density).toInt()).apply {
                        marginEnd = (8 * density).toInt()
                    },
                )
                addView(
                    titleView,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
            card.addView(
                headerRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = innerInsetPx
                    marginEnd = innerInsetPx
                },
            )

            // Reason body (scrollable and strictly clipped inside viewport)
            val reasonView = TextView(context).apply {
                text = displayReason
                textSize = 15.5f
                setTextColor(Color.WHITE)
                setLineSpacing(0f, 1.3f)
                setPadding(innerInsetPx, 0, innerInsetPx, 0)
            }
            val reasonScroll = MaxHeightScrollView(context, maxReasonRatioPx).apply {
                configureOverlayScrollbar(this, density)
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength((16 * density).toInt())
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                clipChildren = true
                clipToPadding = true
                outlineProvider = ViewOutlineProvider.BOUNDS
                clipToOutline = true
                addView(
                    reasonView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            val reasonViewport = FrameLayout(context).apply {
                clipChildren = true
                clipToPadding = true
                outlineProvider = ViewOutlineProvider.BOUNDS
                clipToOutline = true
                addView(
                    reasonScroll,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            card.boundedScrollView = reasonScroll
            card.boundedScrollHost = reasonViewport
            card.addView(
                reasonViewport,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = (12 * density).toInt()
                    bottomMargin = (18 * density).toInt()
                },
            )

            // Close button (borderless lifted tonal pill matching selection buttons)
            val closeBtn = TextView(context).apply {
                text = context.getString(R.string.agent_failure_close)
                contentDescription = text
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = (46 * density).toInt()
                setPadding(
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                )
                background = createPillRipple(
                    cornerRadiusPx = 14f * density,
                    fillColor = null,
                    rippleColor = Color.argb(56, 255, 255, 255),
                )
                isHapticFeedbackEnabled = false
                setOnClickListener {
                    AppHaptics.playHeavyThud(context)
                    showGeneration.incrementAndGet()
                    dismissInternal(notifyCancel = false)
                }
            }
            val closeHost = FrameLayout(context).apply {
                clipChildren = false
                clipToPadding = false
                setPadding(innerInsetPx, (2 * density).toInt(), innerInsetPx, (6 * density).toInt())
                addView(
                    closeBtn,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            card.addView(
                closeHost,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )

            val shadowHost = OverlayShadowLayout(context, cornerRadiusPx = cardCornerRadius).apply {
                setShadowProfile(
                    ambientBlurDp = 17f,
                    ambientOffsetYDp = 7f,
                    ambientAlpha = 180,
                    contactBlurDp = 6f,
                    contactOffsetYDp = 2.5f,
                    contactAlpha = 135,
                )
                setPadding(shadowPadH, shadowPadTop, shadowPadH, shadowPadBottom)
                addView(
                    card,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }

            @Suppress("DEPRECATION")
            val softInput = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }

            val lp = WindowManager.LayoutParams(
                cardWidth + shadowPadH * 2,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = WindowInsets.Type.ime()
                }
                y = baseBottomY
                softInputMode = softInput
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var layoutUpdateScheduled = false
                shadowHost.setOnApplyWindowInsetsListener { v, insets ->
                    val imeVisible = insets.isVisible(WindowInsets.Type.ime())
                    val imeBottom = if (imeVisible) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
                    val nextMaxCard = computeMaxCardHeight(imeBottom)
                    if (card.maxCardHeightPx != nextMaxCard) {
                        card.maxCardHeightPx = nextMaxCard
                        card.requestLayout()
                    }
                    val desiredY = if (imeVisible) 0 else baseBottomY
                    if (lp.y != desiredY) {
                        lp.y = desiredY
                        if (!layoutUpdateScheduled) {
                            layoutUpdateScheduled = true
                            v.post {
                                layoutUpdateScheduled = false
                                if (rootView === v && v.isAttachedToWindow) {
                                    runCatching { wm.updateViewLayout(v, lp) }
                                }
                            }
                        }
                    }
                    insets
                }
            }
            Log.d(
                TAG,
                "Showing failure overlay: bottomBarInsetPx=$bottomBarInsetPx baseBottomY=$baseBottomY reason='${displayReason.take(60)}'",
            )

            runCatching {
                AppFontManager.applyToTree(shadowHost)
                shadowHost.alpha = 0f
                shadowHost.translationY = 20f * density
                wm.addView(shadowHost, lp)
                rootView = shadowHost
                layoutParams = lp
                shadowHost.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
                playPromptHaptic()
            }.onFailure { t ->
                Log.e(TAG, "Failed to attach failure overlay", t)
            }
        }
    }

    fun showResult(answer: String) {
        val displayAnswer = answer.trim()
        if (displayAnswer.isEmpty()) return
        val gen = showGeneration.incrementAndGet()
        mainHandler.post {
            if (showGeneration.get() != gen) return@post
            dismissInternal(notifyCancel = true)

            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            val density = context.resources.displayMetrics.density
            val dm = context.resources.displayMetrics
            val cardCornerRadius = 24f * density
            val shadowPadH = (22 * density).toInt()
            val shadowPadTop = (18 * density).toInt()
            val shadowPadBottom = (30 * density).toInt()
            val availableCardW = (dm.widthPixels - shadowPadH * 2).coerceAtLeast((220 * density).toInt())
            val cardWidth = minOf(
                (dm.widthPixels * 0.92f).toInt(),
                (440 * density).toInt(),
                availableCardW,
            )
            val screenHeightPx = resolveScreenHeightPx(wm, dm)
            val bottomBarInsetPx = resolveBottomBarInsetPx(wm, density)
            val bottomClearancePx = (24 * density).toInt()
            val baseBottomY = (bottomBarInsetPx + bottomClearancePx - shadowPadBottom).coerceAtLeast(0)
            val topSafePx = (148 * density).toInt()
            val maxAnswerRatioPx = (screenHeightPx * 0.36f).toInt().coerceAtLeast((120 * density).toInt())
            val cardPadHPx = (8.5f * density).toInt()
            val innerInsetPx = (11.5f * density).toInt()

            fun computeMaxCardHeight(imeBottomPx: Int): Int {
                val bottomReserved = if (imeBottomPx > 0) {
                    imeBottomPx + shadowPadBottom
                } else {
                    bottomBarInsetPx + bottomClearancePx
                }
                return (screenHeightPx - topSafePx - bottomReserved - shadowPadTop)
                    .coerceAtLeast((150 * density).toInt())
            }

            val lines = displayAnswer.lines()
            val maxLineUnits = lines.maxOfOrNull { estimateVisualUnits(it) } ?: 0f
            val isHeroShortSingle = lines.size == 1 && maxLineUnits <= 10f
            val isMediumSingle = lines.size == 1 && maxLineUnits <= 18f
            val isCompactSingle = lines.size == 1 && maxLineUnits <= 34f
            val isCompactMulti = lines.size in 2..3 && maxLineUnits <= 18f
            val isCenteredStyle = isHeroShortSingle || isMediumSingle || isCompactSingle || isCompactMulti

            val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
            val dismissThresholdPx = 56f * density
            val flingDismissVelocityPx = 480f * density
            var dismissing = false

            lateinit var shadowHost: OverlayShadowLayout
            lateinit var answerScroll: MaxHeightScrollView
            lateinit var card: BoundedCardLayout

            fun animateResultBackToRest() {
                card.animate().cancel()
                shadowHost.animate().cancel()
                card.animate()
                    .translationY(0f)
                    .setDuration(160L)
                    .setInterpolator(DecelerateInterpolator())
                    .setUpdateListener { shadowHost.invalidate() }
                    .withEndAction { shadowHost.invalidate() }
                    .start()
                shadowHost.animate()
                    .alpha(1f)
                    .setDuration(160L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }

            fun dismissWithSwipe() {
                if (dismissing) return
                dismissing = true
                AppHaptics.playHeavyThud(context)
                val dismissGen = showGeneration.incrementAndGet()
                card.animate().cancel()
                shadowHost.animate().cancel()
                shadowHost.animate()
                    .alpha(0f)
                    .translationY(24f * density)
                    .setDuration(140L)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        if (showGeneration.get() == dismissGen) {
                            dismissInternal(notifyCancel = false)
                        }
                    }
                    .start()
            }

            card = object : BoundedCardLayout(
                context = context,
                maxCardHeightPx = computeMaxCardHeight(imeBottomPx = 0),
                maxScrollHeightPx = maxAnswerRatioPx,
            ) {
                private var downRawX = 0f
                private var downRawY = 0f
                private var dragging = false
                private var velocityTracker: VelocityTracker? = null

                private fun recycleTracker() {
                    velocityTracker?.recycle()
                    velocityTracker = null
                }

                override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                    if (dismissing) return true
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downRawX = ev.rawX
                            downRawY = ev.rawY
                            dragging = false
                            recycleTracker()
                            velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                            return false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            velocityTracker?.addMovement(ev)
                            val dx = ev.rawX - downRawX
                            val dy = ev.rawY - downRawY
                            if (!answerScroll.canScrollVertically(-1) &&
                                dy > touchSlopPx &&
                                dy > abs(dx) * 1.25f
                            ) {
                                dragging = true
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            recycleTracker()
                        }
                    }
                    return super.onInterceptTouchEvent(ev)
                }

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    if (dismissing) return true
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> return true
                        MotionEvent.ACTION_MOVE -> {
                            velocityTracker?.addMovement(event)
                            val dx = event.rawX - downRawX
                            val dy = event.rawY - downRawY
                            if (!dragging && dy > touchSlopPx && dy > abs(dx) * 1.25f) {
                                dragging = true
                            }
                            if (dragging) {
                                val dragOffset = if (dy >= 0f) {
                                    (dy * 0.42f).coerceAtMost(26f * density)
                                } else {
                                    (dy * 0.12f).coerceAtLeast(-8f * density)
                                }
                                translationY = dragOffset
                                shadowHost.alpha = if (dy >= 0f) {
                                    (1f - (dy / (180f * density)).coerceIn(0f, 0.55f))
                                } else {
                                    1f
                                }
                                shadowHost.invalidate()
                            }
                            return true
                        }
                        MotionEvent.ACTION_UP -> {
                            velocityTracker?.addMovement(event)
                            velocityTracker?.computeCurrentVelocity(1000)
                            val vy = velocityTracker?.yVelocity ?: 0f
                            val dy = event.rawY - downRawY
                            recycleTracker()
                            if (dragging) {
                                dragging = false
                                if (dy > dismissThresholdPx || (dy > 16f * density && vy > flingDismissVelocityPx)) {
                                    dismissWithSwipe()
                                } else {
                                    animateResultBackToRest()
                                }
                            }
                            return true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            dragging = false
                            recycleTracker()
                            animateResultBackToRest()
                            return true
                        }
                    }
                    return super.onTouchEvent(event)
                }
            }.apply {
                clipChildren = true
                clipToPadding = true
                setPadding(
                    cardPadHPx,
                    ((if (isCenteredStyle) 22 else 16) * density).toInt(),
                    cardPadHPx,
                    (14 * density).toInt(),
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = cardCornerRadius
                    setColor(OVERLAY_SOLID_BG)
                }
            }

            // Pure result value (adaptive hero typography, scrollable if multi-line/long)
            val answerPadVPx = (4 * density).toInt()
            val answerView = TextView(context).apply {
                text = displayAnswer
                contentDescription = displayAnswer
                setTextColor(Color.WHITE)
                setPadding(innerInsetPx, answerPadVPx, innerInsetPx, answerPadVPx)
                when {
                    isHeroShortSingle -> {
                        textSize = 34f
                        setTypeface(null, Typeface.BOLD)
                        gravity = Gravity.CENTER_HORIZONTAL
                        letterSpacing = 0.02f
                    }
                    isMediumSingle -> {
                        textSize = 25f
                        setTypeface(null, Typeface.BOLD)
                        gravity = Gravity.CENTER_HORIZONTAL
                        setLineSpacing(2f * density, 1.22f)
                    }
                    isCompactSingle -> {
                        textSize = 19.5f
                        setTypeface(null, Typeface.BOLD)
                        gravity = Gravity.CENTER_HORIZONTAL
                        setLineSpacing(3f * density, 1.26f)
                    }
                    isCompactMulti -> {
                        textSize = 21f
                        setTypeface(null, Typeface.BOLD)
                        gravity = Gravity.CENTER_HORIZONTAL
                        setLineSpacing(4f * density, 1.25f)
                    }
                    else -> {
                        textSize = 16f
                        gravity = Gravity.START
                        setLineSpacing(2f * density, 1.35f)
                    }
                }
            }
            answerScroll = MaxHeightScrollView(context, maxAnswerRatioPx).apply {
                configureOverlayScrollbar(this, density)
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength((16 * density).toInt())
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                clipChildren = true
                clipToPadding = true
                outlineProvider = ViewOutlineProvider.BOUNDS
                clipToOutline = true
                addView(
                    answerView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            val answerViewport = FrameLayout(context).apply {
                clipChildren = true
                clipToPadding = true
                outlineProvider = ViewOutlineProvider.BOUNDS
                clipToOutline = true
                addView(
                    answerScroll,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            card.boundedScrollView = answerScroll
            card.boundedScrollHost = answerViewport
            card.addView(
                answerViewport,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = ((if (isCenteredStyle) 20 else 14) * density).toInt()
                },
            )

            // Action row: flat Copy & Close buttons
            lateinit var copyBtn: TextView
            val resetCopiedState = Runnable {
                if (rootView != null && copyBtn.isAttachedToWindow) {
                    copyBtn.text = context.getString(R.string.agent_result_copy)
                    copyBtn.contentDescription = copyBtn.text
                }
                pendingTransientRunnable = null
            }
            copyBtn = TextView(context).apply {
                text = context.getString(R.string.agent_result_copy)
                contentDescription = text
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = (46 * density).toInt()
                setPadding(
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                )
                background = createPillRipple(
                    cornerRadiusPx = 14f * density,
                    fillColor = null,
                    rippleColor = Color.argb(56, 255, 255, 255),
                )
                isHapticFeedbackEnabled = false
                setOnClickListener {
                    AppHaptics.playHeavyThud(context)
                    runCatching {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText(null, displayAnswer))
                    }
                    pendingTransientRunnable?.let { mainHandler.removeCallbacks(it) }
                    text = context.getString(R.string.agent_result_copied)
                    contentDescription = text
                    pendingTransientRunnable = resetCopiedState
                    mainHandler.postDelayed(resetCopiedState, 1600L)
                }
            }

            val closeBtn = TextView(context).apply {
                text = context.getString(R.string.agent_result_close)
                contentDescription = text
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = (46 * density).toInt()
                setPadding(
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                )
                background = createPillRipple(
                    cornerRadiusPx = 14f * density,
                    fillColor = null,
                    rippleColor = Color.argb(56, 255, 255, 255),
                )
                isHapticFeedbackEnabled = false
                setOnClickListener {
                    AppHaptics.playHeavyThud(context)
                    showGeneration.incrementAndGet()
                    dismissInternal(notifyCancel = false)
                }
            }

            val actionsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
                setPadding(innerInsetPx, (2 * density).toInt(), innerInsetPx, (6 * density).toInt())
                addView(
                    copyBtn,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (10 * density).toInt()
                    },
                )
                addView(
                    closeBtn,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
            card.addView(
                actionsRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )

            shadowHost = OverlayShadowLayout(context, cornerRadiusPx = cardCornerRadius).apply {
                setShadowProfile(
                    ambientBlurDp = 17f,
                    ambientOffsetYDp = 7f,
                    ambientAlpha = 180,
                    contactBlurDp = 6f,
                    contactOffsetYDp = 2.5f,
                    contactAlpha = 135,
                )
                setPadding(shadowPadH, shadowPadTop, shadowPadH, shadowPadBottom)
                addView(
                    card,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }

            @Suppress("DEPRECATION")
            val softInput = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }

            val lp = WindowManager.LayoutParams(
                cardWidth + shadowPadH * 2,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = WindowInsets.Type.ime()
                }
                y = baseBottomY
                softInputMode = softInput
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var layoutUpdateScheduled = false
                shadowHost.setOnApplyWindowInsetsListener { v, insets ->
                    val imeVisible = insets.isVisible(WindowInsets.Type.ime())
                    val imeBottom = if (imeVisible) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
                    val nextMaxCard = computeMaxCardHeight(imeBottom)
                    if (card.maxCardHeightPx != nextMaxCard) {
                        card.maxCardHeightPx = nextMaxCard
                        card.requestLayout()
                    }
                    val desiredY = if (imeVisible) 0 else baseBottomY
                    if (lp.y != desiredY) {
                        lp.y = desiredY
                        if (!layoutUpdateScheduled) {
                            layoutUpdateScheduled = true
                            v.post {
                                layoutUpdateScheduled = false
                                if (rootView === v && v.isAttachedToWindow) {
                                    runCatching { wm.updateViewLayout(v, lp) }
                                }
                            }
                        }
                    }
                    insets
                }
            }
            Log.d(
                TAG,
                "Showing result overlay: bottomBarInsetPx=$bottomBarInsetPx baseBottomY=$baseBottomY answer='${displayAnswer.replace('\n', ' ').take(60)}'",
            )

            runCatching {
                AppFontManager.applyToTree(shadowHost)
                shadowHost.alpha = 0f
                shadowHost.translationY = 20f * density
                wm.addView(shadowHost, lp)
                rootView = shadowHost
                layoutParams = lp
                shadowHost.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
                playPromptHaptic()
            }.onFailure { t ->
                Log.e(TAG, "Failed to attach result overlay", t)
            }
        }
    }

    private fun estimateVisualUnits(line: String): Float {
        var units = 0f
        for (ch in line) {
            units += if (ch.code > 0x2E7F) 1.8f else 1.0f
        }
        return units
    }

    fun dismiss(notifyCancel: Boolean = false) {
        showGeneration.incrementAndGet()
        mainHandler.post {
            dismissInternal(notifyCancel)
        }
    }

    fun setTemporarilyHiddenOnMain(hidden: Boolean): Boolean {
        val view = rootView ?: return false
        if (view.parent == null && !view.isAttachedToWindow) return false
        view.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        return true
    }

    private fun dismissInternal(notifyCancel: Boolean) {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null) {
            removeAttachedView(wm)
        } else {
            rootView = null
            layoutParams = null
        }
        val cb = pendingCallback
        val delivered = pendingDelivered
        pendingCallback = null
        pendingDelivered = null
        if (notifyCancel && cb != null && delivered != null && delivered.compareAndSet(false, true)) {
            cb.invoke(UserChoiceResult.Cancelled)
        }
    }

    private fun removeAttachedView(wm: WindowManager) {
        pendingTransientRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingTransientRunnable = null
        val view = rootView ?: return
        rootView = null
        layoutParams = null
        view.animate().cancel()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        runCatching { imm?.hideSoftInputFromWindow(view.windowToken, 0) }
        if (view.parent != null || view.isAttachedToWindow) {
            runCatching { wm.removeViewImmediate(view) }
                .onFailure { runCatching { wm.removeView(view) } }
        }
    }

    private fun configureOverlayScrollbar(scrollView: ScrollView, density: Float) {
        val thumbWidthPx = (3f * density).toInt().coerceAtLeast(3)
        scrollView.isVerticalScrollBarEnabled = true
        scrollView.isScrollbarFadingEnabled = false
        scrollView.scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY
        scrollView.scrollBarSize = thumbWidthPx
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            scrollView.verticalScrollbarThumbDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = thumbWidthPx * 0.5f
                setColor(Color.argb(105, 255, 255, 255))
                setSize(thumbWidthPx, (24 * density).toInt())
            }
            scrollView.verticalScrollbarTrackDrawable = null
        }
    }

    private fun createPillRipple(
        cornerRadiusPx: Float,
        fillColor: Int?,
        rippleColor: Int,
    ): RippleDrawable {
        val content = fillColor?.let { color ->
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerRadiusPx
                setColor(color)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private fun resolveScreenHeightPx(wm: WindowManager, dm: android.util.DisplayMetrics): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val h = runCatching { wm.currentWindowMetrics.bounds.height() }.getOrDefault(0)
            if (h > 0) return h
        }
        return dm.heightPixels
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
            if (metricsResult != null) {
                return metricsResult
            }
        }
        val fromResources = runCatching {
            val navId = context.resources.getIdentifier("navigation_bar_height", "dimen", "android")
            val gestureId = context.resources.getIdentifier("navigation_bar_gesture_height", "dimen", "android")
            val navPx = if (navId > 0) context.resources.getDimensionPixelSize(navId) else 0
            val gesturePx = if (gestureId > 0) context.resources.getDimensionPixelSize(gestureId) else 0
            maxOf(navPx, gesturePx)
        }.getOrDefault(0)
        return fromResources.coerceAtLeast((36 * density).toInt())
    }

    private fun playPromptHaptic() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            } ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                vibrator.vibrate(VibrationEffect.createOneShot(18L, 120))
            }
        }
    }

    private class BackArrowIconView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.argb(215, 255, 255, 255)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val halfShaft = 7f * density
            val headSize = 5.2f * density
            val leftX = cx - halfShaft
            val rightX = cx + halfShaft
            canvas.drawLine(rightX, cy, leftX, cy, arrowPaint)
            canvas.drawLine(leftX + headSize, cy - headSize, leftX, cy, arrowPaint)
            canvas.drawLine(leftX + headSize, cy + headSize, leftX, cy, arrowPaint)
        }
    }

    private class YellowUnderlinedTextView(context: Context) : TextView(context) {
        private val density = context.resources.displayMetrics.density
        private val underlineThickness = 2.5f * density
        private val underlineGap = 4.5f * density
        private val underlineRadius = underlineThickness * 0.5f
        private val rect = RectF()
        private val underlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#DCC372")
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val textLayout = layout ?: return
            val padLeft = totalPaddingLeft.toFloat()
            val padTop = totalPaddingTop.toFloat()
            val maxLinesDrawn = minOf(textLayout.lineCount, maxLines.coerceAtLeast(1))
            for (line in 0 until maxLinesDrawn) {
                val lineLeft = textLayout.getLineLeft(line)
                val lineRight = textLayout.getLineRight(line)
                if (lineRight <= lineLeft) continue
                val top = padTop + textLayout.getLineBaseline(line) + underlineGap
                rect.set(
                    padLeft + lineLeft,
                    top,
                    padLeft + lineRight,
                    top + underlineThickness,
                )
                canvas.drawRoundRect(rect, underlineRadius, underlineRadius, underlinePaint)
            }
        }
    }

    private open class BoundedCardLayout(
        context: Context,
        var maxCardHeightPx: Int,
        var maxScrollHeightPx: Int,
    ) : LinearLayout(context) {
        var boundedScrollView: MaxHeightScrollView? = null
        var boundedScrollHost: View? = null
        var fixedCardHeightPx: Int? = null

        init {
            orientation = VERTICAL
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val scroll = boundedScrollView
            val scrollHost = boundedScrollHost
            val parentMode = MeasureSpec.getMode(heightMeasureSpec)
            val parentSize = MeasureSpec.getSize(heightMeasureSpec)
            val effectiveCardMax = if (parentMode == MeasureSpec.AT_MOST || parentMode == MeasureSpec.EXACTLY) {
                minOf(maxCardHeightPx, parentSize)
            } else {
                maxCardHeightPx
            }.coerceAtLeast(0)
            val targetFixedHeight = fixedCardHeightPx?.let { minOf(it, effectiveCardMax).coerceAtLeast(0) }
            val measureCeiling = targetFixedHeight ?: effectiveCardMax

            if (scroll != null && scrollHost != null && scrollHost.visibility != View.GONE) {
                val widthSize = MeasureSpec.getSize(widthMeasureSpec)
                val widthMode = MeasureSpec.getMode(widthMeasureSpec)
                val innerWidthSpec = MeasureSpec.makeMeasureSpec(
                    (widthSize - paddingLeft - paddingRight).coerceAtLeast(0),
                    widthMode,
                )
                val chromeHeightSpec = MeasureSpec.makeMeasureSpec(measureCeiling, MeasureSpec.AT_MOST)
                var usedChrome = paddingTop + paddingBottom
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    if (child.visibility == View.GONE) continue
                    val lp = child.layoutParams as MarginLayoutParams
                    if (child === scrollHost) {
                        usedChrome += lp.topMargin + lp.bottomMargin
                        continue
                    }
                    val childWSpec = getChildMeasureSpec(
                        innerWidthSpec,
                        lp.leftMargin + lp.rightMargin,
                        lp.width,
                    )
                    val childHSpec = getChildMeasureSpec(
                        chromeHeightSpec,
                        lp.topMargin + lp.bottomMargin,
                        lp.height,
                    )
                    child.measure(childWSpec, childHSpec)
                    usedChrome += child.measuredHeight + lp.topMargin + lp.bottomMargin
                }
                val remaining = (measureCeiling - usedChrome).coerceAtLeast(0)
                scroll.maxHeightPx = if (targetFixedHeight != null) remaining else minOf(maxScrollHeightPx, remaining)
            }

            val cardHeightSpec = if (targetFixedHeight != null) {
                MeasureSpec.makeMeasureSpec(targetFixedHeight, MeasureSpec.EXACTLY)
            } else {
                MeasureSpec.makeMeasureSpec(effectiveCardMax, MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, cardHeightSpec)
        }
    }

    private class MaxHeightScrollView(
        context: Context,
        var maxHeightPx: Int,
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val parentMode = MeasureSpec.getMode(heightMeasureSpec)
            val parentSize = MeasureSpec.getSize(heightMeasureSpec)
            val effectiveMax = if (parentMode == MeasureSpec.AT_MOST || parentMode == MeasureSpec.EXACTLY) {
                minOf(maxHeightPx, parentSize)
            } else {
                maxHeightPx
            }
            val capped = MeasureSpec.makeMeasureSpec(effectiveMax.coerceAtLeast(0), MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    companion object {
        private const val TAG = "AgentChoiceOverlay"
        private const val OVERLAY_SOLID_BG = Color.BLACK
        private val OVERLAY_BUTTON_BG_SELECTED = Color.rgb(46, 46, 52)
        private val OVERLAY_INPUT_BG = Color.rgb(24, 24, 26)
        private val OVERLAY_INPUT_BG_FOCUSED = Color.rgb(36, 36, 40)
    }
}
