package dev.voicelauncher

import android.Manifest
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import dev.voicelauncher.agent.AgentModelConfig
import dev.voicelauncher.agent.ScreenAgentAccessibilityService
import dev.voicelauncher.agent.ScreenAgentController
import dev.voicelauncher.lang.LanguageProfile
import dev.voicelauncher.lang.LanguageProfileRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private lateinit var statusView: TextView
    private lateinit var voiceWaveView: VoiceWaveView
    private lateinit var micButtonView: View
    private lateinit var fontSwitchView: TextView
    private lateinit var modelSwitchView: TextView
    private lateinit var topBarContainer: LinearLayout
    private lateinit var pinnedContainer: LinearLayout
    private lateinit var appDrawerView: AppDrawerView
    private lateinit var pickerContainer: LinearLayout
    private lateinit var languageProfile: LanguageProfile
    private lateinit var speechRecognizer: LocalSpeechRecognizer
    private lateinit var appMatcher: AppMatcher
    private lateinit var monochromeIconRenderer: MonochromeIconRenderer
    private lateinit var screenAgentController: ScreenAgentController
    private var modelDropdownPopup: PopupWindow? = null
    private var fontDropdownPopup: PopupWindow? = null
    private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var agentJob: Job? = null

    @Volatile
    private var installedApps: List<LaunchableApp> = emptyList()
    @Volatile
    private var lastAppSignature: Set<String> = emptySet()
    @Volatile
    private var appsDirty = false
    private var modelsReady = false

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            appsDirty = true
            if (::monochromeIconRenderer.isInitialized) {
                monochromeIconRenderer.clearCache()
            }
        }
    }
    private var isPreparing = false
    private var duckFocusRequest: AudioFocusRequest? = null
    private var listeningJob: Job? = null
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeOpenedDrawer = false
    private val agentPttHeld = AtomicBoolean(false)
    private var agentPttActive = false
    private var agentPttPointerId = MotionEvent.INVALID_POINTER_ID
    private var micTouchPointerId = MotionEvent.INVALID_POINTER_ID
    private var isTouchDown = false
    private var suppressSwipeUntilDown = false

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                prepareAndListen()
            } else {
                updateStatus("Mic permission denied")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density

        statusView = TextView(this).apply {
            setTextColor(Color.DKGRAY)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 96)
        }

        voiceWaveView = VoiceWaveView(this).apply {
            visibility = View.GONE
            contentDescription = "Stop voice input"
            setOnClickListener {
                stopListening()
            }
        }

        val btnSizePx = (56 * density).toInt()
        micButtonView = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(170, 255, 255, 255))
            }
            contentDescription = "Start voice input"
            visibility = View.GONE
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        micTouchPointerId = event.getPointerId(0)
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        if (micTouchPointerId == MotionEvent.INVALID_POINTER_ID) {
                            micTouchPointerId = event.getPointerId(event.actionIndex)
                        }
                    }
                    MotionEvent.ACTION_POINTER_UP -> {
                        if (event.getPointerId(event.actionIndex) == micTouchPointerId) {
                            micTouchPointerId = MotionEvent.INVALID_POINTER_ID
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        micTouchPointerId = MotionEvent.INVALID_POINTER_ID
                    }
                }
                false
            }
            setOnClickListener {
                if (modelsReady && !appDrawerView.isOpen && pickerContainer.visibility != View.VISIBLE) {
                    startListening()
                }
            }
            setOnLongClickListener {
                if (modelsReady && !appDrawerView.isOpen && pickerContainer.visibility != View.VISIBLE && isTouchDown) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    startAgentPushToTalk(micTouchPointerId)
                    true
                } else {
                    false
                }
            }
        }

        fontSwitchView = TextView(this).apply {
            text = "Aa"
            textSize = 12f
            setTextColor(Color.argb(225, 255, 255, 255))
            contentDescription = getString(R.string.font_switcher_desc)
            setPadding(
                (12 * density).toInt(),
                (7 * density).toInt(),
                (12 * density).toInt(),
                (7 * density).toInt(),
            )
            background = createRoundedRipple(18f * density, fillColor = null)
            setOnClickListener {
                showFontDropdown()
            }
        }

        modelSwitchView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.argb(225, 255, 255, 255))
            contentDescription = "モデルを選択"
            setPadding(
                (14 * density).toInt(),
                (7 * density).toInt(),
                (12 * density).toInt(),
                (7 * density).toInt(),
            )
            background = createRoundedRipple(18f * density, fillColor = null)
            setOnClickListener {
                showModelDropdown()
            }
            setOnLongClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                showModelConfigDialog(existing = screenAgentController.getSelectedModel())
                true
            }
        }

        topBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(
                fontSwitchView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = (10 * density).toInt()
                },
            )
            addView(
                modelSwitchView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        pinnedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding((28 * density).toInt(), 0, (28 * density).toInt(), 0)
        }

        pickerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            setPadding(
                (24 * density).toInt(),
                (20 * density).toInt(),
                (24 * density).toInt(),
                (20 * density).toInt(),
            )
        }

        languageProfile = LanguageProfileRegistry.resolve(this)

        appDrawerView = AppDrawerView(
            context = this,
            scope = lifecycleScope,
            isPinned = { pkg -> isAppPinned(pkg) },
            onAppSelected = { app ->
                appDrawerView.close(immediate = true)
                launchApp(app.packageName)
            },
            onAppLongPressed = { app, rx, ry ->
                showPinMenu(app, rx, ry)
            },
            onLauncherSettingsSelected = {
                openLauncherSettings()
            },
            onDismiss = {
                closeAppDrawer()
            },
            buildSearchReadings = { texts -> languageProfile.buildSearchReadings(texts) },
        )

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                pinnedContainer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL,
                ).apply {
                    topMargin = (56 * density).toInt()
                    bottomMargin = (140 * density).toInt()
                },
            )
            addView(
                pickerContainer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
            addView(
                voiceWaveView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                ).apply {
                    bottomMargin = (64 * density).toInt()
                },
            )
            addView(
                micButtonView,
                FrameLayout.LayoutParams(
                    btnSizePx,
                    btnSizePx,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                ).apply {
                    bottomMargin = (70 * density).toInt()
                },
            )
            addView(
                statusView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ),
            )
            addView(
                topBarContainer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    topMargin = (52 * density).toInt()
                    marginEnd = (18 * density).toInt()
                },
            )
            addView(
                appDrawerView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        setContentView(root)
        applyGlobalFonts()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        appDrawerView.isOpen -> closeAppDrawer()
                        pickerContainer.visibility == View.VISIBLE -> {
                            hideCandidatePicker()
                            updateMicIdleButtonVisibility()
                        }
                    }
                }
            },
        )

        speechRecognizer = LocalSpeechRecognizer(this)
        speechRecognizer.language = languageProfile.recognizerLanguage
        appMatcher = AppMatcher(this, languageProfile)
        screenAgentController = ScreenAgentController(this, appMatcher) { installedApps }
        refreshModelSwitchLabel()
        monochromeIconRenderer = MonochromeIconRenderer(this)
        installedApps = AppCatalog.load(this, appMatcher.getLearnedAliases(), languageProfile.catalogLocales)
        appDrawerView.setApps(installedApps)
        renderPinnedApps()

        val pkgFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(this, packageChangeReceiver, pkgFilter, ContextCompat.RECEIVER_NOT_EXPORTED)

        ensurePermissionAndPrepare()
        handleDebugAgentIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDebugAgentIntent(intent)
    }

    private fun handleDebugAgentIntent(intent: Intent?) {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_DEBUG_STOP, false)) {
            screenAgentController.cancelActive()
            agentJob?.cancel()
            ScreenAgentAccessibilityService.instance?.hideAgentOverlay()
            return
        }
        val debugResult = intent.getStringExtra(EXTRA_DEBUG_RESULT)?.trim().orEmpty()
        if (debugResult.isNotEmpty()) {
            intent.removeExtra(EXTRA_DEBUG_RESULT)
            val a11y = ScreenAgentAccessibilityService.instance
            a11y?.hideAgentOverlay(dismissBottomOverlay = false)
            a11y?.showAgentResult(debugResult.replace("\\n", "\n"))
            return
        }
        val debugChoiceQuestion = intent.getStringExtra(EXTRA_DEBUG_CHOICE_QUESTION)?.trim().orEmpty()
        if (debugChoiceQuestion.isNotEmpty()) {
            val rawOptions = intent.getStringExtra(EXTRA_DEBUG_CHOICE_OPTIONS).orEmpty()
            intent.removeExtra(EXTRA_DEBUG_CHOICE_QUESTION)
            intent.removeExtra(EXTRA_DEBUG_CHOICE_OPTIONS)
            val a11y = ScreenAgentAccessibilityService.instance
            val qParts = debugChoiceQuestion.split(";;").map { it.trim() }.filter { it.isNotEmpty() }
            val optGroups = rawOptions.split(";;")
            val parsedQuestions = qParts.mapIndexedNotNull { idx, qText ->
                val opts = optGroups.getOrNull(idx)
                    ?.split('|')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()
                if (opts.size >= 2) dev.voicelauncher.agent.UserChoiceQuestion(qText, opts) else null
            }
            if (parsedQuestions.isNotEmpty()) {
                val initStatus = if (parsedQuestions.size > 1) {
                    "Claude Haiku 5.5 · 選択待ち 1/${parsedQuestions.size}: ${parsedQuestions.first().question.take(14)}"
                } else {
                    "Claude Haiku 5.5 · 選択待ち"
                }
                a11y?.showAgentOverlay(initStatus) { a11y.hideAgentOverlay() }
                a11y?.setOverlayWaitingForUser(true)
                a11y?.showUserChoices(
                    questions = parsedQuestions,
                    onStepChanged = { stepIdx, current ->
                        if (parsedQuestions.size > 1) {
                            a11y.updateAgentOverlay(
                                "Claude Haiku 5.5 · 選択待ち ${stepIdx + 1}/${parsedQuestions.size}: ${current.question.take(14)}",
                            )
                        }
                    },
                ) { res ->
                    if (res is dev.voicelauncher.agent.UserChoiceResult.Selected ||
                        res is dev.voicelauncher.agent.UserChoiceResult.SelectedBatch
                    ) {
                        a11y.setOverlayWaitingForUser(false)
                        a11y.hideAgentOverlay()
                    } else {
                        a11y.hideAgentOverlay()
                    }
                }
            } else {
                a11y?.showAgentOverlay(debugChoiceQuestion) { a11y.hideAgentOverlay() }
                a11y?.setOverlayWaitingForUser(false)
            }
            return
        }
        val prompt = intent.getStringExtra(EXTRA_DEBUG_PROMPT)?.trim().orEmpty()
        if (prompt.isEmpty()) return
        val modelId = intent.getStringExtra(EXTRA_DEBUG_MODEL)?.trim().orEmpty()
        // Consume debug extras so configuration changes (e.g. screen rotation) never re-trigger the same run.
        intent.removeExtra(EXTRA_DEBUG_PROMPT)
        intent.removeExtra(EXTRA_DEBUG_MODEL)
        if (modelId.isNotEmpty()) {
            screenAgentController.selectModelByQuery(modelId)
            refreshModelSwitchLabel()
        }
        Log.i(TAG, "Debug E2E intent received: prompt='$prompt' model='${screenAgentController.getSelectedModel()?.modelId ?: "none"}'")
        runScreenAgent(prompt)
    }

    private fun getPinnedPackages(): List<String> {
        val raw = getSharedPreferences(PREFS_PINNED, MODE_PRIVATE)
            .getString(KEY_PINNED, "")
            .orEmpty()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun savePinnedPackages(packages: List<String>) {
        getSharedPreferences(PREFS_PINNED, MODE_PRIVATE)
            .edit()
            .putString(KEY_PINNED, packages.distinct().joinToString("\n"))
            .apply()
    }

    private fun isAppPinned(packageName: String): Boolean =
        packageName in getPinnedPackages()

    private fun togglePinApp(packageName: String) {
        val current = getPinnedPackages().toMutableList()
        if (packageName in current) {
            current.remove(packageName)
        } else {
            current.add(packageName)
        }
        savePinnedPackages(current)
        appDrawerView.refreshPins()
        renderPinnedApps()
    }

    private fun playHeavyThudHaptic() {
        AppHaptics.playHeavyThud(this)
    }

    private fun showPinMenu(app: LaunchableApp, touchRawX: Float, touchRawY: Float) {
        playHeavyThudHaptic()
        val density = resources.displayMetrics.density
        val pinned = isAppPinned(app.packageName)
        lateinit var popup: PopupWindow

        val cardCornerRadius = 20f * density
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cardCornerRadius
            setColor(Color.rgb(32, 35, 42))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cardCornerRadius)
                }
            }
            clipToOutline = true
            setPadding(
                (14 * density).toInt(),
                (18 * density).toInt(),
                (14 * density).toInt(),
                (12 * density).toInt(),
            )
            minimumWidth = (244 * density).toInt()
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (8 * density).toInt(),
                0,
                (8 * density).toInt(),
                0,
            )
        }
        val iconSize = (30 * density).toInt()
        val iconView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val icon = appDrawerView.getCachedIcon(app.packageName)
                ?: runCatching { packageManager.getApplicationIcon(app.packageName) }.getOrNull()
            setImageDrawable(icon)
        }
        val titleView = TextView(this).apply {
            text = app.label
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(
            iconView,
            LinearLayout.LayoutParams(iconSize, iconSize).apply {
                rightMargin = (12 * density).toInt()
            },
        )
        header.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (14 * density).toInt()
            },
        )

        val itemColor = Color.argb(240, 255, 255, 255)
        val menuIconSize = (20 * density).toInt()

        fun createMenuRow(iconRes: Int, label: String, onClick: () -> Unit): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (10 * density).toInt(),
                    (13 * density).toInt(),
                    (10 * density).toInt(),
                    (13 * density).toInt(),
                )
                background = createRoundedRipple(12f * density, fillColor = null)
                val iv = ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    setColorFilter(itemColor)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val tv = TextView(this@MainActivity).apply {
                    text = label
                    setTextColor(itemColor)
                    textSize = 16f
                }
                addView(
                    iv,
                    LinearLayout.LayoutParams(menuIconSize, menuIconSize).apply {
                        rightMargin = (14 * density).toInt()
                    },
                )
                addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                setOnClickListener { onClick() }
            }
        }

        val favRow = createMenuRow(
            iconRes = if (pinned) R.drawable.ic_star else R.drawable.ic_star_border,
            label = if (pinned) "お気に入りから外す" else "お気に入りに追加",
        ) {
            togglePinApp(app.packageName)
            popup.dismiss()
        }
        card.addView(
            favRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val canUninstall = runCatching {
            val appInfo = packageManager.getApplicationInfo(app.packageName, 0)
            (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        }.getOrDefault(false)

        if (canUninstall) {
            val uninstallRow = createMenuRow(
                iconRes = R.drawable.ic_delete_outline,
                label = "アンインストール",
            ) {
                popup.dismiss()
                val uninstallIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}"))
                startActivity(uninstallIntent)
            }
            card.addView(
                uninstallRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = (4 * density).toInt()
                },
            )
        }

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val margin = (16 * density).toInt()
        val topSafe = (48 * density).toInt()
        val bottomSafe = (24 * density).toInt()
        // HCI thumb-pad radius (~7mm ≈ 44dp) + 4dp visual clearance above finger center,
        // and ~56dp below when flipped near the top edge (to clear the finger body extending downward).
        val gapAbove = (48 * density).toInt()
        val gapBelow = (56 * density).toInt()

        AppFontManager.applyToTree(card)

        card.measure(
            View.MeasureSpec.makeMeasureSpec((screenW - margin * 2).coerceAtLeast(1), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(screenH, View.MeasureSpec.AT_MOST),
        )
        val cardW = card.measuredWidth
        val cardH = card.measuredHeight

        val anchorX = if (touchRawX > 0f) touchRawX.toInt() else screenW / 2
        val anchorY = if (touchRawY > 0f) touchRawY.toInt() else screenH / 2
        val targetX = (anchorX - cardW / 2).coerceIn(margin, (screenW - cardW - margin).coerceAtLeast(margin))
        val aboveY = anchorY - cardH - gapAbove
        val belowY = anchorY + gapBelow
        val targetY = if (aboveY >= topSafe) {
            aboveY
        } else {
            belowY.coerceAtMost((screenH - cardH - bottomSafe).coerceAtLeast(topSafe))
        }

        popup = PopupWindow(
            card,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            setBackgroundDrawable(cardBg)
            isOutsideTouchable = true
            elevation = 24f * density
            showAtLocation(window.decorView, Gravity.NO_GRAVITY, targetX, targetY)
        }
    }

    private fun renderPinnedApps() {
        val density = resources.displayMetrics.density
        val byPkg = installedApps.associateBy { it.packageName }
        val pinnedApps = getPinnedPackages().mapNotNull { byPkg[it] }
        pinnedContainer.removeAllViews()
        if (pinnedApps.isEmpty() || pickerContainer.visibility == View.VISIBLE) {
            pinnedContainer.visibility = View.GONE
            return
        }

        val iconSize = (32 * density).toInt()
        val rowCornerRadius = 16f * density

        for (app in pinnedApps) {
            val iconView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                val cachedMono = monochromeIconRenderer.getCached(app.packageName)
                if (cachedMono != null) {
                    setImageDrawable(cachedMono)
                } else {
                    val pkg = app.packageName
                    tag = pkg
                    lifecycleScope.launch(Dispatchers.Default) {
                        val loaded = monochromeIconRenderer.render(pkg)
                            ?: runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
                        if (loaded != null) {
                            withContext(Dispatchers.Main) {
                                if (tag == pkg) {
                                    setImageDrawable(loaded)
                                }
                            }
                        }
                    }
                }
            }
            val labelView = TextView(this).apply {
                text = app.label
                setTextColor(Color.argb(238, 255, 255, 255))
                textSize = 17f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (8 * density).toInt(),
                    (10 * density).toInt(),
                    (8 * density).toInt(),
                    (10 * density).toInt(),
                )
                background = createRoundedRipple(rowCornerRadius, fillColor = null)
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
                var touchRawX = 0f
                var touchRawY = 0f
                isHapticFeedbackEnabled = false
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
                        touchRawX = event.rawX
                        touchRawY = event.rawY
                    }
                    false
                }
                setOnClickListener {
                    launchApp(app.packageName)
                }
                setOnLongClickListener {
                    showPinMenu(app, touchRawX, touchRawY)
                    true
                }
            }
            pinnedContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        pinnedContainer.visibility = View.VISIBLE
        AppFontManager.applyToTree(pinnedContainer)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isTouchDown = true
                suppressSwipeUntilDown = false
                swipeOpenedDrawer = false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isTouchDown = false
                micTouchPointerId = MotionEvent.INVALID_POINTER_ID
            }
        }

        if (agentPttActive) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> return true
                MotionEvent.ACTION_POINTER_UP -> {
                    val upPointerId = ev.getPointerId(ev.actionIndex)
                    if (agentPttPointerId == MotionEvent.INVALID_POINTER_ID || upPointerId == agentPttPointerId) {
                        finishAgentPushToTalk()
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    finishAgentPushToTalk()
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelAgentPushToTalk()
                    return super.dispatchTouchEvent(ev)
                }
                MotionEvent.ACTION_DOWN -> {
                    cancelAgentPushToTalk()
                }
                else -> return true
            }
        }

        if (swipeOpenedDrawer) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                swipeOpenedDrawer = false
            }
            return true
        }

        if (!suppressSwipeUntilDown && !appDrawerView.isOpen && pickerContainer.visibility != View.VISIBLE) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeStartX = ev.rawX
                    swipeStartY = ev.rawY
                    swipeOpenedDrawer = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!swipeOpenedDrawer) {
                        val dy = swipeStartY - ev.rawY
                        val dx = abs(ev.rawX - swipeStartX)
                        val threshold = 64f * resources.displayMetrics.density
                        if (dy > threshold && dy > dx * 1.3f) {
                            swipeOpenedDrawer = true
                            openAppDrawer()
                            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                            return true
                        } else if (dy < -threshold && -dy > dx * 1.3f) {
                            swipeOpenedDrawer = true
                            expandNotificationShade()
                            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (swipeOpenedDrawer) {
                        swipeOpenedDrawer = false
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun openAppDrawer() {
        if (appDrawerView.isOpen) return
        stopListening()
        micButtonView.visibility = View.GONE
        appDrawerView.setApps(installedApps)
        appDrawerView.open()
    }

    private fun closeAppDrawer() {
        if (!appDrawerView.isOpen) return
        appDrawerView.close()
        updateMicIdleButtonVisibility()
    }

    private fun openLauncherSettings() {
        appDrawerView.hideIme()
        startActivity(Intent(this, LauncherSettingsActivity::class.java))
    }

    @Suppress("PrivateApi", "WrongConstant")
    private fun expandNotificationShade() {
        runCatching {
            val statusBarService = getSystemService("statusbar") ?: return
            val statusBarManager = Class.forName("android.app.StatusBarManager")
            val expand = statusBarManager.getMethod("expandNotificationsPanel")
            expand.invoke(statusBarService)
        }.onFailure {
            Log.w(TAG, "Failed to expand notifications panel", it)
        }
    }

    private fun loadExpandedApps(): List<LaunchableApp> {
        val raw = AppCatalog.load(this@MainActivity, appMatcher.getLearnedAliases(), languageProfile.catalogLocales)
        return appMatcher.expandAppsForLanguage(raw)
    }

    private fun appSignature(apps: List<LaunchableApp>): Set<String> =
        apps.map { "${it.packageName}:${it.label}:${it.aliases.size}" }.toSet()

    private fun refreshAppsInBackground() {
        lifecycleScope.launch(Dispatchers.Default) {
            val refreshed = loadExpandedApps()
            installedApps = refreshed
            if (modelsReady) {
                val sig = appSignature(refreshed)
                if (sig != lastAppSignature) {
                    lastAppSignature = sig
                    val candidates = refreshed.flatMap { listOf(it.label) + it.aliases }.distinct()
                    speechRecognizer.setCandidates(candidates)
                    runCatching { appMatcher.prepare(refreshed) }
                    withContext(Dispatchers.Main) {
                        appDrawerView.setApps(refreshed)
                        renderPinnedApps()
                    }
                    Log.d(TAG, "Refreshed app catalog (${refreshed.size} apps, ${candidates.size} candidates)")
                }
            }
        }
    }

    private fun isSpeakerPlayingMedia(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        if (!am.isMusicActive) return false
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val hasExternalAudio = outputs.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_HEARING_AID -> true
                else -> false
            }
        }
        return !hasExternalAudio
    }

    private fun updateMicIdleButtonVisibility() {
        val showRoundButton = modelsReady &&
            !appDrawerView.isOpen &&
            pickerContainer.visibility != View.VISIBLE &&
            listeningJob?.isActive != true
        micButtonView.visibility = if (showRoundButton) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        if (modelsReady) {
            lifecycleScope.launch(Dispatchers.IO) {
                speechRecognizer.prefetchIfCold()
            }
        }
        updateStatus("")
        applyGlobalFonts()
        refreshModelSwitchLabel()
        updateMicIdleButtonVisibility()
        if (appsDirty) {
            appsDirty = false
            refreshAppsInBackground()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            updateMicIdleButtonVisibility()
        } else if (agentPttActive) {
            cancelAgentPushToTalk()
        }
    }

    override fun onPause() {
        super.onPause()
        isTouchDown = false
        micTouchPointerId = MotionEvent.INVALID_POINTER_ID
        suppressSwipeUntilDown = false
        swipeOpenedDrawer = false
        modelDropdownPopup?.dismiss()
        fontDropdownPopup?.dismiss()
        if (::appDrawerView.isInitialized && appDrawerView.isOpen) {
            appDrawerView.hideIme()
        }
        stopListening()
    }

    override fun onDestroy() {
        modelDropdownPopup?.dismiss()
        fontDropdownPopup?.dismiss()
        runCatching { unregisterReceiver(packageChangeReceiver) }
        stopListening()
        speechRecognizer.close()
        appMatcher.close()
        super.onDestroy()
    }

    private fun ensurePermissionAndPrepare() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        if (granted) {
            prepareAndListen()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun prepareAndListen() {
        if (isPreparing || modelsReady) return
        isPreparing = true
        lifecycleScope.launch {
            try {
                updateStatus("Loading...")
                withContext(Dispatchers.Default) {
                    speechRecognizer.prepare()
                    val snapshot = appMatcher.expandAppsForLanguage(installedApps)
                    installedApps = snapshot
                    lastAppSignature = appSignature(snapshot)
                    val candidates = snapshot.flatMap { listOf(it.label) + it.aliases }.distinct()
                    speechRecognizer.setCandidates(candidates)
                    runCatching {
                        File(filesDir, "candidates.txt").writeText(candidates.joinToString("\n"))
                        File(filesDir, "apps.tsv").writeText(
                            snapshot.joinToString("\n") { app ->
                                "${app.packageName}\t${app.label}\t${app.aliases.joinToString("|")}"
                            },
                        )
                    }
                }
                modelsReady = true
                appDrawerView.setApps(installedApps)
                updateStatus("")
                updateMicIdleButtonVisibility()
                // Warm up IPA phonetic index quietly in background (instant on disk cache hit).
                lifecycleScope.launch(Dispatchers.Default) {
                    runCatching { appMatcher.prepare(installedApps) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Init error", e)
                updateStatus("Init error: ${e.message}")
            } finally {
                isPreparing = false
            }
        }
    }

    private fun requestSpeakerDucking() {
        val am = getSystemService(AudioManager::class.java) ?: return
        abandonSpeakerDucking()
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .build()
        val res = am.requestAudioFocus(req)
        if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            duckFocusRequest = req
            Log.d(TAG, "Requested transient audio ducking")
        }
    }

    private fun abandonSpeakerDucking() {
        val req = duckFocusRequest ?: return
        duckFocusRequest = null
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching { am.abandonAudioFocusRequest(req) }
        Log.d(TAG, "Abandoned transient audio ducking")
    }

    private fun normalizeForPrefixCheck(s: String): String =
        s.trim()
            .trimEnd('.', '。', '!', '?', '！', '？')
            .lowercase()
            .replace(" ", "")
            .replace("　", "")

    private fun isSafeForEarlyFire(spokenText: String): Boolean {
        val norm = normalizeForPrefixCheck(spokenText)
        if (norm.length < 2) return false
        val apps = installedApps
        var matchedPkg: String? = null
        for (app in apps) {
            var hit = normalizeForPrefixCheck(app.label) == norm
            if (!hit) {
                for (alias in app.aliases) {
                    if (normalizeForPrefixCheck(alias) == norm) {
                        hit = true
                        break
                    }
                }
            }
            if (hit) {
                if (matchedPkg != null && matchedPkg != app.packageName) return false
                matchedPkg = app.packageName
            }
        }
        val pkg = matchedPkg ?: return false
        for (app in apps) {
            if (app.packageName == pkg) continue
            val lbl = normalizeForPrefixCheck(app.label)
            if (lbl.length > norm.length && lbl.startsWith(norm)) return false
            for (alias in app.aliases) {
                val a = normalizeForPrefixCheck(alias)
                if (a.length > norm.length && a.startsWith(norm)) return false
            }
        }
        return true
    }

    private fun startListening(initialStatus: String = "") {
        stopListening()
        val speakerActive = isSpeakerPlayingMedia()
        if (speakerActive) {
            requestSpeakerDucking()
        }
        micButtonView.visibility = View.GONE
        voiceWaveView.setListening(true)
        listeningJob = lifecycleScope.launch {
            updateStatus(if (initialStatus == "Listening...") "" else initialStatus)
            try {
                speechRecognizer.listen(
                    recordOnly = false,
                    useVoiceCommunication = speakerActive,
                    onAudioBands = { bands -> voiceWaveView.updateLevels(bands) },
                    canEarlyFire = ::isSafeForEarlyFire,
                    isSameApp = { a, b ->
                        val pkgA = appMatcher.match(a, installedApps).app?.packageName
                        val pkgB = appMatcher.match(b, installedApps).app?.packageName
                        pkgA != null && pkgA == pkgB
                    },
                ).collect { spoken ->
                    handleUtterance(spoken)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Listen error", e)
                updateStatus("Listen error: ${e.message}")
            } finally {
                if (listeningJob === coroutineContext[Job]) {
                    listeningJob = null
                    abandonSpeakerDucking()
                    voiceWaveView.setListening(false)
                    updateMicIdleButtonVisibility()
                }
            }
        }
    }

    private suspend fun handleUtterance(result: SpeechResult) {
        val durMs = if (result.speechDurMs > 0.0) result.speechDurMs else (result.samples?.size ?: 0) * 1000.0 / 16000.0
        fun checkDurGuard(txt: String, lp: Float): Pair<Boolean, String> {
            val (minUnits, maxUnits) = languageProfile.weightedCharLenRange(txt)
            val durPerMinUnit = if (durMs > 0.0) durMs / minUnits else 100.0
            val durPerMaxUnit = if (durMs > 0.0) durMs / maxUnits else 100.0
            val tooShort = durMs > 0.0 && durPerMinUnit < MIN_DUR_MS_PER_UNIT &&
                !(lp >= -0.70f && durMs >= 200.0)
            val tooLongGreyZone = durMs > 0.0 && lp < DUR_UPPER_GREY_ZONE_LOG_PROB && durPerMaxUnit > MAX_DUR_MS_PER_UNIT
            return (tooShort || tooLongGreyZone) to "d/min=${"%.0f".format(durPerMinUnit)}, d/max=${"%.0f".format(durPerMaxUnit)}"
        }

        val matchCache = HashMap<String, MatchOutcome>(4)
        fun cachedMatch(text: String): MatchOutcome =
            matchCache.getOrPut(text) { appMatcher.match(text, installedApps) }

        // N-Best duration + usage-frequency reranking (0ms extra inference cost)
        var spoken = result.text
        var effectiveLogProb = result.avgLogProb
        if (result.nbest.size >= 2) {
            val topLp = result.nbest[0].second
            var bestText = spoken
            var bestLp = effectiveLogProb
            var bestScore = Float.NEGATIVE_INFINITY
            for ((candText, candLp) in result.nbest) {
                if (candLp < topLp - 0.55f) continue
                val (candDurFail, _) = checkDurGuard(candText, candLp)
                val candApp = cachedMatch(candText).app
                val bonus = candApp?.let { appMatcher.usageBonus(it.packageName) } ?: 0f
                val score = candLp + bonus + if (candDurFail) -1.5f else 0f
                if (score > bestScore) {
                    bestScore = score
                    bestText = candText
                    bestLp = candLp
                }
            }
            if (bestText != spoken) {
                Log.d(TAG, "N-Best reranked '$spoken' (${"%.2f".format(effectiveLogProb)}) -> '$bestText' (${"%.2f".format(bestLp)})")
                spoken = bestText
                effectiveLogProb = bestLp
            }
        }

        // Compute app-level margin so multiple spellings of the SAME app (e.g. "Line" vs "ライン" vs "LINE")
        // count as unanimous agreement rather than collapsing beamMargin to ~0.05.
        val effectiveMargin = run {
            val topPkg = cachedMatch(spoken).app?.packageName
            if (topPkg == null || result.nbest.size < 2) {
                result.beamMargin
            } else {
                val bestOtherLp = result.nbest
                    .filter { (candText, _) -> cachedMatch(candText).app?.packageName != topPkg }
                    .maxOfOrNull { it.second }
                if (bestOtherLp != null) {
                    maxOf(result.beamMargin, effectiveLogProb - bestOtherLp)
                } else {
                    // All top N-Best beams resolve to the exact same app!
                    maxOf(result.beamMargin, 2.0f)
                }
            }
        }

        val (durGuardFailed, durDbg) = checkDurGuard(spoken, effectiveLogProb)
        val lowMarginGuard = (effectiveLogProb < LOW_MARGIN_LOG_PROB && effectiveMargin < LOW_MARGIN_THRESHOLD) ||
            (effectiveMargin < 0.08f)
        if (effectiveLogProb < MIN_TRIE_LOG_PROB || durGuardFailed || lowMarginGuard) {
            if (durGuardFailed && effectiveLogProb >= MIN_TRIE_LOG_PROB) {
                Log.d(TAG, "Dur/Len guard rejected '$spoken' (dur=${durMs.toInt()}ms, $durDbg, logp=${"%.2f".format(effectiveLogProb)})")
            } else if (lowMarginGuard && effectiveLogProb >= MIN_TRIE_LOG_PROB) {
                Log.d(TAG, "Low-margin guard rejected '$spoken' (logp=${"%.2f".format(effectiveLogProb)}, mgn=${"%.2f".format(effectiveMargin)})")
            }
            val pcm = result.samples
            if (pcm != null) {
                val rawFree = withContext(Dispatchers.Default) {
                    speechRecognizer.transcribeUnconstrained(pcm)
                }
                val freeText = rawFree.trim().trimEnd('。', '、', '.', ',', '!', '?', '！', '？', ' ', '　')
                val normFree = AppCatalog.normalize(freeText)
                val isAsciiOnly = normFree.all { it in 'a'..'z' || it in '0'..'9' }
                val minAutoLen = if (isAsciiOnly) 3 else 2
                if (normFree.length >= minAutoLen) {
                    val rememberedDirect = appMatcher.resolveRemembered(normFree, installedApps)
                    if (rememberedDirect != null) {
                        Log.d(TAG, "Unconstrained resolved by remembered choice '$freeText' -> ${rememberedDirect.label}")
                        launchApp(rememberedDirect.packageName)
                        hideCandidatePicker()
                        updateStatus("Opening ${rememberedDirect.label}")
                        stopListening()
                        return
                    }
                    val substringMatches = installedApps.filter { app ->
                        app.normalizedLabel.contains(normFree) ||
                            app.normalizedAliases.any { it.contains(normFree) }
                    }
                    if (substringMatches.size == 1) {
                        val single = substringMatches.first()
                        launchApp(single.packageName)
                        appMatcher.learnAlias(freeText, single.packageName, installedApps)
                        hideCandidatePicker()
                        updateStatus("Opening ${single.label}")
                        stopListening()
                        lifecycleScope.launch(Dispatchers.Default) {
                            val updated = loadExpandedApps()
                            installedApps = updated
                            lastAppSignature = appSignature(updated)
                            val candidates = updated.flatMap { listOf(it.label) + it.aliases }.distinct()
                            speechRecognizer.setCandidates(candidates)
                            runCatching { appMatcher.prepare(updated) }
                        }
                        return
                    } else if (substringMatches.size >= 2) {
                        val rememberedSub = appMatcher.resolveRemembered(normFree, substringMatches)
                        if (rememberedSub != null) {
                            Log.d(TAG, "Substring match resolved by remembered choice '$freeText' -> ${rememberedSub.label}")
                            launchApp(rememberedSub.packageName)
                            hideCandidatePicker()
                            updateStatus("Opening ${rememberedSub.label}")
                            stopListening()
                            return
                        }
                        showCandidatePicker(freeText, normFree, substringMatches.take(MAX_PICKER_CANDIDATES))
                        stopListening()
                        return
                    }
                }
                if (freeText.length >= 2) {
                    val classified = withContext(Dispatchers.Default) {
                        appMatcher.classifyFallback(freeText, installedApps, limit = MAX_PICKER_CANDIDATES)
                    }
                    val autoTarget = classified.autoLaunchApp
                    if (autoTarget != null) {
                        val ipaKeys = listOf(freeText, autoTarget.label) + autoTarget.aliases
                        val ipaSuperApps = ipaKeys.flatMap { findSuffixSuperstringApps(it, autoTarget, installedApps) }
                            .distinctBy { it.packageName }
                        if (ipaSuperApps.isNotEmpty()) {
                            val merged = (listOf(autoTarget) + ipaSuperApps + classified.candidates)
                                .distinctBy { it.packageName }
                            val rememberedIpa = appMatcher.resolveRemembered(normFree, merged)
                            if (rememberedIpa != null) {
                                Log.d(TAG, "IPA suffix guard resolved by remembered choice '$freeText' -> ${rememberedIpa.label}")
                                launchApp(rememberedIpa.packageName)
                                hideCandidatePicker()
                                updateStatus("Opening ${rememberedIpa.label}")
                                stopListening()
                                return
                            }
                            Log.d(TAG, "Suffix guard on IPA '$freeText' -> ${autoTarget.label} vs ${ipaSuperApps.map { it.label }}")
                            showLearnAliasPicker(freeText, merged.take(MAX_PICKER_CANDIDATES))
                            stopListening()
                            return
                        }
                        launchApp(autoTarget.packageName)
                        appMatcher.learnAlias(freeText, autoTarget.packageName, installedApps)
                        hideCandidatePicker()
                        updateStatus("Opening ${autoTarget.label}")
                        stopListening()
                        lifecycleScope.launch(Dispatchers.Default) {
                            val updated = loadExpandedApps()
                            installedApps = updated
                            lastAppSignature = appSignature(updated)
                            val candidates = updated.flatMap { listOf(it.label) + it.aliases }.distinct()
                            speechRecognizer.setCandidates(candidates)
                            runCatching { appMatcher.prepare(updated) }
                        }
                        return
                    }
                    val trieApp = cachedMatch(spoken).app
                    val trieInIpaTop = trieApp != null &&
                        classified.candidates.any { it.packageName == trieApp.packageName }
                    val trieStrongMargin = trieApp != null &&
                        effectiveMargin >= FUSION_STRONG_MARGIN &&
                        effectiveLogProb >= FUSION_MIN_LOG_PROB
                    if (trieApp != null && !durGuardFailed && !lowMarginGuard && (trieInIpaTop || trieStrongMargin)) {
                        val superApps = findSuffixSuperstringApps(spoken, trieApp, installedApps)
                        if (superApps.isEmpty()) {
                            Log.d(
                                TAG,
                                "Trie-Phonetic fusion auto-launched ${trieApp.label} " +
                                    "(inTop=$trieInIpaTop, logp=${"%.2f".format(effectiveLogProb)}, mgn=${"%.2f".format(effectiveMargin)})",
                            )
                            launchApp(trieApp.packageName)
                            hideCandidatePicker()
                            updateStatus("Opening ${trieApp.label}")
                            stopListening()
                            return
                        }
                    }
                    val nbestApps = result.nbest
                        .filter { it.second >= FUSION_MIN_LOG_PROB }
                        .mapNotNull { cachedMatch(it.first).app }
                    val pickerCandidates = if (nbestApps.isNotEmpty() && !durGuardFailed) {
                        (classified.candidates.take(MAX_PICKER_CANDIDATES - 1) + nbestApps + classified.candidates)
                            .distinctBy { it.packageName }
                            .take(MAX_PICKER_CANDIDATES)
                    } else if (trieApp != null && !durGuardFailed && effectiveLogProb >= FUSION_MIN_LOG_PROB) {
                        (classified.candidates.take(MAX_PICKER_CANDIDATES - 1) + listOf(trieApp) + classified.candidates)
                            .distinctBy { it.packageName }
                            .take(MAX_PICKER_CANDIDATES)
                    } else {
                        classified.candidates.take(MAX_PICKER_CANDIDATES)
                    }
                    showLearnAliasPicker(freeText, pickerCandidates)
                    stopListening()
                    return
                }
            }
            updateStatus("Listening...")
            return
        }
        val outcome = cachedMatch(spoken)

        val target = outcome.app
        if (target != null) {
            val superApps = findSuffixSuperstringApps(spoken, target, installedApps)
            if (superApps.isNotEmpty()) {
                val normKey = AppCatalog.normalize(spoken)
                val allCandidates = (listOf(target) + superApps).distinctBy { it.packageName }
                val remembered = appMatcher.resolveRemembered(normKey, allCandidates)
                if (remembered != null) {
                    Log.d(TAG, "Suffix guard resolved by remembered choice '$spoken' -> ${remembered.label}")
                    launchApp(remembered.packageName)
                    hideCandidatePicker()
                    updateStatus("Opening ${remembered.label}")
                    stopListening()
                    return
                }
                Log.d(TAG, "Suffix guard on Trie '$spoken' -> ${target.label} vs ${superApps.map { it.label }}")
                stopListening()
                showCandidatePicker(spoken, normKey, allCandidates.take(MAX_PICKER_CANDIDATES))
                return
            }
            launchApp(target.packageName)
            hideCandidatePicker()
            updateStatus("Opening ${target.label}")
            stopListening()
        } else if (outcome.candidates.size >= 2) {
            stopListening()
            showCandidatePicker(spoken, outcome.matchedKey, outcome.candidates.take(MAX_PICKER_CANDIDATES))
        } else {
            updateStatus("Listening...")
        }
    }

    private fun findSuffixSuperstringApps(
        matchedText: String,
        target: LaunchableApp,
        apps: List<LaunchableApp>,
    ): List<LaunchableApp> {
        val key = AppCatalog.normalize(matchedText)
        if (key.length < 2) return emptyList()
        val textMatches = apps.filter { app ->
            if (app.packageName == target.packageName) return@filter false
            (app.normalizedLabel != key && app.normalizedLabel.endsWith(key)) ||
                app.normalizedAliases.any { it != key && it.endsWith(key) }
        }
        val ipaMatches = appMatcher.findPhoneticSuffixSuperstringApps(matchedText, target, apps)
        return (textMatches + ipaMatches).distinctBy { it.packageName }
    }

    private fun createRoundedRipple(cornerRadiusPx: Float, fillColor: Int?): RippleDrawable {
        val highlight = TypedValue().let { tv ->
            if (theme.resolveAttribute(android.R.attr.colorControlHighlight, tv, true)) {
                if (tv.resourceId != 0) ContextCompat.getColor(this, tv.resourceId) else tv.data
            } else {
                Color.argb(48, 255, 255, 255)
            }
        }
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
        return RippleDrawable(ColorStateList.valueOf(highlight), content, mask)
    }

    private fun createCandidateRow(
        app: LaunchableApp,
        onClick: () -> Unit,
    ): LinearLayout {
        val density = resources.displayMetrics.density
        val iconSize = (34 * density).toInt()
        val iconView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pkg = app.packageName
            tag = pkg
            val cached = appDrawerView.getCachedIcon(pkg)
            if (cached != null) {
                setImageDrawable(cached)
            } else {
                lifecycleScope.launch(Dispatchers.IO) {
                    val loaded = runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
                    if (loaded != null) {
                        appDrawerView.putCachedIcon(pkg, loaded)
                        withContext(Dispatchers.Main) {
                            if (tag == pkg) {
                                setImageDrawable(loaded)
                            }
                        }
                    }
                }
            }
        }
        val labelView = TextView(this).apply {
            text = app.label
            setTextColor(Color.WHITE)
            textSize = 19f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = createRoundedRipple(16f * density, fillColor = null)
            setPadding(
                (18 * density).toInt(),
                (13 * density).toInt(),
                (18 * density).toInt(),
                (13 * density).toInt(),
            )
            addView(
                iconView,
                LinearLayout.LayoutParams(iconSize, iconSize).apply {
                    rightMargin = (16 * density).toInt()
                },
            )
            addView(
                labelView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            setOnClickListener { onClick() }
        }
    }

    private fun showLearnAliasPicker(heardText: String, suggested: List<LaunchableApp>) {
        pickerContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val topCandidates = suggested.take(MAX_PICKER_CANDIDATES)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, (44 * density).toInt(), 0, (4 * density).toInt())
        }
        val scroll = ScrollView(this).apply {
            clipChildren = false
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            addView(listContainer)
        }
        pickerContainer.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val searchBoxBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 16f * density
            setColor(Color.rgb(38, 42, 50))
        }
        val searchBox = EditText(this).apply {
            hint = "アプリを検索"
            setHintTextColor(Color.argb(120, 255, 255, 255))
            setTextColor(Color.WHITE)
            background = searchBoxBg
            textSize = 15f
            setSingleLine(true)
            setPadding(
                (16 * density).toInt(),
                (13 * density).toInt(),
                (16 * density).toInt(),
                (13 * density).toInt(),
            )
            setOnFocusChangeListener { _, hasFocus ->
                searchBoxBg.setColor(if (hasFocus) Color.rgb(50, 55, 66) else Color.rgb(38, 42, 50))
            }
        }
        pickerContainer.addView(
            searchBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (18 * density).toInt()
            },
        )

        fun renderList(filter: String) {
            listContainer.removeAllViews()
            val q = filter.trim().lowercase()
            val appsToShow = if (q.isEmpty()) {
                topCandidates
            } else {
                installedApps
                    .filter { app ->
                        app.label.lowercase().contains(q) ||
                            app.aliases.any { it.lowercase().contains(q) } ||
                            app.packageName.lowercase().contains(q)
                    }
                    .take(10)
            }

            appsToShow.forEachIndexed { idx, app ->
                val btn = createCandidateRow(app) {
                    appMatcher.rememberChoice(AppCatalog.normalize(heardText), emptyList(), app.packageName)
                    appMatcher.learnAlias(heardText, app.packageName, installedApps)
                    hideCandidatePicker()
                    updateStatus("Opening ${app.label}")
                    lifecycleScope.launch(Dispatchers.Default) {
                        val updated = loadExpandedApps()
                        installedApps = updated
                        lastAppSignature = appSignature(updated)
                        val candidates = updated.flatMap { listOf(it.label) + it.aliases }.distinct()
                        speechRecognizer.setCandidates(candidates)
                        runCatching { appMatcher.prepare(updated) }
                    }
                    launchApp(app.packageName)
                }
                listContainer.addView(
                    btn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (idx > 0) topMargin = (10 * density).toInt()
                    },
                )
            }
            AppFontManager.applyToTree(listContainer)
        }

        renderList("")
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val cancelBtn = TextView(this).apply {
            setTextColor(Color.argb(175, 255, 255, 255))
            textSize = 15f
            gravity = Gravity.CENTER
            text = "キャンセル"
            background = createRoundedRipple(14f * density, fillColor = null)
            setPadding(
                (22 * density).toInt(),
                (12 * density).toInt(),
                (22 * density).toInt(),
                (12 * density).toInt(),
            )
            setOnClickListener {
                hideCandidatePicker()
                updateMicIdleButtonVisibility()
            }
        }
        pickerContainer.addView(
            cancelBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (20 * density).toInt()
            },
        )
        pickerContainer.visibility = View.VISIBLE
        AppFontManager.applyToTree(pickerContainer)
        pinnedContainer.visibility = View.GONE
        micButtonView.visibility = View.GONE
        updateStatus("")
    }

    private fun showCandidatePicker(
        spoken: String,
        matchedKey: String,
        candidates: List<LaunchableApp>,
    ) {
        pickerContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val topCandidates = candidates.take(MAX_PICKER_CANDIDATES)

        topCandidates.forEachIndexed { idx, app ->
            val btn = createCandidateRow(app) {
                appMatcher.rememberChoice(matchedKey, topCandidates, app.packageName)
                appMatcher.learnAlias(spoken, app.packageName, installedApps)
                hideCandidatePicker()
                updateStatus("Opening ${app.label}")
                lifecycleScope.launch(Dispatchers.Default) {
                    val updated = loadExpandedApps()
                    installedApps = updated
                    lastAppSignature = appSignature(updated)
                    val cands = updated.flatMap { listOf(it.label) + it.aliases }.distinct()
                    speechRecognizer.setCandidates(cands)
                    runCatching { appMatcher.prepare(updated) }
                }
                launchApp(app.packageName)
            }
            pickerContainer.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (idx > 0) topMargin = (10 * density).toInt()
                },
            )
        }

        val cancelBtn = TextView(this).apply {
            setTextColor(Color.argb(175, 255, 255, 255))
            textSize = 14f
            gravity = Gravity.CENTER
            text = "キャンセル"
            background = createRoundedRipple(14f * density, fillColor = null)
            setPadding(
                (22 * density).toInt(),
                (12 * density).toInt(),
                (22 * density).toInt(),
                (12 * density).toInt(),
            )
            setOnClickListener {
                hideCandidatePicker()
                updateMicIdleButtonVisibility()
            }
        }
        pickerContainer.addView(
            cancelBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (20 * density).toInt()
            },
        )
        pickerContainer.visibility = View.VISIBLE
        AppFontManager.applyToTree(pickerContainer)
        pinnedContainer.visibility = View.GONE
        micButtonView.visibility = View.GONE
        updateStatus("")
    }

    private fun hideCandidatePicker() {
        pickerContainer.visibility = View.GONE
        pickerContainer.removeAllViews()
        renderPinnedApps()
    }

    private fun launchApp(packageName: String) {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return
        playHeavyThudHaptic()
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        appMatcher.recordLaunch(packageName)
    }

    private fun applyGlobalFonts() {
        AppFontManager.applyToTree(window.decorView)
        if (::appDrawerView.isInitialized) {
            appDrawerView.refreshFonts()
        }
    }

    private fun showFontDropdown() {
        fontDropdownPopup?.let { existing ->
            if (existing.isShowing) {
                existing.dismiss()
                return
            }
        }
        modelDropdownPopup?.dismiss()

        val density = resources.displayMetrics.density
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(
                (12 * density).toInt(),
                (12 * density).toInt(),
                (12 * density).toInt(),
                (12 * density).toInt(),
            )
        }

        fun makeRowBackground(fillColor: Int?): RippleDrawable {
            val content = fillColor?.let { color ->
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(color)
                }
            }
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.WHITE)
            }
            return RippleDrawable(
                ColorStateList.valueOf(Color.argb(56, 255, 255, 255)),
                content,
                mask,
            )
        }

        // Live bilingual specimen showing Bold + Regular across Japanese & English
        val previewHeading = TextView(this).apply {
            text = "音声ランチャー · Voice"
            textSize = 15.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            typeface = AppFontManager.bold(this@MainActivity)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val previewBody = TextView(this).apply {
            text = "あいう カタカナ Abc 0123"
            textSize = 13f
            setTextColor(Color.argb(185, 255, 255, 255))
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            typeface = AppFontManager.regular(this@MainActivity)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                previewHeading,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (24 * density).toInt(),
                ),
            )
            addView(
                previewBody,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (20 * density).toInt(),
                ).apply {
                    topMargin = (4 * density).toInt()
                },
            )
        }
        lateinit var refreshFontPopupState: (allowBlockingLoad: Boolean) -> Unit
        val resetBtn = TextView(this).apply {
            text = getString(R.string.font_reset)
            textSize = 12f
            setTextColor(Color.argb(165, 255, 255, 255))
            includeFontPadding = false
            typeface = AppFontManager.regular(this@MainActivity)
            setPadding(
                (8 * density).toInt(),
                (4 * density).toInt(),
                (8 * density).toInt(),
                (4 * density).toInt(),
            )
            background = makeRowBackground(fillColor = null)
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                AppFontManager.resetParameters(this@MainActivity)
                applyGlobalFonts()
                refreshFontPopupState(false)
            }
        }
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(
                (12 * density).toInt(),
                (6 * density).toInt(),
                (6 * density).toInt(),
                (4 * density).toInt(),
            )
            addView(
                previewBox,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (4 * density).toInt()
                },
            )
            addView(
                resetBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        listContainer.addView(
            previewRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (12 * density).toInt()
            },
        )

        val initialWeight = AppFontManager.getFontWeight(this)
        val weightLabelText = getString(R.string.font_weight_label)
        val weightHeader = TextView(this).apply {
            text = weightLabelText
            textSize = 12f
            setTextColor(Color.argb(150, 255, 255, 255))
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            typeface = AppFontManager.bold(this@MainActivity)
        }
        val weightValueView = TextView(this).apply {
            text = initialWeight.toString()
            textSize = 12f
            setTextColor(Color.argb(215, 255, 255, 255))
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            typeface = AppFontManager.regular(this@MainActivity)
        }
        val weightHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                weightHeader,
                LinearLayout.LayoutParams(0, (18 * density).toInt(), 1f),
            )
            addView(
                weightValueView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (18 * density).toInt(),
                ),
            )
        }
        listContainer.addView(
            weightHeaderRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = (12 * density).toInt()
                marginEnd = (12 * density).toInt()
                bottomMargin = (2 * density).toInt()
            },
        )
        val weightSlider = FontAxisSliderView(this).apply {
            configure(
                label = weightLabelText,
                min = AppFontManager.MIN_WEIGHT,
                max = AppFontManager.MAX_WEIGHT,
                step = AppFontManager.WEIGHT_STEP,
                defaultValue = AppFontManager.DEFAULT_WEIGHT,
                initialValue = initialWeight,
            )
            onValueChanged = { newWeight ->
                AppFontManager.setFontWeight(this@MainActivity, newWeight)
                weightValueView.text = newWeight.toString()
                applyGlobalFonts()
                refreshFontPopupState(false)
            }
        }
        listContainer.addView(
            weightSlider,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        data class PopupAxisWidgets(
            val spec: FontAxisSpec,
            val headerView: TextView,
            val valueView: TextView,
            val slider: FontAxisSliderView,
        )

        val extraAxesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        listContainer.addView(
            extraAxesContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (14 * density).toInt()
            },
        )
        val extraAxisRows = mutableListOf<PopupAxisWidgets>()
        var renderedExtraAxesFont: EnglishFont? = null
        var onPopupLayoutChanged: (() -> Unit)? = null

        fun rebuildPopupExtraAxesIfNeeded(activeEn: EnglishFont) {
            if (renderedExtraAxesFont == activeEn) return
            renderedExtraAxesFont = activeEn
            extraAxesContainer.removeAllViews()
            extraAxisRows.clear()

            val axes = activeEn.extraAxes
            extraAxesContainer.visibility = if (axes.isEmpty()) View.GONE else View.VISIBLE
            val weightLp = weightSlider.layoutParams as? LinearLayout.LayoutParams
            if (weightLp != null) {
                weightLp.bottomMargin = if (axes.isEmpty()) (14 * density).toInt() else 0
                weightSlider.layoutParams = weightLp
            }
            if (axes.isEmpty()) {
                onPopupLayoutChanged?.invoke()
                return
            }

            val reg = AppFontManager.regular(this)
            val bld = AppFontManager.bold(this)
            for (axis in axes) {
                val axisLabel = getString(axis.labelRes)
                val currentVal = AppFontManager.getAxisValue(this, activeEn, axis)
                val headerView = TextView(this).apply {
                    text = axisLabel
                    textSize = 12f
                    setTextColor(Color.argb(150, 255, 255, 255))
                    gravity = Gravity.CENTER_VERTICAL
                    includeFontPadding = false
                    typeface = bld
                }
                val valueView = TextView(this).apply {
                    text = currentVal.toString()
                    textSize = 12f
                    setTextColor(Color.argb(215, 255, 255, 255))
                    gravity = Gravity.CENTER_VERTICAL or Gravity.END
                    includeFontPadding = false
                    fontFeatureSettings = "tnum"
                    typeface = reg
                }
                val headerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        headerView,
                        LinearLayout.LayoutParams(0, (18 * density).toInt(), 1f),
                    )
                    addView(
                        valueView,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            (18 * density).toInt(),
                        ),
                    )
                }
                extraAxesContainer.addView(
                    headerRow,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = (6 * density).toInt()
                        marginStart = (12 * density).toInt()
                        marginEnd = (12 * density).toInt()
                        bottomMargin = (2 * density).toInt()
                    },
                )
                val slider = FontAxisSliderView(this).apply {
                    configure(
                        label = axisLabel,
                        min = axis.minValue,
                        max = axis.maxValue,
                        step = axis.step,
                        defaultValue = axis.defaultValue,
                        initialValue = currentVal,
                        reversed = axis.reversed,
                    )
                    onValueChanged = { newVal ->
                        AppFontManager.setAxisValue(this@MainActivity, activeEn, axis, newVal)
                        valueView.text = newVal.toString()
                        applyGlobalFonts()
                        refreshFontPopupState(false)
                    }
                }
                extraAxesContainer.addView(
                    slider,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
                extraAxisRows.add(PopupAxisWidgets(axis, headerView, valueView, slider))
            }
            onPopupLayoutChanged?.invoke()
        }

        fun createSectionHeader(title: String, topMarginDp: Int): TextView {
            return TextView(this).apply {
                text = title
                textSize = 12f
                setTextColor(Color.argb(150, 255, 255, 255))
                gravity = Gravity.CENTER_VERTICAL
                includeFontPadding = false
                typeface = AppFontManager.bold(this@MainActivity)
            }.also { tv ->
                listContainer.addView(
                    tv,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (18 * density).toInt(),
                    ).apply {
                        topMargin = (topMarginDp * density).toInt()
                        bottomMargin = (6 * density).toInt()
                        marginStart = (12 * density).toInt()
                    },
                )
            }
        }

        data class FontRowWidgets(
            val row: LinearLayout,
            val checkView: TextView,
            val labelView: TextView,
        )

        val jpHeader = createSectionHeader(getString(R.string.font_section_japanese), topMarginDp = 0)
        val jpRows = LinkedHashMap<JapaneseFont, FontRowWidgets>()
        val enRows = LinkedHashMap<EnglishFont, FontRowWidgets>()
        lateinit var enHeader: TextView

        fun styleRowSelected(widgets: FontRowWidgets, selected: Boolean, typeface: android.graphics.Typeface) {
            widgets.row.background = makeRowBackground(if (selected) Color.rgb(50, 54, 65) else null)
            widgets.checkView.text = if (selected) "✓" else ""
            widgets.labelView.setTextColor(if (selected) Color.WHITE else Color.argb(215, 255, 255, 255))
            widgets.labelView.typeface = typeface
        }

        refreshFontPopupState = { allowBlockingLoad ->
            val activeJp = AppFontManager.getJapaneseFont(this)
            val activeEn = AppFontManager.getEnglishFont(this)
            val activeWeight = AppFontManager.getFontWeight(this)
            rebuildPopupExtraAxesIfNeeded(activeEn)
            val reg = AppFontManager.regular(this)
            val bld = AppFontManager.bold(this)
            previewHeading.typeface = bld
            previewBody.typeface = reg
            resetBtn.typeface = reg
            resetBtn.visibility = if (AppFontManager.hasCustomParameters(this, activeEn)) {
                View.VISIBLE
            } else {
                View.GONE
            }
            weightHeader.typeface = bld
            weightValueView.typeface = reg
            weightValueView.text = activeWeight.toString()
            if (weightSlider.value != activeWeight) {
                weightSlider.value = activeWeight
            }
            for (axisRow in extraAxisRows) {
                val currentVal = AppFontManager.getAxisValue(this, activeEn, axisRow.spec)
                axisRow.headerView.typeface = bld
                axisRow.valueView.typeface = reg
                axisRow.valueView.text = currentVal.toString()
                if (axisRow.slider.value != currentVal) {
                    axisRow.slider.value = currentVal
                }
            }
            jpHeader.typeface = bld
            enHeader.typeface = bld
            for ((font, widgets) in jpRows) {
                val sel = font == activeJp
                val tf = if (font == JapaneseFont.SYSTEM) {
                    if (sel) bld else reg
                } else if (allowBlockingLoad) {
                    AppFontManager.previewJapanese(this, font, bold = sel)
                } else {
                    AppFontManager.getCachedJapanesePreview(font, bold = sel) ?: if (sel) bld else reg
                }
                styleRowSelected(widgets, sel, tf)
            }
            for ((font, widgets) in enRows) {
                val sel = font == activeEn
                val tf = if (font == EnglishFont.SYSTEM) {
                    if (sel) bld else reg
                } else if (allowBlockingLoad) {
                    AppFontManager.previewEnglish(this, font, bold = sel)
                } else {
                    AppFontManager.getCachedEnglishPreview(font, bold = sel) ?: if (sel) bld else reg
                }
                styleRowSelected(widgets, sel, tf)
            }
        }

        val optionRowHeightPx = (40 * density).toInt()
        fun addOptionRow(
            label: String,
            firstInSection: Boolean,
            initialTypeface: android.graphics.Typeface,
            onClick: () -> Unit,
        ): FontRowWidgets {
            val checkView = TextView(this).apply {
                textSize = 14f
                setTextColor(Color.WHITE)
                includeFontPadding = false
                gravity = Gravity.CENTER
            }
            val labelView = TextView(this).apply {
                text = label
                textSize = 14f
                includeFontPadding = false
                typeface = initialTypeface
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            AppFontManager.markSkipGlobalFont(labelView)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (12 * density).toInt(),
                    0,
                    (12 * density).toInt(),
                    0,
                )
                addView(
                    checkView,
                    LinearLayout.LayoutParams((20 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = (6 * density).toInt()
                    },
                )
                addView(
                    labelView,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                setOnClickListener {
                    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    onClick()
                }
            }
            listContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    optionRowHeightPx,
                ).apply {
                    if (!firstInSection) topMargin = (4 * density).toInt()
                },
            )
            return FontRowWidgets(row, checkView, labelView)
        }

        val initialJp = AppFontManager.getJapaneseFont(this)
        val initialEn = AppFontManager.getEnglishFont(this)
        val initReg = AppFontManager.regular(this)
        val initBold = AppFontManager.bold(this)

        JapaneseFont.entries.forEachIndexed { idx, font ->
            val sel = font == initialJp
            val tf = if (font == JapaneseFont.SYSTEM) {
                if (sel) initBold else initReg
            } else {
                AppFontManager.getCachedJapanesePreview(font, bold = sel) ?: if (sel) initBold else initReg
            }
            val widgets = addOptionRow(
                label = font.label(this),
                firstInSection = idx == 0,
                initialTypeface = tf,
            ) {
                AppFontManager.setJapaneseFont(this, font)
                applyGlobalFonts()
                refreshFontPopupState(false)
            }
            styleRowSelected(widgets, sel, tf)
            jpRows[font] = widgets
        }

        enHeader = createSectionHeader(getString(R.string.font_section_english), topMarginDp = 18)

        EnglishFont.entries.forEachIndexed { idx, font ->
            val sel = font == initialEn
            val tf = if (font == EnglishFont.SYSTEM) {
                if (sel) initBold else initReg
            } else {
                AppFontManager.getCachedEnglishPreview(font, bold = sel) ?: if (sel) initBold else initReg
            }
            val widgets = addOptionRow(
                label = font.label(this),
                firstInSection = idx == 0,
                initialTypeface = tf,
            ) {
                AppFontManager.setEnglishFont(this, font)
                applyGlobalFonts()
                refreshFontPopupState(false)
            }
            styleRowSelected(widgets, sel, tf)
            enRows[font] = widgets
        }

        // Pre-warm font previews off the main thread so popup opens instantaneously.
        lifecycleScope.launch(Dispatchers.Default) {
            val loadedEn = EnglishFont.entries
                .filter { it != EnglishFont.SYSTEM }
                .associateWith { f ->
                    AppFontManager.previewEnglish(this@MainActivity, f, bold = false) to
                        AppFontManager.previewEnglish(this@MainActivity, f, bold = true)
                }
            val loadedJp = JapaneseFont.entries
                .filter { it != JapaneseFont.SYSTEM }
                .associateWith { f ->
                    AppFontManager.previewJapanese(this@MainActivity, f, bold = false) to
                        AppFontManager.previewJapanese(this@MainActivity, f, bold = true)
                }
            withContext(Dispatchers.Main) {
                if (fontDropdownPopup?.isShowing == true) {
                    val activeEn = AppFontManager.getEnglishFont(this@MainActivity)
                    for ((font, pair) in loadedEn) {
                        val widgets = enRows[font] ?: continue
                        widgets.labelView.typeface = if (font == activeEn) pair.second else pair.first
                    }
                    val activeJp = AppFontManager.getJapaneseFont(this@MainActivity)
                    for ((font, pair) in loadedJp) {
                        val widgets = jpRows[font] ?: continue
                        widgets.labelView.typeface = if (font == activeJp) pair.second else pair.first
                    }
                }
            }
        }

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val margin = (14 * density).toInt()
        val maxCardW = (screenW - margin * 2).coerceAtLeast(1)
        val maxCardH = (screenH * 0.78f).toInt().coerceAtLeast(1)
        val cardW = (284 * density).toInt().coerceAtMost(maxCardW)

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(
                listContainer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val cardCornerRadius = 20f * density
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cardCornerRadius
            setColor(Color.rgb(32, 35, 42))
        }
        val card = FrameLayout(this).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cardCornerRadius)
                }
            }
            clipToOutline = true
            addView(
                scroll,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        rebuildPopupExtraAxesIfNeeded(initialEn)
        resetBtn.visibility = if (AppFontManager.hasCustomParameters(this, initialEn)) {
            View.VISIBLE
        } else {
            View.GONE
        }

        card.measure(
            View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxCardH, View.MeasureSpec.AT_MOST),
        )
        val cardH = card.measuredHeight.coerceAtMost(maxCardH)

        val loc = IntArray(2)
        topBarContainer.getLocationOnScreen(loc)
        val targetX = (loc[0] + topBarContainer.width - cardW)
            .coerceIn(margin, (screenW - cardW - margin).coerceAtLeast(margin))
        val targetY = (loc[1] + topBarContainer.height + (10 * density).toInt())
            .coerceAtMost((screenH - cardH - margin).coerceAtLeast(margin))

        val popup = PopupWindow(card, cardW, cardH, true).apply {
            setBackgroundDrawable(cardBg)
            isOutsideTouchable = true
            elevation = 24f * density
            setOnDismissListener {
                if (fontDropdownPopup === this) {
                    fontDropdownPopup = null
                }
            }
        }
        onPopupLayoutChanged = {
            if (popup.isShowing) {
                card.measure(
                    View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(maxCardH, View.MeasureSpec.AT_MOST),
                )
                val nextH = card.measuredHeight.coerceAtMost(maxCardH)
                val nextY = (loc[1] + topBarContainer.height + (10 * density).toInt())
                    .coerceAtMost((screenH - nextH - margin).coerceAtLeast(margin))
                popup.update(targetX, nextY, cardW, nextH)
            }
        }
        fontDropdownPopup = popup
        fontSwitchView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        popup.showAtLocation(window.decorView, Gravity.NO_GRAVITY, targetX, targetY)
    }

    private fun refreshModelSwitchLabel(dropdownOpen: Boolean = false) {
        val label = screenAgentController.getSelectedModel()?.resolvedLabel() ?: getString(R.string.model_not_set)
        val arrow = if (dropdownOpen) "▴" else "▾"
        modelSwitchView.text = "$label $arrow"
    }

    private fun showModelDropdown() {
        modelDropdownPopup?.let { existing ->
            if (existing.isShowing) {
                existing.dismiss()
                return
            }
        }
        fontDropdownPopup?.dismiss()

        val models = screenAgentController.listModels()
        if (models.isEmpty()) {
            showModelConfigDialog(existing = null)
            return
        }

        val density = resources.displayMetrics.density
        val current = screenAgentController.getSelectedModel()
        lateinit var popup: PopupWindow

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(
                (10 * density).toInt(),
                (10 * density).toInt(),
                (10 * density).toInt(),
                (10 * density).toInt(),
            )
        }

        fun makeRowBackground(fillColor: Int?): RippleDrawable {
            val content = fillColor?.let { color ->
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(color)
                }
            }
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.WHITE)
            }
            return RippleDrawable(
                ColorStateList.valueOf(Color.argb(56, 255, 255, 255)),
                content,
                mask,
            )
        }

        val labelViews = mutableListOf<TextView>()
        models.forEachIndexed { index, model ->
            val isSelected = model.id == current?.id
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (12 * density).toInt(),
                    (9 * density).toInt(),
                    (6 * density).toInt(),
                    (9 * density).toInt(),
                )
                background = makeRowBackground(if (isSelected) Color.rgb(50, 54, 65) else null)
                val checkView = TextView(this@MainActivity).apply {
                    text = if (isSelected) "✓" else ""
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                }
                val labelView = TextView(this@MainActivity).apply {
                    text = if (model.reasoningEffort.isNotEmpty()) {
                        "${model.resolvedLabel()} · ${model.reasoningEffort}"
                    } else {
                        model.resolvedLabel()
                    }
                    textSize = 14f
                    setTextColor(if (isSelected) Color.WHITE else Color.argb(215, 255, 255, 255))
                    setTypeface(null, if (isSelected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                labelViews.add(labelView)
                val editBtn = TextView(this@MainActivity).apply {
                    text = getString(R.string.model_edit)
                    textSize = 12f
                    setTextColor(Color.argb(165, 255, 255, 255))
                    setPadding(
                        (10 * density).toInt(),
                        (6 * density).toInt(),
                        (10 * density).toInt(),
                        (6 * density).toInt(),
                    )
                    background = makeRowBackground(fillColor = null)
                    setOnClickListener {
                        popup.dismiss()
                        showModelConfigDialog(existing = model)
                    }
                }
                addView(
                    checkView,
                    LinearLayout.LayoutParams((20 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = (6 * density).toInt()
                    },
                )
                addView(
                    labelView,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = (8 * density).toInt()
                    },
                )
                addView(
                    editBtn,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
                )
                setOnClickListener {
                    screenAgentController.setSelectedModelId(model.id)
                    modelSwitchView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    popup.dismiss()
                    refreshModelSwitchLabel(dropdownOpen = false)
                }
                setOnLongClickListener {
                    performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    popup.dismiss()
                    showModelConfigDialog(existing = model)
                    true
                }
            }
            listContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) topMargin = (4 * density).toInt()
                },
            )
        }

        val addModelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (12 * density).toInt(),
                (11 * density).toInt(),
                (14 * density).toInt(),
                (11 * density).toInt(),
            )
            background = makeRowBackground(fillColor = null)
            val labelView = TextView(this@MainActivity).apply {
                text = getString(R.string.model_add)
                textSize = 13f
                setTextColor(Color.argb(190, 255, 255, 255))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(
                labelView,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = (26 * density).toInt()
                },
            )
            setOnClickListener {
                popup.dismiss()
                showModelConfigDialog(existing = null)
            }
        }
        listContainer.addView(
            addModelRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (16 * density).toInt()
            },
        )

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val margin = (14 * density).toInt()
        val maxCardW = (screenW - margin * 2).coerceAtLeast(1)
        val maxCardH = (screenH * 0.55f).toInt().coerceAtLeast(1)
        val minCardW = (248 * density).toInt().coerceAtMost(maxCardW)

        AppFontManager.applyToTree(listContainer)

        // Measure intrinsic content width before stretching labels across cardW.
        listContainer.measure(
            View.MeasureSpec.makeMeasureSpec(maxCardW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(maxCardH, View.MeasureSpec.AT_MOST),
        )
        val cardW = listContainer.measuredWidth.coerceIn(minCardW, maxCardW)
        for (tv in labelViews) {
            (tv.layoutParams as LinearLayout.LayoutParams).apply {
                width = 0
                weight = 1f
            }
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(
                listContainer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val cardCornerRadius = 18f * density
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cardCornerRadius
            setColor(Color.rgb(32, 35, 42))
        }
        val card = FrameLayout(this).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cardCornerRadius)
                }
            }
            clipToOutline = true
            addView(
                scroll,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        card.measure(
            View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxCardH, View.MeasureSpec.AT_MOST),
        )
        val cardH = card.measuredHeight.coerceAtMost(maxCardH)

        val loc = IntArray(2)
        modelSwitchView.getLocationOnScreen(loc)
        val targetX = (loc[0] + modelSwitchView.width - cardW).coerceIn(margin, (screenW - cardW - margin).coerceAtLeast(margin))
        val targetY = (loc[1] + modelSwitchView.height + (10 * density).toInt())
            .coerceAtMost((screenH - cardH - margin).coerceAtLeast(margin))

        popup = PopupWindow(card, cardW, cardH, true).apply {
            setBackgroundDrawable(cardBg)
            isOutsideTouchable = true
            elevation = 24f * density
            setOnDismissListener {
                if (modelDropdownPopup === this) {
                    modelDropdownPopup = null
                }
                refreshModelSwitchLabel(dropdownOpen = false)
            }
        }
        modelDropdownPopup = popup
        refreshModelSwitchLabel(dropdownOpen = true)
        modelSwitchView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        popup.showAtLocation(window.decorView, Gravity.NO_GRAVITY, targetX, targetY)
    }

    private fun showModelConfigDialog(
        existing: AgentModelConfig? = null,
        onSaved: (() -> Unit)? = null,
    ) {
        ModelConfigDialog.show(
            context = this,
            existing = existing,
            onSaveModel = { config ->
                screenAgentController.upsertModel(config, select = true)
            },
            onDeleteModel = { id ->
                screenAgentController.deleteModel(id)
            },
            onChanged = {
                refreshModelSwitchLabel(dropdownOpen = false)
                onSaved?.invoke()
            },
        )
    }

    private fun startAgentPushToTalk(pointerId: Int) {
        if (!ScreenAgentAccessibilityService.isConnected()) {
            android.widget.Toast.makeText(
                this,
                "「Voice Launcher Screen Agent」をオンにしてね",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            return
        }
        val selected = screenAgentController.getSelectedModel()
        if (selected == null || !selected.isConfigured) {
            showModelConfigDialog(existing = selected)
            return
        }

        stopListening()
        screenAgentController.cancelActive()
        agentJob?.cancel()
        agentJob = null
        ScreenAgentAccessibilityService.instance?.hideAgentOverlay()

        val speakerActive = isSpeakerPlayingMedia()
        if (speakerActive) {
            requestSpeakerDucking()
        }

        agentPttActive = true
        agentPttPointerId = pointerId
        agentPttHeld.set(true)
        suppressSwipeUntilDown = true

        micButtonView.visibility = View.GONE
        voiceWaveView.setListening(true)
        updateStatus("話して離すと送信")

        listeningJob = lifecycleScope.launch {
            val thisJob = coroutineContext[Job]
            var recognizedPrompt = ""
            try {
                recognizedPrompt = speechRecognizer.recordFreeformPushToTalk(
                    isHeld = { agentPttHeld.get() },
                    useVoiceCommunication = speakerActive,
                    onAudioBands = { bands ->
                        if (agentPttHeld.get()) {
                            voiceWaveView.updateLevels(bands)
                        }
                    },
                    onRecordingStopped = {
                        runOnUiThread {
                            if (listeningJob === thisJob) {
                                abandonSpeakerDucking()
                                if (agentPttActive) {
                                    agentPttActive = false
                                    agentPttPointerId = MotionEvent.INVALID_POINTER_ID
                                    agentPttHeld.set(false)
                                    window.decorView.performHapticFeedback(
                                        android.view.HapticFeedbackConstants.CLOCK_TICK,
                                    )
                                    voiceWaveView.setListening(false)
                                    updateStatus("認識中…")
                                }
                            }
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "Agent push-to-talk failed", t)
            } finally {
                if (listeningJob === thisJob) {
                    listeningJob = null
                    agentPttActive = false
                    agentPttPointerId = MotionEvent.INVALID_POINTER_ID
                    agentPttHeld.set(false)
                    abandonSpeakerDucking()
                    voiceWaveView.setListening(false)
                    updateMicIdleButtonVisibility()
                    if (recognizedPrompt.isBlank() && agentJob?.isActive != true) {
                        updateStatus("")
                    }
                }
            }
            if (recognizedPrompt.isNotBlank()) {
                runScreenAgent(recognizedPrompt)
            }
        }
    }

    private fun finishAgentPushToTalk() {
        if (!agentPttActive) return
        agentPttActive = false
        agentPttPointerId = MotionEvent.INVALID_POINTER_ID
        agentPttHeld.set(false)
        window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        voiceWaveView.setListening(false)
        updateStatus("認識中…")
    }

    private fun cancelAgentPushToTalk() {
        if (!agentPttActive) return
        stopListening()
    }

    private fun runScreenAgent(prompt: String) {
        agentJob?.cancel()
        val selectedModel = screenAgentController.getSelectedModel()
        val modelLabel = selectedModel?.resolvedLabel() ?: "API"
        agentJob = agentScope.launch {
            val a11y = ScreenAgentAccessibilityService.instance
            a11y?.showAgentOverlay("$modelLabel · 準備中…") {
                screenAgentController.cancelActive()
                agentJob?.cancel()
                a11y.hideAgentOverlay()
            }
            var keepBottomOverlay = false
            try {
                updateStatus("$modelLabel · 準備中…")
                val result = screenAgentController.runGoal(prompt) { stepStatus ->
                    val label = "$modelLabel · $stepStatus"
                    a11y?.updateAgentOverlay(label)
                    runOnUiThread { updateStatus(label) }
                }
                if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                    runCatching {
                        val payload = org.json.JSONObject().apply {
                            put("ts", System.currentTimeMillis())
                            put("prompt", prompt)
                            put("model", selectedModel?.modelId.orEmpty())
                            put("success", result.success)
                            put("steps", result.steps)
                            put("message", result.message)
                            if (result.answer != null) {
                                put("answer", result.answer)
                            }
                        }
                        File(filesDir, "last_e2e_result.json").writeText(payload.toString())
                    }
                }
                updateStatus("")
                when {
                    result.success && !result.answer.isNullOrBlank() -> {
                        val activeA11y = ScreenAgentAccessibilityService.instance
                        if (activeA11y != null) {
                            keepBottomOverlay = true
                            activeA11y.hideAgentOverlay(dismissBottomOverlay = false)
                            activeA11y.showAgentResult(result.answer)
                        } else {
                            android.widget.Toast.makeText(
                                applicationContext,
                                result.answer,
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                    result.success || result.cancelledByUser -> {
                        android.widget.Toast.makeText(
                            applicationContext,
                            result.message,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                    else -> {
                        val reason = result.message.trim()
                            .ifEmpty { getString(R.string.agent_failure_default_reason) }
                        val activeA11y = ScreenAgentAccessibilityService.instance
                        if (activeA11y != null) {
                            keepBottomOverlay = true
                            activeA11y.hideAgentOverlay(dismissBottomOverlay = false)
                            activeA11y.showAgentFailure(reason)
                        } else {
                            android.widget.Toast.makeText(
                                applicationContext,
                                reason,
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
            } catch (e: CancellationException) {
                updateStatus("")
                android.widget.Toast.makeText(
                    applicationContext,
                    getString(R.string.agent_stopped_toast),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "ScreenAgent failed", t)
                updateStatus("")
                val reason = t.message?.trim().orEmpty()
                    .ifEmpty { getString(R.string.agent_failure_default_reason) }
                val activeA11y = ScreenAgentAccessibilityService.instance
                if (activeA11y != null) {
                    keepBottomOverlay = true
                    activeA11y.hideAgentOverlay(dismissBottomOverlay = false)
                    activeA11y.showAgentFailure(reason)
                } else {
                    android.widget.Toast.makeText(
                        applicationContext,
                        reason,
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            } finally {
                (ScreenAgentAccessibilityService.instance ?: a11y)
                    ?.hideAgentOverlay(dismissBottomOverlay = !keepBottomOverlay)
            }
        }
    }

    private fun stopListening() {
        agentPttActive = false
        agentPttPointerId = MotionEvent.INVALID_POINTER_ID
        agentPttHeld.set(false)
        listeningJob?.cancel()
        listeningJob = null
        abandonSpeakerDucking()
        voiceWaveView.setListening(false)
        updateMicIdleButtonVisibility()
        if (agentJob?.isActive != true) {
            updateStatus("")
        }
    }

    private fun updateStatus(text: String) {
        statusView.text = text
    }

    companion object {
        private const val TAG = "VoiceLauncher"
        private const val EXTRA_DEBUG_PROMPT = "dev.voicelauncher.EXTRA_DEBUG_PROMPT"
        private const val EXTRA_DEBUG_MODEL = "dev.voicelauncher.EXTRA_DEBUG_MODEL"
        private const val EXTRA_DEBUG_STOP = "dev.voicelauncher.EXTRA_DEBUG_STOP"
        private const val EXTRA_DEBUG_RESULT = "dev.voicelauncher.EXTRA_DEBUG_RESULT"
        private const val EXTRA_DEBUG_CHOICE_QUESTION = "dev.voicelauncher.EXTRA_DEBUG_CHOICE_QUESTION"
        private const val EXTRA_DEBUG_CHOICE_OPTIONS = "dev.voicelauncher.EXTRA_DEBUG_CHOICE_OPTIONS"
        private const val PREFS_PINNED = "voice_launcher_pinned"
        private const val KEY_PINNED = "pinned_packages"
        private const val MIN_TRIE_LOG_PROB = -1.50f
        private const val LOW_MARGIN_LOG_PROB = -1.05f
        private const val LOW_MARGIN_THRESHOLD = 0.20f
        private const val FUSION_STRONG_MARGIN = 1.00f
        private const val FUSION_MIN_LOG_PROB = -2.50f
        private const val DUR_UPPER_GREY_ZONE_LOG_PROB = -0.80f
        private const val MIN_DUR_MS_PER_UNIT = 70.0
        private const val MAX_DUR_MS_PER_UNIT = 180.0
        private const val MAX_PICKER_CANDIDATES = 3
    }
}
