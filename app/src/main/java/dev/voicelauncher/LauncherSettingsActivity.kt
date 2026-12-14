package dev.voicelauncher

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import dev.voicelauncher.agent.AgentModelConfig
import dev.voicelauncher.agent.AgentModelStore
import dev.voicelauncher.agent.ScreenAgentAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LauncherSettingsActivity : ComponentActivity() {

    private lateinit var headerRow: LinearLayout
    private lateinit var contentContainer: LinearLayout
    private lateinit var modelsListContainer: LinearLayout
    private lateinit var addModelButton: TextView
    private lateinit var previewHeading: TextView
    private lateinit var previewBody: TextView
    private lateinit var fontResetButton: TextView
    private lateinit var weightHeaderView: TextView
    private lateinit var weightValueView: TextView
    private lateinit var weightSlider: FontAxisSliderView
    private lateinit var extraAxesContainer: LinearLayout
    private lateinit var jpHeaderView: TextView
    private lateinit var enHeaderView: TextView
    private lateinit var a11yDotDrawable: GradientDrawable
    private lateinit var a11yStatusView: TextView

    private data class FontRowWidgets(
        val row: LinearLayout,
        val checkView: TextView,
        val labelView: TextView,
    )

    private data class AxisRowWidgets(
        val spec: FontAxisSpec,
        val headerView: TextView,
        val valueView: TextView,
        val slider: FontAxisSliderView,
    )

    private val jpFontRows = LinkedHashMap<JapaneseFont, FontRowWidgets>()
    private val enFontRows = LinkedHashMap<EnglishFont, FontRowWidgets>()
    private val extraAxisRows = mutableListOf<AxisRowWidgets>()
    private var renderedExtraAxesFont: EnglishFont? = null

    private var statusBarTopInsetPx = 0
    private var bottomBarInsetPx = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val density = resources.displayMetrics.density

        val backButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            setColorFilter(Color.argb(235, 255, 255, 255))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = getString(R.string.launcher_settings_back_desc)
            background = createPillRipple(22f * density, fillColor = null)
            setPadding(
                (10 * density).toInt(),
                (10 * density).toInt(),
                (10 * density).toInt(),
                (10 * density).toInt(),
            )
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                finish()
            }
        }

        val titleView = TextView(this).apply {
            text = getString(R.string.launcher_settings_title)
            textSize = 21f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(
                backButton,
                LinearLayout.LayoutParams((44 * density).toInt(), (44 * density).toInt()).apply {
                    marginEnd = (8 * density).toInt()
                },
            )
            addView(
                titleView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        }

        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Section 1: Models
        contentContainer.addView(
            createSectionLabel(getString(R.string.settings_section_models), density),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = (12 * density).toInt()
                bottomMargin = (10 * density).toInt()
            },
        )

        modelsListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        addModelButton = TextView(this).apply {
            text = getString(R.string.model_add)
            textSize = 14.5f
            setTextColor(Color.argb(195, 255, 255, 255))
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            includeFontPadding = false
            minHeight = (46 * density).toInt()
            setPadding(
                (12 * density).toInt(),
                (11 * density).toInt(),
                (12 * density).toInt(),
                (11 * density).toInt(),
            )
            background = createPillRipple(14f * density, fillColor = null)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                openModelConfigDialog(existing = null)
            }
        }

        contentContainer.addView(
            modelsListContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        contentContainer.addView(
            addModelButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Section 2: Fonts
        contentContainer.addView(
            createSectionLabel(getString(R.string.settings_section_fonts), density),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = (12 * density).toInt()
                topMargin = (36 * density).toInt()
                bottomMargin = (10 * density).toInt()
            },
        )

        val fontsSection = buildFontsSection(density)
        contentContainer.addView(
            fontsSection,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Section 3: Screen Agent Accessibility
        contentContainer.addView(
            createSectionLabel(getString(R.string.settings_section_agent), density),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = (12 * density).toInt()
                topMargin = (36 * density).toInt()
                bottomMargin = (10 * density).toInt()
            },
        )

        val a11yRow = buildAccessibilityRow(density)
        contentContainer.addView(
            a11yRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val scrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipChildren = true
            clipToPadding = true
            addView(
                contentContainer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            clipChildren = false
            clipToPadding = false
            addView(
                headerRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                scrollView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                ),
            )
        }

        setContentView(root)
        applyInsets(density)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val topBars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val bottomBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            if (statusBarTopInsetPx != topBars.top || bottomBarInsetPx != bottomBars.bottom) {
                statusBarTopInsetPx = topBars.top
                bottomBarInsetPx = bottomBars.bottom
                applyInsets(density)
            }
            insets
        }

        refreshModelsSection()
        refreshFontsState(allowBlockingLoad = false)
        refreshAccessibilityState()
        AppFontManager.applyToTree(window.decorView)
        prewarmFontPreviews()
    }

    override fun onResume() {
        super.onResume()
        refreshModelsSection()
        refreshFontsState(allowBlockingLoad = false)
        refreshAccessibilityState()
        AppFontManager.applyToTree(window.decorView)
        prewarmFontPreviews()
    }

    private fun applyInsets(density: Float) {
        val topPad = maxOf(statusBarTopInsetPx + (10 * density).toInt(), (48 * density).toInt())
        headerRow.setPadding(
            (10 * density).toInt(),
            topPad,
            (16 * density).toInt(),
            (12 * density).toInt(),
        )
        val bottomPad = maxOf(bottomBarInsetPx + (32 * density).toInt(), (48 * density).toInt())
        contentContainer.setPadding(
            (16 * density).toInt(),
            (10 * density).toInt(),
            (16 * density).toInt(),
            bottomPad,
        )
    }

    private fun createSectionLabel(text: String, density: Float): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.argb(155, 255, 255, 255))
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
        }

    private fun createPillRipple(
        cornerRadiusPx: Float,
        fillColor: Int?,
        rippleColor: Int = Color.argb(56, 255, 255, 255),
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

    private fun refreshModelsSection() {
        val density = resources.displayMetrics.density
        val models = AgentModelStore.listModels(this)
        val selected = AgentModelStore.getSelectedModel(this)

        modelsListContainer.removeAllViews()
        models.forEachIndexed { index, model ->
            val isSelected = model.id == selected?.id
            val checkView = TextView(this).apply {
                text = if (isSelected) "✓" else ""
                textSize = 14f
                setTextColor(Color.WHITE)
                includeFontPadding = false
                gravity = Gravity.CENTER
            }
            val labelView = TextView(this).apply {
                text = if (model.reasoningEffort.isNotEmpty()) {
                    "${model.resolvedLabel()} · ${model.reasoningEffort}"
                } else {
                    model.resolvedLabel()
                }
                textSize = 15f
                setTextColor(if (isSelected) Color.WHITE else Color.argb(215, 255, 255, 255))
                setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val editBtn = TextView(this).apply {
                text = getString(R.string.model_edit)
                textSize = 12.5f
                setTextColor(Color.argb(170, 255, 255, 255))
                includeFontPadding = false
                setPadding(
                    (12 * density).toInt(),
                    (7 * density).toInt(),
                    (12 * density).toInt(),
                    (7 * density).toInt(),
                )
                background = createPillRipple(10f * density, fillColor = null)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    openModelConfigDialog(existing = model)
                }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (46 * density).toInt()
                setPadding(
                    (12 * density).toInt(),
                    (8 * density).toInt(),
                    (6 * density).toInt(),
                    (8 * density).toInt(),
                )
                background = createPillRipple(
                    cornerRadiusPx = 14f * density,
                    fillColor = if (isSelected) ROW_SELECTED_BG else null,
                )
                addView(
                    checkView,
                    LinearLayout.LayoutParams((20 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = (8 * density).toInt()
                    },
                )
                addView(
                    labelView,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (6 * density).toInt()
                    },
                )
                addView(
                    editBtn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
                setOnClickListener {
                    AgentModelStore.setSelectedModelId(this@LauncherSettingsActivity, model.id)
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    refreshModelsSection()
                }
                setOnLongClickListener {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    openModelConfigDialog(existing = model)
                    true
                }
            }
            modelsListContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) topMargin = (4 * density).toInt()
                },
            )
        }
        AppFontManager.applyToTree(modelsListContainer)

        val addLp = addModelButton.layoutParams as? LinearLayout.LayoutParams
        if (addLp != null) {
            addLp.topMargin = if (models.isNotEmpty()) (6 * density).toInt() else 0
            addModelButton.layoutParams = addLp
        }
    }

    private fun openModelConfigDialog(existing: AgentModelConfig?) {
        ModelConfigDialog.show(
            context = this,
            existing = existing,
            onSaveModel = { config ->
                AgentModelStore.upsertModel(this, config, select = true)
            },
            onDeleteModel = { id ->
                AgentModelStore.deleteModel(this, id)
            },
            onChanged = {
                refreshModelsSection()
            },
        )
    }

    private fun buildFontsSection(density: Float): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        previewHeading = TextView(this).apply {
            text = "音声ランチャー · Voice"
            textSize = 16.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        previewBody = TextView(this).apply {
            text = "あいう カタカナ Abc 0123"
            textSize = 13.5f
            setTextColor(Color.argb(185, 255, 255, 255))
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                previewHeading,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (25 * density).toInt(),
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
        fontResetButton = TextView(this).apply {
            text = getString(R.string.font_reset)
            textSize = 12.5f
            setTextColor(Color.argb(165, 255, 255, 255))
            includeFontPadding = false
            setPadding(
                (10 * density).toInt(),
                (6 * density).toInt(),
                (10 * density).toInt(),
                (6 * density).toInt(),
            )
            background = createPillRipple(10f * density, fillColor = null)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                AppFontManager.resetParameters(this@LauncherSettingsActivity)
                AppFontManager.applyToTree(window.decorView)
                refreshFontsState(allowBlockingLoad = false)
            }
        }
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(
                (12 * density).toInt(),
                (4 * density).toInt(),
                (6 * density).toInt(),
                (4 * density).toInt(),
            )
            addView(
                previewBox,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (6 * density).toInt()
                },
            )
            addView(
                fontResetButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        section.addView(
            previewRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (14 * density).toInt()
            },
        )

        val initialWeight = AppFontManager.getFontWeight(this)
        val weightLabelText = getString(R.string.font_weight_label)
        weightHeaderView = TextView(this).apply {
            text = weightLabelText
            textSize = 12f
            setTextColor(Color.argb(150, 255, 255, 255))
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            setTypeface(null, Typeface.BOLD)
        }
        weightValueView = TextView(this).apply {
            text = initialWeight.toString()
            textSize = 12.5f
            setTextColor(Color.argb(215, 255, 255, 255))
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        val weightHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                weightHeaderView,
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
        section.addView(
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

        weightSlider = FontAxisSliderView(this).apply {
            configure(
                label = weightLabelText,
                min = AppFontManager.MIN_WEIGHT,
                max = AppFontManager.MAX_WEIGHT,
                step = AppFontManager.WEIGHT_STEP,
                defaultValue = AppFontManager.DEFAULT_WEIGHT,
                initialValue = initialWeight,
            )
            onValueChanged = { newWeight ->
                AppFontManager.setFontWeight(this@LauncherSettingsActivity, newWeight)
                weightValueView.text = newWeight.toString()
                AppFontManager.applyToTree(window.decorView)
                refreshFontsState(allowBlockingLoad = false)
            }
        }
        section.addView(
            weightSlider,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        extraAxesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(
            extraAxesContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (16 * density).toInt()
            },
        )

        fun addSubHeader(title: String, topMarginDp: Int): TextView =
            TextView(this).apply {
                text = title
                textSize = 12f
                setTextColor(Color.argb(150, 255, 255, 255))
                gravity = Gravity.CENTER_VERTICAL
                includeFontPadding = false
                setTypeface(null, Typeface.BOLD)
            }.also { tv ->
                section.addView(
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

        val optionRowHeightPx = (44 * density).toInt()
        fun addFontRow(
            label: String,
            firstInSection: Boolean,
            initialTypeface: Typeface,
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
                textSize = 15f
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
                        marginEnd = (8 * density).toInt()
                    },
                )
                addView(
                    labelView,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onClick()
                }
            }
            section.addView(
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

        val initReg = AppFontManager.regular(this)
        val initBold = AppFontManager.bold(this)
        val initJp = AppFontManager.getJapaneseFont(this)
        val initEn = AppFontManager.getEnglishFont(this)

        jpHeaderView = addSubHeader(getString(R.string.font_section_japanese), topMarginDp = 0)
        JapaneseFont.entries.forEachIndexed { idx, font ->
            val sel = font == initJp
            val tf = if (font == JapaneseFont.SYSTEM) {
                if (sel) initBold else initReg
            } else {
                AppFontManager.getCachedJapanesePreview(font, bold = sel) ?: if (sel) initBold else initReg
            }
            val widgets = addFontRow(
                label = font.label(this),
                firstInSection = idx == 0,
                initialTypeface = tf,
            ) {
                AppFontManager.setJapaneseFont(this, font)
                AppFontManager.applyToTree(window.decorView)
                refreshFontsState(allowBlockingLoad = false)
            }
            jpFontRows[font] = widgets
        }

        enHeaderView = addSubHeader(getString(R.string.font_section_english), topMarginDp = 20)
        EnglishFont.entries.forEachIndexed { idx, font ->
            val sel = font == initEn
            val tf = if (font == EnglishFont.SYSTEM) {
                if (sel) initBold else initReg
            } else {
                AppFontManager.getCachedEnglishPreview(font, bold = sel) ?: if (sel) initBold else initReg
            }
            val widgets = addFontRow(
                label = font.label(this),
                firstInSection = idx == 0,
                initialTypeface = tf,
            ) {
                AppFontManager.setEnglishFont(this, font)
                AppFontManager.applyToTree(window.decorView)
                refreshFontsState(allowBlockingLoad = false)
            }
            enFontRows[font] = widgets
        }

        return section
    }

    private fun styleFontRow(widgets: FontRowWidgets, selected: Boolean, typeface: Typeface) {
        val density = resources.displayMetrics.density
        widgets.row.background = createPillRipple(
            cornerRadiusPx = 14f * density,
            fillColor = if (selected) ROW_SELECTED_BG else null,
        )
        widgets.checkView.text = if (selected) "✓" else ""
        widgets.labelView.setTextColor(if (selected) Color.WHITE else Color.argb(215, 255, 255, 255))
        widgets.labelView.typeface = typeface
    }

    private fun rebuildExtraAxesIfNeeded(activeEn: EnglishFont) {
        if (renderedExtraAxesFont == activeEn) return
        renderedExtraAxesFont = activeEn
        extraAxesContainer.removeAllViews()
        extraAxisRows.clear()

        val density = resources.displayMetrics.density
        val axes = activeEn.extraAxes
        extraAxesContainer.visibility = if (axes.isEmpty()) View.GONE else View.VISIBLE
        if (axes.isEmpty()) {
            val weightLp = weightSlider.layoutParams as? LinearLayout.LayoutParams
            if (weightLp != null) {
                weightLp.bottomMargin = (16 * density).toInt()
                weightSlider.layoutParams = weightLp
            }
            return
        }

        val weightLp = weightSlider.layoutParams as? LinearLayout.LayoutParams
        if (weightLp != null) {
            weightLp.bottomMargin = 0
            weightSlider.layoutParams = weightLp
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
                textSize = 12.5f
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
                    AppFontManager.setAxisValue(this@LauncherSettingsActivity, activeEn, axis, newVal)
                    valueView.text = newVal.toString()
                    AppFontManager.applyToTree(window.decorView)
                    refreshFontsState(allowBlockingLoad = false)
                }
            }
            extraAxesContainer.addView(
                slider,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            extraAxisRows.add(AxisRowWidgets(axis, headerView, valueView, slider))
        }
    }

    private fun refreshFontsState(allowBlockingLoad: Boolean = true) {
        val activeJp = AppFontManager.getJapaneseFont(this)
        val activeEn = AppFontManager.getEnglishFont(this)
        val activeWeight = AppFontManager.getFontWeight(this)
        rebuildExtraAxesIfNeeded(activeEn)
        val reg = AppFontManager.regular(this)
        val bld = AppFontManager.bold(this)
        previewHeading.typeface = bld
        previewBody.typeface = reg
        fontResetButton.typeface = reg
        fontResetButton.visibility = if (AppFontManager.hasCustomParameters(this, activeEn)) {
            View.VISIBLE
        } else {
            View.GONE
        }
        weightHeaderView.typeface = bld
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
        jpHeaderView.typeface = bld
        enHeaderView.typeface = bld
        for ((font, widgets) in jpFontRows) {
            val sel = font == activeJp
            val tf = if (font == JapaneseFont.SYSTEM) {
                if (sel) bld else reg
            } else if (allowBlockingLoad) {
                AppFontManager.previewJapanese(this, font, bold = sel)
            } else {
                AppFontManager.getCachedJapanesePreview(font, bold = sel) ?: if (sel) bld else reg
            }
            styleFontRow(widgets, sel, tf)
        }
        for ((font, widgets) in enFontRows) {
            val sel = font == activeEn
            val tf = if (font == EnglishFont.SYSTEM) {
                if (sel) bld else reg
            } else if (allowBlockingLoad) {
                AppFontManager.previewEnglish(this, font, bold = sel)
            } else {
                AppFontManager.getCachedEnglishPreview(font, bold = sel) ?: if (sel) bld else reg
            }
            styleFontRow(widgets, sel, tf)
        }
    }

    private fun prewarmFontPreviews() {
        lifecycleScope.launch(Dispatchers.Default) {
            val loadedEn = EnglishFont.entries
                .filter { it != EnglishFont.SYSTEM }
                .associateWith { f ->
                    AppFontManager.previewEnglish(this@LauncherSettingsActivity, f, bold = false) to
                        AppFontManager.previewEnglish(this@LauncherSettingsActivity, f, bold = true)
                }
            val loadedJp = JapaneseFont.entries
                .filter { it != JapaneseFont.SYSTEM }
                .associateWith { f ->
                    AppFontManager.previewJapanese(this@LauncherSettingsActivity, f, bold = false) to
                        AppFontManager.previewJapanese(this@LauncherSettingsActivity, f, bold = true)
                }
            withContext(Dispatchers.Main) {
                if (!isFinishing && !isDestroyed) {
                    val activeEn = AppFontManager.getEnglishFont(this@LauncherSettingsActivity)
                    for ((font, pair) in loadedEn) {
                        val widgets = enFontRows[font] ?: continue
                        widgets.labelView.typeface = if (font == activeEn) pair.second else pair.first
                    }
                    val activeJp = AppFontManager.getJapaneseFont(this@LauncherSettingsActivity)
                    for ((font, pair) in loadedJp) {
                        val widgets = jpFontRows[font] ?: continue
                        widgets.labelView.typeface = if (font == activeJp) pair.second else pair.first
                    }
                }
            }
        }
    }

    private fun buildAccessibilityRow(density: Float): LinearLayout {
        a11yDotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(90, 255, 255, 255))
        }
        val statusDot = View(this).apply {
            background = a11yDotDrawable
        }
        val labelView = TextView(this).apply {
            text = getString(R.string.settings_a11y_service)
            textSize = 15f
            setTextColor(Color.WHITE)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        a11yStatusView = TextView(this).apply {
            textSize = 13.5f
            setTextColor(Color.argb(165, 255, 255, 255))
            includeFontPadding = false
        }
        val chevron = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(Color.argb(120, 255, 255, 255))
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48 * density).toInt()
            background = createPillRipple(14f * density, fillColor = null)
            setPadding(
                (12 * density).toInt(),
                (12 * density).toInt(),
                (8 * density).toInt(),
                (12 * density).toInt(),
            )
            addView(
                statusDot,
                LinearLayout.LayoutParams((8 * density).toInt(), (8 * density).toInt()).apply {
                    marginEnd = (12 * density).toInt()
                },
            )
            addView(
                labelView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * density).toInt()
                },
            )
            addView(
                a11yStatusView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = (4 * density).toInt()
                },
            )
            addView(
                chevron,
                LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt()),
            )
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                runCatching {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
        }
    }

    private fun refreshAccessibilityState() {
        val connected = ScreenAgentAccessibilityService.isConnected()
        a11yDotDrawable.setColor(
            if (connected) Color.parseColor("#33BCCC") else Color.argb(90, 255, 255, 255),
        )
        a11yStatusView.text = getString(
            if (connected) R.string.settings_status_on else R.string.settings_status_off,
        )
    }

    companion object {
        private val ROW_SELECTED_BG = Color.rgb(38, 42, 52)
    }
}
