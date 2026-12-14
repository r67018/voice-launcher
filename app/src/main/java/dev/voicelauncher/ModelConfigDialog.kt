package dev.voicelauncher

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import dev.voicelauncher.agent.AgentModelConfig

object ModelConfigDialog {

    fun show(
        context: Context,
        existing: AgentModelConfig? = null,
        onSaveModel: (AgentModelConfig) -> AgentModelConfig,
        onDeleteModel: (String) -> Unit,
        onChanged: () -> Unit = {},
    ) {
        val density = context.resources.displayMetrics.density
        val dialogCtx = ContextThemeWrapper(context, R.style.Theme_VoiceLauncher_Dialog)
        val container = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(
                (24 * density).toInt(),
                (18 * density).toInt(),
                (24 * density).toInt(),
                (8 * density).toInt(),
            )
        }

        var fieldIndex = 0
        fun addField(
            label: String,
            hintText: String,
            initial: String,
            inputTypeFlags: Int,
        ): EditText {
            val isFirst = fieldIndex++ == 0
            val tv = TextView(dialogCtx).apply {
                text = label
                textSize = 12f
                setTextColor(Color.argb(185, 255, 255, 255))
            }
            container.addView(
                tv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = if (isFirst) (4 * density).toInt() else (16 * density).toInt()
                    bottomMargin = (6 * density).toInt()
                },
            )
            val fieldBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.argb(26, 255, 255, 255))
            }
            val et = EditText(dialogCtx).apply {
                hint = hintText
                setText(initial)
                setSelection(text?.length ?: 0)
                setSingleLine(true)
                inputType = inputTypeFlags
                textSize = 15f
                setTextColor(Color.WHITE)
                setHintTextColor(Color.argb(105, 255, 255, 255))
                background = fieldBg
                setPadding(
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                    (14 * density).toInt(),
                    (11 * density).toInt(),
                )
                setOnFocusChangeListener { _, hasFocus ->
                    fieldBg.setColor(if (hasFocus) Color.argb(46, 255, 255, 255) else Color.argb(26, 255, 255, 255))
                }
            }
            container.addView(
                et,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            return et
        }

        val urlInput = addField(
            label = context.getString(R.string.model_field_url),
            hintText = "https://api.openai.com/v1",
            initial = existing?.baseUrl.orEmpty(),
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        val modelInput = addField(
            label = context.getString(R.string.model_field_id),
            hintText = "gpt-5",
            initial = existing?.modelId.orEmpty(),
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        )
        val keyInput = addField(
            label = context.getString(R.string.model_field_api_key),
            hintText = "sk-...",
            initial = existing?.apiKey.orEmpty(),
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        val nameInput = addField(
            label = context.getString(R.string.model_field_display_name),
            hintText = "Gemini 4 Hydrogen",
            initial = existing?.displayName.orEmpty(),
            inputTypeFlags = InputType.TYPE_CLASS_TEXT,
        )

        val effortLabel = TextView(dialogCtx).apply {
            text = context.getString(R.string.model_effort_label)
            textSize = 12f
            setTextColor(Color.argb(185, 255, 255, 255))
        }
        container.addView(
            effortLabel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (16 * density).toInt()
                bottomMargin = (6 * density).toInt()
            },
        )

        val effortValues = AgentModelConfig.REASONING_EFFORT_OPTIONS
        val effortLabels = effortValues.map { value ->
            if (value.isEmpty()) context.getString(R.string.model_effort_default) else value
        }
        lateinit var effortSpinner: Spinner
        val effortAdapter = object : ArrayAdapter<String>(dialogCtx, android.R.layout.simple_spinner_item, effortLabels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView as? LinearLayout) ?: LinearLayout(dialogCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    setPadding(
                        (14 * density).toInt(),
                        (11 * density).toInt(),
                        (14 * density).toInt(),
                        (11 * density).toInt(),
                    )
                    addView(
                        TextView(dialogCtx).apply {
                            textSize = 15f
                            setTextColor(Color.WHITE)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    addView(
                        TextView(dialogCtx).apply {
                            text = "▾"
                            textSize = 14f
                            setTextColor(Color.argb(180, 255, 255, 255))
                        },
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            marginStart = (8 * density).toInt()
                        },
                    )
                }
                val tv = row.getChildAt(0) as TextView
                tv.text = effortLabels.getOrElse(position) { "" }
                tv.typeface = AppFontManager.regular(context)
                return row
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val selected = position == effortSpinner.selectedItemPosition
                val row = (convertView as? FrameLayout) ?: FrameLayout(dialogCtx).apply {
                    setPadding(
                        (8 * density).toInt(),
                        (2 * density).toInt(),
                        (8 * density).toInt(),
                        (2 * density).toInt(),
                    )
                    addView(
                        TextView(dialogCtx).apply {
                            textSize = 15f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(
                                (12 * density).toInt(),
                                (10 * density).toInt(),
                                (12 * density).toInt(),
                                (10 * density).toInt(),
                            )
                        },
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                }
                val topPad = if (position == 0) (8 * density).toInt() else (2 * density).toInt()
                val bottomPad = if (position == effortLabels.lastIndex) (8 * density).toInt() else (2 * density).toInt()
                row.setPadding((8 * density).toInt(), topPad, (8 * density).toInt(), bottomPad)
                val tv = row.getChildAt(0) as TextView
                tv.text = effortLabels.getOrElse(position) { "" }
                tv.setTextColor(if (selected) Color.WHITE else Color.argb(220, 255, 255, 255))
                tv.typeface = AppFontManager.typeface(context, bold = selected)
                tv.background = if (selected) {
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 10f * density
                        setColor(Color.argb(40, 255, 255, 255))
                    }
                } else {
                    null
                }
                return row
            }
        }
        effortSpinner = Spinner(dialogCtx, Spinner.MODE_DROPDOWN).apply {
            adapter = effortAdapter
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.argb(26, 255, 255, 255))
            }
            setPopupBackgroundDrawable(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 14f * density
                    setColor(Color.rgb(42, 45, 52))
                },
            )
            val initialEffort = AgentModelConfig.normalizeReasoningEffort(existing?.reasoningEffort)
            setSelection(effortValues.indexOf(initialEffort).coerceAtLeast(0))
            post {
                if (width > 0) {
                    dropDownWidth = width
                }
            }
        }
        container.addView(
            effortSpinner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (6 * density).toInt()
            },
        )

        val scroll = ScrollView(dialogCtx).apply {
            clipChildren = false
            clipToPadding = false
            addView(
                container,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val builder = AlertDialog.Builder(context, R.style.Theme_VoiceLauncher_Dialog)
            .setTitle(
                context.getString(
                    if (existing != null) R.string.model_dialog_edit_title else R.string.model_dialog_add_title,
                ),
            )
            .setView(scroll)
            .setNegativeButton(context.getString(R.string.model_action_cancel), null)
            .setPositiveButton(context.getString(R.string.model_action_save), null)
        if (existing != null) {
            builder.setNeutralButton(context.getString(R.string.model_action_delete)) { _, _ ->
                onDeleteModel(existing.id)
                onChanged()
                Toast.makeText(
                    context,
                    context.getString(R.string.model_deleted_toast),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        val dialog = builder.create()
        dialog.show()
        AppFontManager.applyToTree(dialog.window?.decorView)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val baseUrl = urlInput.text?.toString().orEmpty().trim()
            val modelId = modelInput.text?.toString().orEmpty().trim()
            if (baseUrl.isEmpty() || modelId.isEmpty()) {
                Toast.makeText(
                    context,
                    context.getString(R.string.model_validation_required),
                    Toast.LENGTH_SHORT,
                ).show()
                return@setOnClickListener
            }
            val saved = onSaveModel(
                AgentModelConfig(
                    id = existing?.id.orEmpty(),
                    baseUrl = baseUrl,
                    modelId = modelId,
                    apiKey = keyInput.text?.toString().orEmpty().trim(),
                    displayName = nameInput.text?.toString().orEmpty().trim(),
                    reasoningEffort = effortValues.getOrElse(effortSpinner.selectedItemPosition) { "" },
                ),
            )
            onChanged()
            Toast.makeText(
                context,
                context.getString(R.string.model_saved_toast, saved.resolvedLabel()),
                Toast.LENGTH_SHORT,
            ).show()
            dialog.dismiss()
        }
    }
}
