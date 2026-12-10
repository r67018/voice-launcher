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
import android.graphics.drawable.ColorDrawable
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
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private lateinit var statusView: TextView
    private lateinit var voiceWaveView: VoiceWaveView
    private lateinit var micButtonView: View
    private lateinit var modelSwitchView: TextView
    private lateinit var pinnedContainer: LinearLayout
    private lateinit var appDrawerView: AppDrawerView
    private lateinit var pickerContainer: LinearLayout
    private lateinit var languageProfile: LanguageProfile
    private lateinit var speechRecognizer: LocalSpeechRecognizer
    private lateinit var appMatcher: AppMatcher
    private lateinit var monochromeIconRenderer: MonochromeIconRenderer
    private lateinit var screenAgentController: ScreenAgentController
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
            setOnClickListener {
                if (modelsReady && !appDrawerView.isOpen && pickerContainer.visibility != View.VISIBLE) {
                    startListening()
                }
            }
            setOnLongClickListener {
                if (modelsReady && !appDrawerView.isOpen && pickerContainer.visibility != View.VISIBLE) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    startAgentListening()
                    true
                } else {
                    false
                }
            }
        }

        modelSwitchView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.argb(190, 255, 255, 255))
            setPadding(
                (12 * density).toInt(),
                (6 * density).toInt(),
                (12 * density).toInt(),
                (6 * density).toInt(),
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16 * density
                setColor(Color.argb(42, 255, 255, 255))
            }
            setOnClickListener {
                cycleAgentModel()
            }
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
            setPadding(64, 48, 64, 48)
        }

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
            onDismiss = {
                closeAppDrawer()
            },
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
                modelSwitchView,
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

        languageProfile = LanguageProfileRegistry.resolve(this)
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
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            } ?: return

            if (!vibrator.hasVibrator()) return

            // Custom-tuned PWLE v2 low-frequency sink haptic: 95Hz -> 55Hz, 50% amplitude, 90ms total (58ms body + 32ms decay).
            val pwleEffect = runCatching {
                val builderClass = Class.forName("android.os.VibrationEffect\$WaveformEnvelopeBuilder")
                val builder = builderClass.getDeclaredConstructor().newInstance()
                val setInitFreq = builderClass.getMethod("setInitialFrequencyHz", Float::class.javaPrimitiveType)
                val addCp = builderClass.getMethod(
                    "addControlPoint",
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Long::class.javaPrimitiveType,
                )
                val build = builderClass.getMethod("build")
                setInitFreq.invoke(builder, 95f)
                addCp.invoke(builder, 0.50f, 55f, 58L)
                addCp.invoke(builder, 0.0f, 55f, 32L)
                build.invoke(builder) as? VibrationEffect
            }.getOrNull()

            if (pwleEffect != null) {
                vibrator.vibrate(pwleEffect)
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD)
            ) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.50f)
                    .compose()
                vibrator.vibrate(effect)
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
            } else {
                vibrator.vibrate(VibrationEffect.createOneShot(32L, 140))
            }
        }
    }

    private fun showPinMenu(app: LaunchableApp, touchRawX: Float, touchRawY: Float) {
        playHeavyThudHaptic()
        val density = resources.displayMetrics.density
        val pinned = isAppPinned(app.packageName)
        lateinit var popup: PopupWindow

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18f * density
                setColor(Color.rgb(28, 28, 30))
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.argb(40, 255, 255, 255))
            }
            setPadding(
                (20 * density).toInt(),
                (18 * density).toInt(),
                (20 * density).toInt(),
                (12 * density).toInt(),
            )
            minimumWidth = (240 * density).toInt()
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, (14 * density).toInt())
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
        card.addView(header)

        val selectableBg = TypedValue().also { tv ->
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        }.resourceId
        val itemColor = Color.argb(240, 255, 255, 255)
        val menuIconSize = (20 * density).toInt()

        fun createMenuRow(iconRes: Int, label: String, onClick: () -> Unit): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (8 * density).toInt(),
                    (14 * density).toInt(),
                    (8 * density).toInt(),
                    (14 * density).toInt(),
                )
                if (selectableBg != 0) setBackgroundResource(selectableBg)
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
                ),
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
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = 16f * density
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
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!appDrawerView.isOpen && pickerContainer.visibility != View.VISIBLE) {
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
        }
    }

    override fun onPause() {
        super.onPause()
        stopListening()
    }

    override fun onDestroy() {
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
                updateStatus("Loading Cohere Transcribe 2 Nano...")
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
        bgColor: Int,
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
            background = createRoundedRipple(16f * density, fillColor = bgColor)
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
        val topCandidates = suggested.take(MAX_PICKER_CANDIDATES)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 120, 0, 0)
        }
        val scroll = ScrollView(this).apply {
            addView(listContainer)
        }
        pickerContainer.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 20 },
        )

        val density = resources.displayMetrics.density
        val searchBox = EditText(this).apply {
            hint = "見つからない場合はアプリ名で検索..."
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * density
                setColor(Color.rgb(34, 34, 34))
            }
            textSize = 15f
            setSingleLine(true)
            setPadding(36, 22, 36, 22)
        }
        pickerContainer.addView(
            searchBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 20 },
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

            for (app in appsToShow) {
                val btn = createCandidateRow(app, Color.rgb(28, 28, 28)) {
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
                    ).apply { bottomMargin = 16 },
                )
            }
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
            setTextColor(Color.GRAY)
            textSize = 15f
            gravity = Gravity.CENTER
            text = "[ キャンセル ]"
            setPadding(32, 24, 32, 24)
            setOnClickListener {
                hideCandidatePicker()
                updateMicIdleButtonVisibility()
            }
        }
        pickerContainer.addView(cancelBtn)
        pickerContainer.visibility = View.VISIBLE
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
        val topCandidates = candidates.take(MAX_PICKER_CANDIDATES)

        for (app in topCandidates) {
            val btn = createCandidateRow(app, Color.rgb(34, 34, 34)) {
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
                ).apply { bottomMargin = 20 },
            )
        }

        val cancelBtn = TextView(this).apply {
            setTextColor(Color.GRAY)
            textSize = 14f
            gravity = Gravity.CENTER
            text = "[ キャンセル ]"
            setPadding(32, 24, 32, 24)
            setOnClickListener {
                hideCandidatePicker()
                updateMicIdleButtonVisibility()
            }
        }
        pickerContainer.addView(cancelBtn)
        pickerContainer.visibility = View.VISIBLE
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

    private fun refreshModelSwitchLabel() {
        val current = screenAgentController.findAgentModelFile()
        modelSwitchView.text = screenAgentController.formatModelDisplayName(current)
    }

    private fun cycleAgentModel() {
        val models = screenAgentController.listAgentModels()
        if (models.isEmpty()) {
            refreshModelSwitchLabel()
            android.widget.Toast.makeText(this, "LLMモデル(.gguf)が見つかりません", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        if (models.size == 1) {
            screenAgentController.setSelectedModelName(models[0].name)
            refreshModelSwitchLabel()
            android.widget.Toast.makeText(
                this,
                "現在のモデル: ${screenAgentController.formatModelDisplayName(models[0])}（他モデル転送中かも）",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val saved = screenAgentController.getSelectedModelName()
        val idx = models.indexOfFirst { it.name == saved }.let { if (it >= 0) it else 0 }
        val next = models[(idx + 1) % models.size]
        screenAgentController.setSelectedModelName(next.name)
        modelSwitchView.text = screenAgentController.formatModelDisplayName(next)
        modelSwitchView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun startAgentListening() {
        if (!ScreenAgentAccessibilityService.isConnected()) {
            android.widget.Toast.makeText(
                this,
                "「Voice Launcher Screen Agent」をONにしてください",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            return
        }
        if (screenAgentController.findAgentModelFile() == null) {
            android.widget.Toast.makeText(
                this,
                "エージェント用LLMモデル(.gguf)が見つかりません",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            return
        }

        stopListening()
        agentJob?.cancel()
        agentJob = null

        micButtonView.visibility = View.GONE
        voiceWaveView.visibility = View.VISIBLE
        voiceWaveView.setListening(true)
        updateStatus("指示を話してください…")

        listeningJob = lifecycleScope.launch {
            try {
                speechRecognizer.listenFreeform(
                    onAudioBands = { bands -> voiceWaveView.updateLevels(bands) },
                ).collect { prompt ->
                    stopListening()
                    if (prompt.isNotBlank()) {
                        runScreenAgent(prompt)
                    } else {
                        updateStatus("")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "Agent freeform listening failed", t)
                stopListening()
                updateStatus("")
            }
        }
    }

    private fun runScreenAgent(prompt: String) {
        agentJob?.cancel()
        val modelLabel = screenAgentController.formatModelDisplayName(screenAgentController.findAgentModelFile())
        agentJob = agentScope.launch {
            val a11y = ScreenAgentAccessibilityService.instance
            a11y?.showAgentOverlay("$modelLabel · 準備中…") {
                a11y.hideAgentOverlay()
                dev.voicelauncher.agent.LlamaEngine.cancelActive()
                agentJob?.cancel()
            }
            try {
                updateStatus("$modelLabel · 準備中…")
                val result = screenAgentController.runGoal(prompt) { stepStatus ->
                    val label = "$modelLabel · $stepStatus"
                    a11y?.updateAgentOverlay(label)
                    runOnUiThread { updateStatus(label) }
                }
                updateStatus("")
                android.widget.Toast.makeText(
                    applicationContext,
                    result.message,
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            } catch (e: CancellationException) {
                updateStatus("")
                android.widget.Toast.makeText(
                    applicationContext,
                    "操作を停止しました",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "ScreenAgent failed", t)
                updateStatus("")
                android.widget.Toast.makeText(
                    applicationContext,
                    "エラー: ${t.message}",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            } finally {
                a11y?.hideAgentOverlay()
            }
        }
    }

    private fun stopListening() {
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
