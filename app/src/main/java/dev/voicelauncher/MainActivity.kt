package dev.voicelauncher

import android.Manifest
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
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
import dev.voicelauncher.lang.LanguageProfile
import dev.voicelauncher.lang.LanguageProfileRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private lateinit var statusView: TextView
    private lateinit var voiceWaveView: VoiceWaveView
    private lateinit var micButtonView: View
    private lateinit var pinnedContainer: LinearLayout
    private lateinit var appDrawerView: AppDrawerView
    private lateinit var pickerContainer: LinearLayout
    private lateinit var languageProfile: LanguageProfile
    private lateinit var speechRecognizer: LocalSpeechRecognizer
    private lateinit var appMatcher: AppMatcher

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
        }
    }
    private var isPreparing = false
    private var manualMicOverride = false
    private var manualMicPaused = false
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
                manualMicPaused = true
                manualMicOverride = false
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
                if (modelsReady) {
                    manualMicPaused = false
                    manualMicOverride = true
                    startListening()
                }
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

        val hapticBtnSizePx = (44 * density).toInt()
        val hapticIconPadPx = (10 * density).toInt()
        val hapticCompareButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_vibration)
            setColorFilter(Color.argb(215, 255, 255, 255))
            setPadding(hapticIconPadPx, hapticIconPadPx, hapticIconPadPx, hapticIconPadPx)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(32, 255, 255, 255))
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.argb(45, 255, 255, 255))
            }
            contentDescription = "Compare haptics"
            setOnClickListener {
                showHapticCompareDialog()
            }
        }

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
                hapticCompareButton,
                FrameLayout.LayoutParams(
                    hapticBtnSizePx,
                    hapticBtnSizePx,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    val statusBarRes = resources.getIdentifier("status_bar_height", "dimen", "android")
                    val statusBarPx = if (statusBarRes > 0) resources.getDimensionPixelSize(statusBarRes) else (28 * density).toInt()
                    topMargin = statusBarPx + (12 * density).toInt()
                    marginEnd = (16 * density).toInt()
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
                appDrawerView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            setOnClickListener {
                if (modelsReady && !appDrawerView.isOpen && pickerContainer.visibility != View.VISIBLE && listeningJob?.isActive != true) {
                    manualMicPaused = false
                    manualMicOverride = true
                    startListening()
                }
            }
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
                            startOrPauseForSpeaker()
                        }
                    }
                }
            },
        )

        languageProfile = LanguageProfileRegistry.resolve(this)
        speechRecognizer = LocalSpeechRecognizer(this)
        speechRecognizer.language = languageProfile.recognizerLanguage
        appMatcher = AppMatcher(this, languageProfile)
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
        HapticPresets.playSelected(this)
    }

    private fun showHapticCompareDialog() {
        val density = resources.displayMetrics.density
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        var selectedId = HapticPresets.getSelectedId(this)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 22f * density
                setColor(Color.rgb(22, 22, 24))
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.argb(42, 255, 255, 255))
            }
            setPadding(
                (18 * density).toInt(),
                (18 * density).toInt(),
                (18 * density).toInt(),
                (16 * density).toInt(),
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((4 * density).toInt(), 0, (4 * density).toInt(), (4 * density).toInt())
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleText = TextView(this).apply {
            text = "バイブレーション比較"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val hintText = TextView(this).apply {
            text = "タップで試聴＆そのまま適用"
            setTextColor(Color.argb(150, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, (2 * density).toInt(), 0, 0)
        }
        titleCol.addView(titleText)
        titleCol.addView(hintText)
        headerRow.addView(
            titleCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )

        val closeBtn = TextView(this).apply {
            text = "閉じる"
            setTextColor(Color.argb(210, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(
                (12 * density).toInt(),
                (6 * density).toInt(),
                (12 * density).toInt(),
                (6 * density).toInt(),
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.argb(28, 255, 255, 255))
            }
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(closeBtn)
        card.addView(headerRow)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (12 * density).toInt(), 0, (4 * density).toInt())
        }

        val rowUpdaters = mutableListOf<() -> Unit>()

        HapticPresets.all.forEach { preset ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (14 * density).toInt(),
                    (12 * density).toInt(),
                    (14 * density).toInt(),
                    (12 * density).toInt(),
                )
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val nameView = TextView(this).apply {
                text = preset.title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            }
            val descView = TextView(this).apply {
                text = preset.subtitle
                setTextColor(Color.argb(155, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, (2 * density).toInt(), 0, 0)
            }
            textCol.addView(nameView)
            textCol.addView(descView)
            row.addView(
                textCol,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * density).toInt()
                },
            )

            val badgeView = TextView(this).apply {
                text = "使用中"
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(
                    (9 * density).toInt(),
                    (4 * density).toInt(),
                    (9 * density).toInt(),
                    (4 * density).toInt(),
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(Color.WHITE)
                }
            }
            row.addView(badgeView)

            val updateRowVisual = {
                val active = (preset.id == selectedId)
                row.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 14f * density
                    setColor(if (active) Color.argb(42, 255, 255, 255) else Color.argb(16, 255, 255, 255))
                    setStroke(
                        (1 * density).toInt().coerceAtLeast(1),
                        if (active) Color.argb(180, 255, 255, 255) else Color.argb(24, 255, 255, 255),
                    )
                }
                nameView.typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                badgeView.visibility = if (active) View.VISIBLE else View.GONE
            }
            rowUpdaters += updateRowVisual
            updateRowVisual()

            row.setOnClickListener {
                selectedId = preset.id
                HapticPresets.setSelectedId(this, preset.id)
                HapticPresets.play(this, preset.id)
                rowUpdaters.forEach { it() }
            }

            listContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = (8 * density).toInt()
                },
            )
        }

        val scrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            addView(listContainer)
        }
        val maxListHeight = (resources.displayMetrics.heightPixels * 0.68f).toInt()
        card.addView(
            scrollView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                maxListHeight,
            ),
        )

        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.90f).toInt(),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        dialog.show()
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

        val selectableBg = TypedValue().also { tv ->
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        }.resourceId
        val iconSize = (36 * density).toInt()

        for (app in pinnedApps) {
            val iconView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                val cached = appDrawerView.getCachedIcon(app.packageName)
                if (cached != null) {
                    setImageDrawable(cached)
                } else {
                    val pkg = app.packageName
                    lifecycleScope.launch(Dispatchers.IO) {
                        val loaded = runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
                        if (loaded != null) {
                            withContext(Dispatchers.Main) {
                                setImageDrawable(loaded)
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
                if (selectableBg != 0) setBackgroundResource(selectableBg)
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
        startOrPauseForSpeaker()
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

    private fun startOrPauseForSpeaker() {
        if (!modelsReady || appDrawerView.isOpen || pickerContainer.visibility == View.VISIBLE) return
        if (manualMicPaused || (!manualMicOverride && isSpeakerPlayingMedia())) {
            if (!manualMicPaused) {
                Log.d(TAG, "Built-in speaker media active -> pausing auto-listen")
            }
            stopListening()
            updateStatus("")
            updateMicIdleButtonVisibility()
        } else if (listeningJob?.isActive != true) {
            startListening()
        }
    }

    override fun onResume() {
        super.onResume()
        if (modelsReady) {
            lifecycleScope.launch(Dispatchers.IO) {
                speechRecognizer.prefetchIfCold()
            }
        }
        startOrPauseForSpeaker()
        if (appsDirty) {
            appsDirty = false
            refreshAppsInBackground()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            startOrPauseForSpeaker()
        }
    }

    override fun onPause() {
        super.onPause()
        manualMicOverride = false
        manualMicPaused = false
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
                if (hasWindowFocus()) {
                    startOrPauseForSpeaker()
                }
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
                val candApp = appMatcher.match(candText, installedApps).app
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

        val (durGuardFailed, durDbg) = checkDurGuard(spoken, effectiveLogProb)
        val lowMarginGuard = effectiveLogProb < LOW_MARGIN_LOG_PROB && result.beamMargin < LOW_MARGIN_THRESHOLD
        if (effectiveLogProb < MIN_TRIE_LOG_PROB || durGuardFailed || lowMarginGuard) {
            if (durGuardFailed && effectiveLogProb >= MIN_TRIE_LOG_PROB) {
                Log.d(TAG, "Dur/Len guard rejected '$spoken' (dur=${durMs.toInt()}ms, $durDbg, logp=${"%.2f".format(effectiveLogProb)})")
            } else if (lowMarginGuard && effectiveLogProb >= MIN_TRIE_LOG_PROB) {
                Log.d(TAG, "Low-margin guard rejected '$spoken' (logp=${"%.2f".format(effectiveLogProb)}, mgn=${"%.2f".format(result.beamMargin)})")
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
                    val trieApp = withContext(Dispatchers.Default) {
                        appMatcher.match(spoken, installedApps).app
                    }
                    val trieInIpaTop = trieApp != null &&
                        classified.candidates.any { it.packageName == trieApp.packageName }
                    val trieStrongMargin = trieApp != null &&
                        result.beamMargin >= FUSION_STRONG_MARGIN &&
                        result.avgLogProb >= FUSION_MIN_LOG_PROB
                    if (trieApp != null && !durGuardFailed && !lowMarginGuard && (trieInIpaTop || trieStrongMargin)) {
                        val superApps = findSuffixSuperstringApps(spoken, trieApp, installedApps)
                        if (superApps.isEmpty()) {
                            Log.d(
                                TAG,
                                "Trie-Phonetic fusion auto-launched ${trieApp.label} " +
                                    "(inTop=$trieInIpaTop, logp=${"%.2f".format(result.avgLogProb)}, mgn=${"%.2f".format(result.beamMargin)})",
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
                        .mapNotNull { appMatcher.match(it.first, installedApps).app }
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
        val outcome = withContext(Dispatchers.Default) {
            appMatcher.match(spoken, installedApps)
        }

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

        val searchBox = EditText(this).apply {
            hint = "見つからない場合はアプリ名で検索..."
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(34, 34, 34))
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
                val btn = TextView(this).apply {
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.rgb(28, 28, 28))
                    textSize = 20f
                    gravity = Gravity.CENTER
                    text = app.label
                    setPadding(48, 32, 48, 32)
                    setOnClickListener {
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
                if (modelsReady) startListening("Listening...")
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
            val btn = TextView(this).apply {
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(34, 34, 34))
                textSize = 20f
                gravity = Gravity.CENTER
                text = app.label
                setPadding(48, 32, 48, 32)
                setOnClickListener {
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
                if (modelsReady) startListening("Listening...")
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

    private fun stopListening() {
        listeningJob?.cancel()
        listeningJob = null
        abandonSpeakerDucking()
        voiceWaveView.setListening(false)
        updateMicIdleButtonVisibility()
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
