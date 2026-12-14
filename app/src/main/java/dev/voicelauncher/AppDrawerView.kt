package dev.voicelauncher

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.icu.text.Transliterator
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.SpanWatcher
import android.text.Spannable
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class AppDrawerView(
    context: Context,
    private val scope: CoroutineScope,
    private val isPinned: (String) -> Boolean,
    private val onAppSelected: (LaunchableApp) -> Unit,
    private val onAppLongPressed: (LaunchableApp, Float, Float) -> Unit,
    private val onLauncherSettingsSelected: () -> Unit,
    private val onDismiss: () -> Unit,
    private val buildSearchReadings: (Collection<String>) -> Map<String, List<String>> = { emptyMap() },
) : FrameLayout(context) {

    private sealed class DrawerItem {
        data object LauncherSettings : DrawerItem()
        data class App(val app: LaunchableApp) : DrawerItem()
    }

    private data class LatinKeys(
        val label: String,
        val aliases: List<String>,
    )

    private data class SearchReadings(
        val normalized: List<String>,
        val folded: List<String>,
        val latin: List<String>,
    )

    private class SearchableApp(
        val app: LaunchableApp,
        val labelLower: String,
        val labelWords: List<String>,
        val foldedLabel: String,
        val foldedAliases: List<String>,
        val packageLower: String,
        @Volatile var latinKeys: LatinKeys? = null,
        @Volatile var searchReadings: SearchReadings? = null,
    )

    private val density = context.resources.displayMetrics.density
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val pm = context.packageManager
    private val iconCache = ConcurrentHashMap<String, Drawable>()
    private val focusSink: View
    private val searchHeaderContainer: FrameLayout
    private val searchBarBox: LinearLayout
    private val searchBarBg: GradientDrawable
    private val searchInput: EditText
    private val clearButton: ImageView
    private val listView: ListView
    private val emptyView: TextView
    private val adapter = AppListAdapter()

    private var sourceApps: List<LaunchableApp> = emptyList()
    private var allEntries: List<SearchableApp> = emptyList()
    private var drawerItems: List<DrawerItem> = listOf(DrawerItem.LauncherSettings)
    private val settingsTitle: String = context.getString(R.string.launcher_settings_title)
    private val settingsTitleLower: String = settingsTitle.lowercase(Locale.ROOT)
    private val settingsTitleNorm: String = AppCatalog.normalize(settingsTitle)
    private val settingsTitleWords: List<String> = extractLabelWords(settingsTitle)
    private val settingsTitleFolded: String = foldDiacritics(settingsTitleNorm)
    private val settingsTitleLatin: String by lazy { toAsciiLatin(settingsTitle) }
    @Volatile
    private var settingsSearchReadings: SearchReadings? = null
    private var currentQuery: String = ""
    private var suppressingQueryCallback = false
    private var latinIndexJob: Job? = null
    private var pendingAutoLaunchRunnable: Runnable? = null
    private var hadComposingText = false
    private var composingClearedAtMs = 0L
    private var lastDeletionAtMs = 0L
    private var isImeVisible = false
    private var lastImeDismissedAtMs = 0L

    private val composingSpanWatcher = object : SpanWatcher {
        override fun onSpanAdded(text: Spannable?, what: Any?, start: Int, end: Int) {
            if (text == null || what === this) return
            if (hasComposingText(text)) {
                hadComposingText = true
                composingClearedAtMs = 0L
                cancelPendingAutoLaunch()
            }
        }

        override fun onSpanRemoved(text: Spannable?, what: Any?, ostart: Int, oend: Int) {
            if (text == null || what === this) return
            val nowComposing = hasComposingText(text)
            if (hadComposingText && !nowComposing) {
                hadComposingText = false
                composingClearedAtMs = SystemClock.uptimeMillis()
                onComposingFinished(text)
            }
        }

        override fun onSpanChanged(
            text: Spannable?,
            what: Any?,
            ostart: Int,
            oend: Int,
            nstart: Int,
            nend: Int,
        ) {
            if (text == null || what === this) return
            val nowComposing = hasComposingText(text)
            if (nowComposing) {
                hadComposingText = true
                composingClearedAtMs = 0L
                cancelPendingAutoLaunch()
            } else if (hadComposingText) {
                hadComposingText = false
                composingClearedAtMs = SystemClock.uptimeMillis()
                onComposingFinished(text)
            }
        }
    }

    private var statusBarTopInsetPx = 0
    private var bottomContentInsetPx = 0
    private var imeRequestGeneration = 0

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
        isFocusable = false
        clipChildren = false
        clipToPadding = false

        focusSink = View(context).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            defaultFocusHighlightEnabled = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val searchIconSize = (20 * density).toInt()
        val searchIconView = ImageView(context).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(Color.argb(145, 255, 255, 255))
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        searchBarBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18f * density
            setColor(SEARCH_BAR_BG_IDLE)
        }

        clearButton = ImageView(context).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(Color.argb(175, 255, 255, 255))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = context.getString(R.string.drawer_search_clear_desc)
            visibility = GONE
            background = createRoundedRipple(16f * density)
            setPadding(
                (6 * density).toInt(),
                (6 * density).toInt(),
                (6 * density).toInt(),
                (6 * density).toInt(),
            )
            setOnClickListener {
                cancelPendingAutoLaunch()
                if (searchInput.text?.isNotEmpty() == true) {
                    searchInput.setText("")
                }
                focusSearchInputAndShowIme()
            }
        }

        searchInput = EditText(context).apply {
            hint = context.getString(R.string.drawer_search_hint)
            setHintTextColor(Color.argb(120, 255, 255, 255))
            setTextColor(Color.WHITE)
            highlightColor = Color.argb(72, 255, 255, 255)
            textSize = 16f
            isSingleLine = true
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_FILTER or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            background = null
            includeFontPadding = false
            typeface = AppFontManager.regular(context)
            isFocusable = false
            isFocusableInTouchMode = false
            setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                textCursorDrawable = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setSize((2 * density).toInt().coerceAtLeast(2), (20 * density).toInt())
                    cornerRadius = 1f * density
                    setColor(Color.WHITE)
                }
            }
            setOnFocusChangeListener { _, hasFocus ->
                searchBarBg.setColor(if (hasFocus) SEARCH_BAR_BG_FOCUSED else SEARCH_BAR_BG_IDLE)
            }
            setEditableFactory(object : Editable.Factory() {
                override fun newEditable(source: CharSequence?): Editable {
                    return super.newEditable(source).also { editable ->
                        editable.setSpan(
                            composingSpanWatcher,
                            0,
                            editable.length,
                            Spanned.SPAN_INCLUSIVE_INCLUSIVE,
                        )
                    }
                }
            })
            setText("")
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val query = s?.toString().orEmpty()
                    clearButton.visibility = if (query.isEmpty()) GONE else VISIBLE
                    if (!suppressingQueryCallback) {
                        val now = SystemClock.uptimeMillis()
                        val previousQuery = currentQuery
                        val wasComposing = hadComposingText
                        val isDeletion = (count == 0 && before > 0) ||
                            (query.length < previousQuery.length && previousQuery.startsWith(query))
                        if (isDeletion) {
                            lastDeletionAtMs = now
                        }
                        val trimmedChanged = query.trim() != previousQuery.trim()
                        val composingNow = hasComposingText(s)
                        val justCommitted = !composingNow &&
                            (wasComposing || now - composingClearedAtMs < COMMIT_BATCH_WINDOW_MS)
                        composingClearedAtMs = 0L
                        hadComposingText = composingNow
                        applyFilter(
                            rawQuery = query,
                            scrollToTop = true,
                            allowAutoLaunch = (trimmedChanged || justCommitted) && !isDeletion && !composingNow,
                        )
                    }
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            setOnEditorActionListener { _, actionId, event ->
                val isSearchOrEnter = actionId == EditorInfo.IME_ACTION_SEARCH ||
                    actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_DONE ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (!isSearchOrEnter) return@setOnEditorActionListener false
                cancelPendingAutoLaunch()
                if (currentQuery.isNotBlank()) {
                    when (val top = drawerItems.firstOrNull()) {
                        is DrawerItem.App -> {
                            onAppSelected(top.app)
                            return@setOnEditorActionListener true
                        }
                        DrawerItem.LauncherSettings -> {
                            hideIme()
                            onLauncherSettingsSelected()
                            return@setOnEditorActionListener true
                        }
                        null -> Unit
                    }
                }
                hideIme()
                true
            }
        }

        searchBarBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = searchBarBg
            minimumHeight = (48 * density).toInt()
            setPadding(
                (16 * density).toInt(),
                0,
                (10 * density).toInt(),
                0,
            )
            addView(
                searchIconView,
                LinearLayout.LayoutParams(searchIconSize, searchIconSize).apply {
                    marginEnd = (12 * density).toInt()
                },
            )
            addView(
                searchInput,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                clearButton,
                LinearLayout.LayoutParams((34 * density).toInt(), (34 * density).toInt()).apply {
                    marginStart = (6 * density).toInt()
                },
            )
            setOnClickListener {
                focusSearchInputAndShowIme()
            }
        }

        searchHeaderContainer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            addView(
                searchBarBox,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }

        listView = ListView(context).apply {
            divider = null
            dividerHeight = 0
            clipChildren = false
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            isHapticFeedbackEnabled = false
            selector = createRoundedRipple(16f * density)
            adapter = this@AppDrawerView.adapter
            setOnItemClickListener { _, _, position, _ ->
                cancelPendingAutoLaunch()
                when (val item = drawerItems.getOrNull(position)) {
                    is DrawerItem.App -> onAppSelected(item.app)
                    DrawerItem.LauncherSettings -> {
                        hideIme()
                        onLauncherSettingsSelected()
                    }
                    null -> Unit
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                cancelPendingAutoLaunch()
                val app = (drawerItems.getOrNull(position) as? DrawerItem.App)?.app
                    ?: return@setOnItemLongClickListener false
                dismissSearchFocusAndIme()
                onAppLongPressed(app, lastTouchRawX, lastTouchRawY)
                true
            }
            var listDragStartY = 0f
            var dismissedOnCurrentDrag = false
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        listDragStartY = event.rawY
                        dismissedOnCurrentDrag = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!dismissedOnCurrentDrag && abs(event.rawY - listDragStartY) > touchSlopPx) {
                            dismissedOnCurrentDrag = true
                            dismissSearchFocusAndIme()
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dismissedOnCurrentDrag = false
                    }
                }
                false
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) {
                        dismissSearchFocusAndIme()
                    }
                }

                override fun onScroll(
                    view: AbsListView?,
                    firstVisibleItem: Int,
                    visibleItemCount: Int,
                    totalItemCount: Int,
                ) {}
            })
        }

        emptyView = TextView(context).apply {
            text = context.getString(R.string.drawer_search_empty)
            setTextColor(Color.argb(120, 255, 255, 255))
            textSize = 15f
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = AppFontManager.regular(context)
            visibility = GONE
        }

        val listContainer = FrameLayout(context).apply {
            addView(
                listView,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
            )
            addView(
                emptyView,
                LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                ).apply {
                    topMargin = (40 * density).toInt()
                },
            )
        }

        val rootColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(
                searchHeaderContainer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                listContainer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                ),
            )
        }

        addView(
            rootColumn,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(
            focusSink,
            LayoutParams(0, 0),
        )

        applyLayoutInsets()
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val topBars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val bottomBarsAndIme = insets.getInsets(
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.navigationBars(),
            )
            val imeVisibleNow = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (isImeVisible && !imeVisibleNow) {
                lastImeDismissedAtMs = SystemClock.uptimeMillis()
                cancelPendingAutoLaunch()
            } else if (!isImeVisible && imeVisibleNow) {
                lastImeDismissedAtMs = 0L
            }
            isImeVisible = imeVisibleNow
            if (statusBarTopInsetPx != topBars.top || bottomContentInsetPx != bottomBarsAndIme.bottom) {
                statusBarTopInsetPx = topBars.top
                bottomContentInsetPx = bottomBarsAndIme.bottom
                applyLayoutInsets()
            }
            insets
        }
    }

    private fun applyLayoutInsets() {
        val topPad = maxOf(statusBarTopInsetPx + (12 * density).toInt(), (52 * density).toInt())
        searchHeaderContainer.setPadding(
            (16 * density).toInt(),
            topPad,
            (16 * density).toInt(),
            (14 * density).toInt(),
        )
        val bottomPad = maxOf(bottomContentInsetPx + (24 * density).toInt(), (48 * density).toInt())
        listView.setPadding(
            (12 * density).toInt(),
            (4 * density).toInt(),
            (12 * density).toInt(),
            bottomPad,
        )
    }

    private fun createRoundedRipple(cornerRadiusPx: Float): RippleDrawable {
        val highlight = TypedValue().let { tv ->
            if (context.theme.resolveAttribute(android.R.attr.colorControlHighlight, tv, true)) {
                if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
            } else {
                Color.argb(48, 255, 255, 255)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(highlight), null, mask)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelPendingAutoLaunch()
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
            lastTouchRawX = ev.rawX
            lastTouchRawY = ev.rawY
        }
        handlePullDownToClose(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun handlePullDownToClose(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullDownStartX = event.rawX
                pullDownStartY = event.rawY
                trackingPullDown = !listView.canScrollVertically(-1)
            }
            MotionEvent.ACTION_MOVE -> {
                if (trackingPullDown && listView.canScrollVertically(-1)) {
                    trackingPullDown = false
                }
            }
            MotionEvent.ACTION_UP -> {
                if (trackingPullDown && !listView.canScrollVertically(-1)) {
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
        if (apps === sourceApps || (apps.size == sourceApps.size && apps == sourceApps)) {
            return
        }
        sourceApps = apps
        val collator = Collator.getInstance()
        val sorted = apps.sortedWith { a, b -> collator.compare(a.label, b.label) }
        val entries = sorted.map { app ->
            SearchableApp(
                app = app,
                labelLower = app.label.lowercase(Locale.ROOT),
                labelWords = extractLabelWords(app.label),
                foldedLabel = foldDiacritics(app.normalizedLabel),
                foldedAliases = app.normalizedAliases
                    .map { foldDiacritics(it) }
                    .filter { it.isNotEmpty() },
                packageLower = app.packageName.lowercase(Locale.ROOT),
            )
        }
        allEntries = entries
        latinIndexJob?.cancel()
        latinIndexJob = scope.launch(Dispatchers.Default) {
            val textsToRead = LinkedHashSet<String>(entries.size * 2 + 1)
            textsToRead.add(settingsTitle)
            for (entry in entries) {
                textsToRead.add(entry.app.label)
                textsToRead.addAll(entry.app.aliases)
            }
            val readingMap = runCatching { buildSearchReadings(textsToRead) }.getOrDefault(emptyMap())
            var anyReadingsAttached = false
            if (readingMap.isNotEmpty()) {
                val settingsRaw = readingMap[settingsTitle].orEmpty()
                if (settingsRaw.isNotEmpty()) {
                    settingsSearchReadings = toSearchReadings(settingsRaw)
                    anyReadingsAttached = true
                }
                for (entry in entries) {
                    val combined = linkedSetOf<String>()
                    readingMap[entry.app.label]?.let { combined.addAll(it) }
                    for (alias in entry.app.aliases) {
                        readingMap[alias]?.let { combined.addAll(it) }
                    }
                    val builtReadings = toSearchReadings(combined)
                    if (builtReadings != null) {
                        entry.searchReadings = builtReadings
                        anyReadingsAttached = true
                    }
                }
            }
            for (entry in entries) {
                ensureLatinKeys(entry)
            }
            if (anyReadingsAttached) {
                withContext(Dispatchers.Main) {
                    if (allEntries === entries && currentQuery.isNotBlank()) {
                        applyFilter(currentQuery, scrollToTop = false, allowAutoLaunch = false)
                    }
                }
            }
        }
        applyFilter(currentQuery, scrollToTop = false)
    }

    private fun applyFilter(
        rawQuery: String,
        scrollToTop: Boolean,
        allowAutoLaunch: Boolean = false,
    ) {
        cancelPendingAutoLaunch()
        currentQuery = rawQuery
        val trimmed = rawQuery.trim()
        var qNorm = ""
        drawerItems = if (trimmed.isEmpty()) {
            buildList(allEntries.size + 1) {
                add(DrawerItem.LauncherSettings)
                for (entry in allEntries) {
                    add(DrawerItem.App(entry.app))
                }
            }
        } else {
            val qLower = trimmed.lowercase(Locale.ROOT)
            qNorm = AppCatalog.normalize(trimmed)
            val qFolded = foldDiacritics(qNorm)
            val qTokens = trimmed.split(WORD_SPLIT_REGEX)
                .map { AppCatalog.normalize(it) }
                .filter { it.isNotEmpty() }
            val qHasNonAscii = qNorm.any { it.code >= 128 }
            val qLatin = if (qHasNonAscii || qFolded.length >= 2) toAsciiLatin(trimmed) else ""

            val ranked = ArrayList<Pair<DrawerItem, Int>>(allEntries.size + 1)
            val settingsRank = matchSettingsRank(qLower, qNorm, qFolded, qTokens, qLatin)
            if (settingsRank >= 0) {
                ranked.add(DrawerItem.LauncherSettings to settingsRank)
            }
            for (entry in allEntries) {
                val rank = matchRank(entry, qLower, qNorm, qFolded, qTokens, qLatin)
                if (rank >= 0) {
                    ranked.add(DrawerItem.App(entry.app) to rank)
                }
            }
            ranked.sortBy { it.second }
            ranked.map { it.first }
        }
        emptyView.visibility = if (trimmed.isNotEmpty() && drawerItems.isEmpty()) VISIBLE else GONE
        adapter.notifyDataSetChanged()
        if (scrollToTop && drawerItems.isNotEmpty()) {
            listView.setSelection(0)
        }
        if (allowAutoLaunch && trimmed.isNotEmpty()) {
            scheduleAutoLaunchIfSingleApp(trimmed, qNorm)
        }
    }

    private fun onComposingFinished(text: Spannable) {
        if (suppressingQueryCallback) return
        if (!_isOpen || visibility != VISIBLE || !isAttachedToWindow) return
        if (!searchInput.hasFocus()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastDeletionAtMs < DELETION_COMMIT_GUARD_MS) return
        if (now - lastImeDismissedAtMs < IME_DISMISS_GUARD_MS) return
        val query = text.toString()
        val trimmed = query.trim()
        if (trimmed.isEmpty() || query != currentQuery) return
        scheduleAutoLaunchIfSingleApp(trimmed, AppCatalog.normalize(trimmed))
    }

    private fun scheduleAutoLaunchIfSingleApp(trimmedQuery: String, normalizedQuery: String) {
        cancelPendingAutoLaunch()
        if (!_isOpen || visibility != VISIBLE || !isAttachedToWindow) return
        if (hasComposingText(searchInput.text)) return
        val singleApp = (drawerItems.singleOrNull() as? DrawerItem.App)?.app ?: return
        val isSingleChar = Character.codePointCount(trimmedQuery, 0, trimmedQuery.length) <= 1
        val isExactLabelMatch = normalizedQuery.isNotEmpty() && singleApp.normalizedLabel == normalizedQuery
        val delayMs = if (isSingleChar && !isExactLabelMatch) {
            AUTO_LAUNCH_SINGLE_CHAR_DELAY_MS
        } else {
            AUTO_LAUNCH_DELAY_MS
        }
        val expectedQuery = currentQuery
        val expectedPkg = singleApp.packageName
        val runnable = Runnable {
            pendingAutoLaunchRunnable = null
            if (!_isOpen || visibility != VISIBLE || !isAttachedToWindow) return@Runnable
            if (hasComposingText(searchInput.text)) return@Runnable
            if (currentQuery != expectedQuery) return@Runnable
            val currentSingle = (drawerItems.singleOrNull() as? DrawerItem.App)?.app ?: return@Runnable
            if (currentSingle.packageName != expectedPkg) return@Runnable
            onAppSelected(currentSingle)
        }
        pendingAutoLaunchRunnable = runnable
        postDelayed(runnable, delayMs)
    }

    private fun cancelPendingAutoLaunch() {
        pendingAutoLaunchRunnable?.let { removeCallbacks(it) }
        pendingAutoLaunchRunnable = null
    }

    private fun matchSettingsRank(
        qLower: String,
        qNorm: String,
        qFolded: String,
        qTokens: List<String>,
        qLatin: String,
    ): Int {
        if (qNorm.isEmpty()) {
            return if (settingsTitleLower.contains(qLower)) 0 else -1
        }
        val readings = settingsSearchReadings
        if (settingsTitleNorm == qNorm) return 0
        if (settingsTitleNorm.startsWith(qNorm)) return 1
        if (settingsTitleWords.any { it.startsWith(qNorm) }) return 2
        if (readings?.normalized?.any { it == qNorm || it.startsWith(qNorm) } == true) return 3
        if (settingsTitleNorm.contains(qNorm)) return 4
        if (readings?.normalized?.any { it.contains(qNorm) } == true) return 5
        if (qTokens.size >= 2 && qTokens.all { tok ->
                settingsTitleNorm.contains(tok) ||
                    readings?.normalized?.any { it.contains(tok) } == true
            }
        ) {
            return 5
        }
        if (qFolded.isNotEmpty() &&
            (settingsTitleFolded.startsWith(qFolded) || readings?.folded?.any { it.startsWith(qFolded) } == true)
        ) {
            return 6
        }
        if (qLatin.isNotEmpty() &&
            (settingsTitleLatin.startsWith(qLatin) || readings?.latin?.any { it.startsWith(qLatin) } == true)
        ) {
            return 6
        }
        if (qFolded.length >= 2 &&
            (settingsTitleFolded.contains(qFolded) || readings?.folded?.any { it.contains(qFolded) } == true)
        ) {
            return 7
        }
        if (qLatin.length >= 2 &&
            (settingsTitleLatin.contains(qLatin) || readings?.latin?.any { it.contains(qLatin) } == true)
        ) {
            return 7
        }
        return -1
    }

    private fun matchRank(
        entry: SearchableApp,
        qLower: String,
        qNorm: String,
        qFolded: String,
        qTokens: List<String>,
        qLatin: String,
    ): Int {
        if (qNorm.isEmpty()) {
            return if (entry.labelLower.contains(qLower)) 0 else -1
        }
        val app = entry.app
        val readings = entry.searchReadings
        if (app.normalizedLabel == qNorm) return 0
        if (app.normalizedLabel.startsWith(qNorm)) return 1
        if (entry.labelWords.any { it.startsWith(qNorm) }) return 2
        if (app.normalizedAliases.any { it == qNorm || it.startsWith(qNorm) } ||
            readings?.normalized?.any { it == qNorm || it.startsWith(qNorm) } == true
        ) {
            return 3
        }
        if (app.normalizedLabel.contains(qNorm)) return 4
        if (app.normalizedAliases.any { it.contains(qNorm) } ||
            readings?.normalized?.any { it.contains(qNorm) } == true
        ) {
            return 5
        }
        if (qTokens.size >= 2 && qTokens.all { tok ->
                app.normalizedLabel.contains(tok) ||
                    app.normalizedAliases.any { it.contains(tok) } ||
                    readings?.normalized?.any { it.contains(tok) } == true
            }
        ) {
            return 5
        }
        if (qFolded.isNotEmpty() &&
            (entry.foldedLabel.startsWith(qFolded) ||
                entry.foldedAliases.any { it.startsWith(qFolded) } ||
                readings?.folded?.any { it.startsWith(qFolded) } == true)
        ) {
            return 6
        }
        if (qLatin.isNotEmpty()) {
            val latin = ensureLatinKeys(entry)
            if (latin.label.startsWith(qLatin) ||
                latin.aliases.any { it.startsWith(qLatin) } ||
                readings?.latin?.any { it.startsWith(qLatin) } == true
            ) {
                return 6
            }
        }
        if (qFolded.length >= 2 &&
            (entry.foldedLabel.contains(qFolded) ||
                entry.foldedAliases.any { it.contains(qFolded) } ||
                readings?.folded?.any { it.contains(qFolded) } == true)
        ) {
            return 7
        }
        if (qLatin.length >= 2) {
            val latin = ensureLatinKeys(entry)
            if (latin.label.contains(qLatin) ||
                latin.aliases.any { it.contains(qLatin) } ||
                readings?.latin?.any { it.contains(qLatin) } == true
            ) {
                return 7
            }
        }
        if (qNorm.length >= 3 && entry.packageLower.contains(qNorm)) return 8
        return -1
    }

    private fun toSearchReadings(rawReadings: Collection<String>): SearchReadings? {
        if (rawReadings.isEmpty()) return null
        val normalized = rawReadings
            .map { AppCatalog.normalize(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (normalized.isEmpty()) return null
        val folded = normalized
            .map { foldDiacritics(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        val latin = rawReadings
            .map { toAsciiLatin(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        return SearchReadings(normalized = normalized, folded = folded, latin = latin)
    }

    private fun ensureLatinKeys(entry: SearchableApp): LatinKeys {
        entry.latinKeys?.let { return it }
        val built = LatinKeys(
            label = toAsciiLatin(entry.app.label),
            aliases = entry.app.aliases
                .map { toAsciiLatin(it) }
                .filter { it.isNotEmpty() }
                .distinct(),
        )
        entry.latinKeys = built
        return built
    }

    private fun clearSearchQueryInternal(notifyList: Boolean) {
        cancelPendingAutoLaunch()
        hadComposingText = false
        composingClearedAtMs = 0L
        lastDeletionAtMs = 0L
        if (searchInput.text?.isNotEmpty() == true) {
            suppressingQueryCallback = true
            searchInput.setText("")
            suppressingQueryCallback = false
        }
        clearButton.visibility = GONE
        if (notifyList) {
            applyFilter("", scrollToTop = true)
        } else {
            currentQuery = ""
        }
    }

    private fun focusSearchInputAndShowIme() {
        if (!_isOpen || visibility != VISIBLE) return
        searchInput.isFocusable = true
        searchInput.isFocusableInTouchMode = true
        searchInput.requestFocus()
        searchInput.setSelection(searchInput.text?.length ?: 0)
        val gen = ++imeRequestGeneration
        scheduleShowIme(gen, retriesRemaining = 4)
    }

    private fun scheduleShowIme(gen: Int, retriesRemaining: Int) {
        searchInput.post {
            if (!_isOpen || imeRequestGeneration != gen || visibility != VISIBLE || !isAttachedToWindow) {
                return@post
            }
            if (!searchInput.hasFocus()) {
                searchInput.requestFocus()
            }
            searchInput.setSelection(searchInput.text?.length ?: 0)
            val imeVisible = ViewCompat.getRootWindowInsets(searchInput)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            if (imeVisible) return@post

            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val shown = imm?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT) == true
            if (!shown && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                searchInput.windowInsetsController?.show(WindowInsets.Type.ime())
            }
            if (!shown && retriesRemaining > 0) {
                searchInput.postDelayed(
                    { scheduleShowIme(gen, retriesRemaining - 1) },
                    60L,
                )
            }
        }
    }

    private fun dismissSearchFocusAndIme() {
        val hadFocus = searchInput.hasFocus()
        val imeVisible = ViewCompat.getRootWindowInsets(this)
            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (imeVisible || hadFocus) {
            hideIme()
        } else {
            imeRequestGeneration++
        }
        if (hadFocus) {
            focusSink.requestFocus()
        }
    }

    fun hideIme() {
        lastImeDismissedAtMs = SystemClock.uptimeMillis()
        composingClearedAtMs = 0L
        cancelPendingAutoLaunch()
        imeRequestGeneration++
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val token = searchInput.windowToken ?: windowToken
        val hiddenByImm = if (token != null) {
            runCatching { imm?.hideSoftInputFromWindow(token, 0) == true }.getOrDefault(false)
        } else {
            false
        }
        if (!hiddenByImm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { windowInsetsController?.hide(WindowInsets.Type.ime()) }
        }
    }

    fun refreshPins() {
        adapter.notifyDataSetChanged()
    }

    fun refreshFonts() {
        val reg = AppFontManager.regular(context)
        searchInput.includeFontPadding = false
        searchInput.typeface = reg
        emptyView.includeFontPadding = false
        emptyView.typeface = reg
        adapter.notifyDataSetChanged()
    }

    fun getCachedIcon(pkg: String): Drawable? = iconCache[pkg]

    fun putCachedIcon(pkg: String, icon: Drawable) {
        iconCache[pkg] = icon
    }

    fun open() {
        if (_isOpen) return
        _isOpen = true
        lastImeDismissedAtMs = 0L
        clearSearchQueryInternal(notifyList = true)
        listView.setSelection(0)
        animate().withEndAction(null)
        animate().cancel()
        val startOffset = (height.takeIf { it > 0 }?.toFloat() ?: (280f * density)) * 0.25f
        translationY = startOffset
        alpha = 0f
        visibility = VISIBLE
        ViewCompat.requestApplyInsets(this)
        animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        focusSearchInputAndShowIme()
    }

    override fun onDetachedFromWindow() {
        cancelPendingAutoLaunch()
        super.onDetachedFromWindow()
    }

    fun close(immediate: Boolean = false) {
        if (!_isOpen && visibility != VISIBLE) return
        _isOpen = false
        cancelPendingAutoLaunch()
        hideIme()
        searchInput.clearFocus()
        searchInput.isFocusable = false
        searchInput.isFocusableInTouchMode = false
        animate().withEndAction(null)
        animate().cancel()
        if (immediate) {
            clearSearchQueryInternal(notifyList = true)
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
                if (_isOpen) return@withEndAction
                clearSearchQueryInternal(notifyList = true)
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

    private class SettingsRowHolder(
        val labelView: TextView,
    )

    private inner class AppListAdapter : BaseAdapter() {
        override fun getCount(): Int = drawerItems.size
        override fun getItem(position: Int): DrawerItem = drawerItems[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int =
            when (drawerItems[position]) {
                DrawerItem.LauncherSettings -> VIEW_TYPE_SETTINGS
                is DrawerItem.App -> VIEW_TYPE_APP
            }

        override fun areAllItemsEnabled(): Boolean = false

        override fun isEnabled(position: Int): Boolean =
            drawerItems.getOrNull(position) is DrawerItem.App

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            when (val item = drawerItems[position]) {
                DrawerItem.LauncherSettings -> {
                    val wrapper: FrameLayout
                    val holder: SettingsRowHolder
                    if (convertView == null) {
                        val iconSize = (20 * density).toInt()
                        val iconView = ImageView(context).apply {
                            setImageResource(R.drawable.ic_settings)
                            setColorFilter(Color.argb(185, 255, 255, 255))
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                        val labelView = TextView(context).apply {
                            text = settingsTitle
                            setTextColor(Color.argb(235, 255, 255, 255))
                            textSize = 15.5f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            includeFontPadding = false
                        }
                        val chevronView = ImageView(context).apply {
                            setImageResource(R.drawable.ic_chevron_right)
                            setColorFilter(Color.argb(120, 255, 255, 255))
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                        val pill = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            minimumHeight = (48 * density).toInt()
                            background = createRoundedRipple(16f * density)
                            setPadding(
                                (12 * density).toInt(),
                                (12 * density).toInt(),
                                (12 * density).toInt(),
                                (12 * density).toInt(),
                            )
                            addView(
                                iconView,
                                LinearLayout.LayoutParams(iconSize, iconSize).apply {
                                    marginEnd = (12 * density).toInt()
                                },
                            )
                            addView(
                                labelView,
                                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    marginEnd = (8 * density).toInt()
                                },
                            )
                            addView(
                                chevronView,
                                LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt()),
                            )
                            setOnClickListener {
                                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                                hideIme()
                                onLauncherSettingsSelected()
                            }
                        }
                        wrapper = FrameLayout(context).apply {
                            clipChildren = false
                            clipToPadding = false
                            addView(
                                pill,
                                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
                            )
                        }
                        holder = SettingsRowHolder(labelView)
                        wrapper.tag = holder
                    } else {
                        wrapper = convertView as FrameLayout
                        holder = wrapper.tag as SettingsRowHolder
                    }
                    holder.labelView.includeFontPadding = false
                    holder.labelView.typeface = AppFontManager.regular(context)
                    val hasMoreItemsAfter = position < drawerItems.lastIndex
                    val bottomGap = if (hasMoreItemsAfter) (12 * density).toInt() else (4 * density).toInt()
                    wrapper.setPadding(0, 0, 0, bottomGap)
                    return wrapper
                }
                is DrawerItem.App -> {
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
                                (12 * density).toInt(),
                                (11 * density).toInt(),
                                (12 * density).toInt(),
                                (11 * density).toInt(),
                            )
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

                    val app = item.app
                    holder.boundPkg = app.packageName
                    holder.labelView.text = app.label
                    holder.labelView.includeFontPadding = false
                    holder.labelView.typeface = AppFontManager.regular(context)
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
    }

    companion object {
        private const val VIEW_TYPE_SETTINGS = 0
        private const val VIEW_TYPE_APP = 1
        private const val AUTO_LAUNCH_DELAY_MS = 160L
        private const val AUTO_LAUNCH_SINGLE_CHAR_DELAY_MS = 350L
        private const val COMMIT_BATCH_WINDOW_MS = 50L
        private const val DELETION_COMMIT_GUARD_MS = 80L
        private const val IME_DISMISS_GUARD_MS = 500L

        private fun hasComposingText(text: CharSequence?): Boolean {
            val spanned = text as? Spanned ?: return false
            if (spanned is Spannable) {
                val start = BaseInputConnection.getComposingSpanStart(spanned)
                val end = BaseInputConnection.getComposingSpanEnd(spanned)
                if (start >= 0 && end > start) return true
            }
            val spans = spanned.getSpans(0, spanned.length, Any::class.java)
            for (span in spans) {
                if ((spanned.getSpanFlags(span) and Spanned.SPAN_COMPOSING) != 0) {
                    val start = spanned.getSpanStart(span)
                    val end = spanned.getSpanEnd(span)
                    if (start >= 0 && end > start) return true
                }
            }
            return false
        }
        private val SEARCH_BAR_BG_IDLE = Color.rgb(34, 38, 46)
        private val SEARCH_BAR_BG_FOCUSED = Color.rgb(44, 49, 60)
        private val WORD_SPLIT_REGEX = Regex("[\\s\\p{Punct}・：:　]+")
        private val CAMEL_SPLIT_REGEX = Regex("([\\p{Ll}0-9])([\\p{Lu}])")
        private val COMBINING_MARKS_REGEX = Regex("\\p{M}+")

        private val icuTransliteratorLocal = ThreadLocal<Transliterator?>()

        private fun getIcuTransliterator(): Transliterator? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            val cached = icuTransliteratorLocal.get()
            if (cached != null) return cached
            val created = runCatching {
                Transliterator.getInstance("Any-Latin; Latin-ASCII")
            }.getOrNull()
            if (created != null) {
                icuTransliteratorLocal.set(created)
            }
            return created
        }

        private fun foldDiacritics(text: String): String {
            if (text.isEmpty()) return ""
            val nfkd = Normalizer.normalize(text, Normalizer.Form.NFKD)
            return COMBINING_MARKS_REGEX.replace(nfkd, "")
        }

        private fun toAsciiLatin(text: String): String {
            if (text.isEmpty()) return ""
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                getIcuTransliterator()?.transliterate(text) ?: foldDiacritics(text)
            } else {
                foldDiacritics(text)
            }
            return raw.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
        }

        private fun extractLabelWords(label: String): List<String> {
            val spaced = CAMEL_SPLIT_REGEX.replace(label, "$1 $2")
            return spaced.split(WORD_SPLIT_REGEX)
                .map { AppCatalog.normalize(it) }
                .filter { it.isNotEmpty() }
                .distinct()
        }
    }
}
