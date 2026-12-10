package dev.voicelauncher

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

object HapticStudioDialog {
    fun show(context: Context) {
        val density = context.resources.displayMetrics.density
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        var selectedId = HapticPresets.getSelectedId(context)
        var draftConfig = HapticPresets.getCustomConfig(context)
        var activeTab = if (selectedId == HapticPresets.CUSTOM_ID) 1 else 0

        val card = LinearLayout(context).apply {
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

        // Header
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((4 * density).toInt(), 0, (4 * density).toInt(), (10 * density).toInt())
        }
        val titleText = TextView(context).apply {
            text = "バイブレーション"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        }
        headerRow.addView(
            titleText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val closeBtn = TextView(context).apply {
            text = "閉じる"
            setTextColor(Color.argb(215, 255, 255, 255))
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

        // Top tab bar (Presets / Custom)
        val tabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.argb(22, 255, 255, 255))
            }
            setPadding((3 * density).toInt(), (3 * density).toInt(), (3 * density).toInt(), (3 * density).toInt())
        }
        val tabPresets = TextView(context).apply {
            text = "プリセット"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
        }
        val tabCustom = TextView(context).apply {
            text = "自分で作る"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
        }
        tabBar.addView(tabPresets, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tabBar.addView(tabCustom, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(
            tabBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (12 * density).toInt()
            },
        )

        // --- Presets View ---
        val presetsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val presetRowUpdaters = mutableListOf<() -> Unit>()
        lateinit var customSummaryInPresets: TextView

        fun addPresetRow(id: String, title: String, subtitle: String): TextView {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                )
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            val nameView = TextView(context).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            }
            val descView = TextView(context).apply {
                text = subtitle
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
            val badgeView = TextView(context).apply {
                text = "使用中"
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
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

            val updater = {
                val active = (id == selectedId)
                row.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 14f * density
                    setColor(if (active) Color.argb(42, 255, 255, 255) else Color.argb(16, 255, 255, 255))
                    setStroke(
                        (1 * density).toInt().coerceAtLeast(1),
                        if (active) Color.argb(180, 255, 255, 255) else Color.argb(24, 255, 255, 255),
                    )
                }
                nameView.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                badgeView.visibility = if (active) View.VISIBLE else View.GONE
            }
            presetRowUpdaters += updater
            updater()

            row.setOnClickListener {
                selectedId = id
                HapticPresets.setSelectedId(context, id)
                HapticPresets.play(context, id)
                presetRowUpdaters.forEach { it() }
            }

            presetsContainer.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = (8 * density).toInt()
                },
            )
            return descView
        }

        customSummaryInPresets = addPresetRow(
            id = HapticPresets.CUSTOM_ID,
            title = "カスタム（自作）",
            subtitle = draftConfig.summaryText(),
        )
        HapticPresets.all.forEach { preset ->
            addPresetRow(preset.id, preset.title, preset.subtitle)
        }

        val presetsScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(presetsContainer)
        }

        // --- Custom Builder View ---
        val customContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Mode toggle (PWLE / Primitive)
        val modeBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.argb(18, 255, 255, 255))
            }
            setPadding((3 * density).toInt(), (3 * density).toInt(), (3 * density).toInt(), (3 * density).toInt())
        }
        val modePwleBtn = TextView(context).apply {
            text = "周波数 (PWLE)"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, (7 * density).toInt(), 0, (7 * density).toInt())
        }
        val modePrimBtn = TextView(context).apply {
            text = "プリミティブ"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, (7 * density).toInt(), 0, (7 * density).toInt())
        }
        modeBar.addView(modePwleBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        modeBar.addView(modePrimBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        customContainer.addView(
            modeBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (14 * density).toInt()
            },
        )

        lateinit var applyBtn: TextView
        fun updateApplyButtonState() {
            val isApplied = (selectedId == HapticPresets.CUSTOM_ID) && (draftConfig == HapticPresets.getCustomConfig(context))
            applyBtn.text = if (isApplied) "適用中 ✓" else "これを適用"
        }

        fun makeSliderBlock(
            label: String,
            minVal: Int,
            maxVal: Int,
            initialVal: Int,
            unit: String,
            onValueChange: (Int) -> Unit,
        ): LinearLayout {
            val block = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, (12 * density).toInt())
            }
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val labelView = TextView(context).apply {
                text = label
                setTextColor(Color.argb(225, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            }
            val valueView = TextView(context).apply {
                text = "$initialVal $unit"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            topRow.addView(labelView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            topRow.addView(valueView)
            block.addView(topRow)

            val seekBar = SeekBar(context).apply {
                max = maxVal - minVal
                progress = (initialVal - minVal).coerceIn(0, maxVal - minVal)
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                progressTintList = ColorStateList.valueOf(Color.WHITE)
                progressBackgroundTintList = ColorStateList.valueOf(Color.argb(70, 255, 255, 255))
                setPadding((4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        val v = minVal + progress
                        valueView.text = "$v $unit"
                        if (fromUser) {
                            onValueChange(v)
                            updateApplyButtonState()
                        }
                    }

                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        HapticPresets.playCustom(context, draftConfig)
                    }
                })
            }
            block.addView(seekBar)
            return block
        }

        // PWLE panel
        val pwlePanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        pwlePanel.addView(
            makeSliderBlock("開始周波数", 50, 170, draftConfig.startHz, "Hz") { v ->
                draftConfig = draftConfig.copy(startHz = v)
            },
        )
        pwlePanel.addView(
            makeSliderBlock("終了周波数", 50, 170, draftConfig.endHz, "Hz") { v ->
                draftConfig = draftConfig.copy(endHz = v)
            },
        )
        pwlePanel.addView(
            makeSliderBlock("強さ", 10, 100, draftConfig.ampPct, "%") { v ->
                draftConfig = draftConfig.copy(ampPct = v)
            },
        )
        pwlePanel.addView(
            makeSliderBlock("長さ", 40, 260, draftConfig.durationMs, "ms") { v ->
                draftConfig = draftConfig.copy(durationMs = v)
            },
        )
        val pwleHint = TextView(context).apply {
            text = "スライダーを離すと試聴できます（共振: 135 Hz / 低くすると重低音、開始＞終了で沈み込み）"
            setTextColor(Color.argb(140, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding((2 * density).toInt(), 0, (2 * density).toInt(), (10 * density).toInt())
        }
        pwlePanel.addView(pwleHint)
        customContainer.addView(pwlePanel)

        // Primitive panel
        val primPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val primUpdaters = mutableListOf<() -> Unit>()
        val primGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, (12 * density).toInt())
        }
        HapticPresets.primitiveKeys.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            pair.forEachIndexed { idx, (key, label) ->
                val chip = TextView(context).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER
                    setPadding(
                        (8 * density).toInt(),
                        (10 * density).toInt(),
                        (8 * density).toInt(),
                        (10 * density).toInt(),
                    )
                }
                val updater = {
                    val active = (draftConfig.primitiveKey == key)
                    chip.setTextColor(if (active) Color.BLACK else Color.WHITE)
                    chip.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    chip.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 12f * density
                        setColor(if (active) Color.WHITE else Color.argb(20, 255, 255, 255))
                        setStroke(
                            (1 * density).toInt().coerceAtLeast(1),
                            if (active) Color.WHITE else Color.argb(30, 255, 255, 255),
                        )
                    }
                }
                primUpdaters += updater
                updater()
                chip.setOnClickListener {
                    draftConfig = draftConfig.copy(primitiveKey = key)
                    primUpdaters.forEach { it() }
                    updateApplyButtonState()
                    HapticPresets.playCustom(context, draftConfig)
                }
                row.addView(
                    chip,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx == 0) marginEnd = (6 * density).toInt()
                    },
                )
            }
            primGrid.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = (6 * density).toInt()
                },
            )
        }
        primPanel.addView(primGrid)
        primPanel.addView(
            makeSliderBlock("強さ (Scale)", 5, 100, draftConfig.primitiveScalePct, "%") { v ->
                draftConfig = draftConfig.copy(primitiveScalePct = v)
            },
        )
        customContainer.addView(primPanel)

        // Action buttons (Test / Apply)
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * density).toInt(), 0, (4 * density).toInt())
        }
        val testBtn = TextView(context).apply {
            text = "テスト再生"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.argb(28, 255, 255, 255))
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.argb(60, 255, 255, 255))
            }
            setOnClickListener {
                HapticPresets.playCustom(context, draftConfig)
            }
        }
        applyBtn = TextView(context).apply {
            text = "これを適用"
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.WHITE)
            }
            setOnClickListener {
                HapticPresets.saveCustomConfig(context, draftConfig)
                selectedId = HapticPresets.CUSTOM_ID
                HapticPresets.setSelectedId(context, HapticPresets.CUSTOM_ID)
                customSummaryInPresets.text = draftConfig.summaryText()
                presetRowUpdaters.forEach { it() }
                updateApplyButtonState()
                HapticPresets.playCustom(context, draftConfig)
            }
        }
        actionRow.addView(
            testBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * density).toInt()
            },
        )
        actionRow.addView(
            applyBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        customContainer.addView(actionRow)

        val customScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(customContainer)
        }

        fun updateModeVisual() {
            val isPwle = (draftConfig.mode == CustomHapticConfig.MODE_PWLE)
            pwlePanel.visibility = if (isPwle) View.VISIBLE else View.GONE
            primPanel.visibility = if (isPwle) View.GONE else View.VISIBLE

            modePwleBtn.setTextColor(if (isPwle) Color.BLACK else Color.argb(190, 255, 255, 255))
            modePwleBtn.typeface = if (isPwle) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            modePwleBtn.background = if (isPwle) {
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(Color.WHITE)
                }
            } else {
                null
            }

            modePrimBtn.setTextColor(if (!isPwle) Color.BLACK else Color.argb(190, 255, 255, 255))
            modePrimBtn.typeface = if (!isPwle) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            modePrimBtn.background = if (!isPwle) {
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(Color.WHITE)
                }
            } else {
                null
            }
            updateApplyButtonState()
        }

        modePwleBtn.setOnClickListener {
            draftConfig = draftConfig.copy(mode = CustomHapticConfig.MODE_PWLE)
            updateModeVisual()
        }
        modePrimBtn.setOnClickListener {
            draftConfig = draftConfig.copy(mode = CustomHapticConfig.MODE_PRIMITIVE)
            updateModeVisual()
        }

        fun updateTabVisual() {
            val showPresets = (activeTab == 0)
            presetsScroll.visibility = if (showPresets) View.VISIBLE else View.GONE
            customScroll.visibility = if (showPresets) View.GONE else View.VISIBLE

            tabPresets.setTextColor(if (showPresets) Color.BLACK else Color.argb(190, 255, 255, 255))
            tabPresets.typeface = if (showPresets) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tabPresets.background = if (showPresets) {
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 11f * density
                    setColor(Color.WHITE)
                }
            } else {
                null
            }

            tabCustom.setTextColor(if (!showPresets) Color.BLACK else Color.argb(190, 255, 255, 255))
            tabCustom.typeface = if (!showPresets) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tabCustom.background = if (!showPresets) {
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 11f * density
                    setColor(Color.WHITE)
                }
            } else {
                null
            }
        }

        tabPresets.setOnClickListener {
            activeTab = 0
            updateTabVisual()
        }
        tabCustom.setOnClickListener {
            activeTab = 1
            updateTabVisual()
        }

        val maxContentHeight = (context.resources.displayMetrics.heightPixels * 0.66f).toInt()
        card.addView(
            presetsScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxContentHeight),
        )
        card.addView(
            customScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxContentHeight),
        )

        updateModeVisual()
        updateTabVisual()

        dialog.setContentView(card)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.92f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        dialog.show()
    }
}
