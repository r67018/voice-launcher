package dev.voicelauncher.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Shared thread-safe persistence for configured OpenAI-compatible agent models.
 */
object AgentModelStore {
    private const val PREFS_AGENT = "voice_launcher_agent"
    private const val KEY_MODELS_JSON = "openai_models_json"
    private const val KEY_SELECTED_MODEL_ID = "selected_model_id"

    // Legacy keys migrated once into openai_models_json
    private const val LEGACY_KEY_SELECTED_MODEL = "selected_model"
    private const val LEGACY_KEY_GEMINI_API_KEY = "gemini_api_key"
    private const val LEGACY_KEY_CUSTOM_API_URL = "custom_api_base_url"
    private const val LEGACY_KEY_CUSTOM_API_MODEL = "custom_api_model_id"
    private const val LEGACY_KEY_CUSTOM_API_KEY = "custom_api_key"
    private const val LEGACY_KEY_CUSTOM_API_NAME = "custom_api_display_name"
    private const val LEGACY_API_KEY_FILE_NAME = "gemini_api_key.txt"
    private const val LEGACY_CLOUD_MODEL_CUSTOM_OPENAI = "cloud:custom-openai"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_AGENT, Context.MODE_PRIVATE)

    @Synchronized
    private fun ensureMigrated(context: Context) {
        val p = prefs(context)
        if (p.contains(KEY_MODELS_JSON)) return

        val migrated = mutableListOf<AgentModelConfig>()
        var preferredSelectedId: String? = null
        val legacySelected = p.getString(LEGACY_KEY_SELECTED_MODEL, null)

        val legacyCustomUrl = p.getString(LEGACY_KEY_CUSTOM_API_URL, "").orEmpty().trim()
        val legacyCustomModel = p.getString(LEGACY_KEY_CUSTOM_API_MODEL, "").orEmpty().trim()
        val legacyCustomKey = p.getString(LEGACY_KEY_CUSTOM_API_KEY, "").orEmpty().trim()
        val legacyCustomName = p.getString(LEGACY_KEY_CUSTOM_API_NAME, "").orEmpty().trim()
        if (legacyCustomUrl.isNotEmpty() && legacyCustomModel.isNotEmpty()) {
            val item = AgentModelConfig(
                id = UUID.randomUUID().toString(),
                baseUrl = legacyCustomUrl,
                modelId = legacyCustomModel,
                apiKey = legacyCustomKey,
                displayName = legacyCustomName,
            )
            migrated.add(item)
            if (legacySelected == LEGACY_CLOUD_MODEL_CUSTOM_OPENAI) {
                preferredSelectedId = item.id
            }
        }

        val legacyGeminiKey = p.getString(LEGACY_KEY_GEMINI_API_KEY, null)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: File(context.applicationContext.filesDir, LEGACY_API_KEY_FILE_NAME)
                .takeIf { it.isFile }
                ?.let { f -> runCatching { f.readText().trim() }.getOrNull() }
                ?.takeIf { it.isNotEmpty() }
        if (!legacyGeminiKey.isNullOrEmpty()) {
            val item = AgentModelConfig(
                id = UUID.randomUUID().toString(),
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                modelId = "gemini-4-hydrogen",
                apiKey = legacyGeminiKey,
                displayName = "Gemini 4 Hydrogen",
            )
            migrated.add(item)
            if (preferredSelectedId == null) {
                preferredSelectedId = item.id
            }
        }

        val editor = p.edit()
            .putString(KEY_MODELS_JSON, encodeModels(migrated))
            .remove(LEGACY_KEY_SELECTED_MODEL)
            .remove(LEGACY_KEY_GEMINI_API_KEY)
            .remove(LEGACY_KEY_CUSTOM_API_URL)
            .remove(LEGACY_KEY_CUSTOM_API_MODEL)
            .remove(LEGACY_KEY_CUSTOM_API_KEY)
            .remove(LEGACY_KEY_CUSTOM_API_NAME)
        val selId = preferredSelectedId ?: migrated.firstOrNull()?.id
        if (selId != null) {
            editor.putString(KEY_SELECTED_MODEL_ID, selId)
        }
        editor.apply()
    }

    private fun encodeModels(models: List<AgentModelConfig>): String {
        val arr = JSONArray()
        for (m in models) {
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("baseUrl", m.baseUrl)
                    .put("modelId", m.modelId)
                    .put("apiKey", m.apiKey)
                    .put("displayName", m.displayName)
                    .put("reasoningEffort", AgentModelConfig.normalizeReasoningEffort(m.reasoningEffort)),
            )
        }
        return arr.toString()
    }

    private fun decodeModels(raw: String?): List<AgentModelConfig> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
                    val baseUrl = obj.optString("baseUrl", "").trim()
                    val modelId = obj.optString("modelId", "").trim()
                    val apiKey = obj.optString("apiKey", "").trim()
                    val displayName = obj.optString("displayName", "").trim()
                    val reasoningEffort = AgentModelConfig.normalizeReasoningEffort(obj.optString("reasoningEffort", ""))
                    if (baseUrl.isNotEmpty() && modelId.isNotEmpty()) {
                        add(
                            AgentModelConfig(
                                id = id,
                                baseUrl = baseUrl,
                                modelId = modelId,
                                apiKey = apiKey,
                                displayName = displayName,
                                reasoningEffort = reasoningEffort,
                            ),
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun listModels(context: Context): List<AgentModelConfig> {
        ensureMigrated(context)
        return decodeModels(prefs(context).getString(KEY_MODELS_JSON, null))
    }

    @Synchronized
    fun getSelectedModel(context: Context): AgentModelConfig? {
        val models = listModels(context)
        if (models.isEmpty()) return null
        val savedId = prefs(context).getString(KEY_SELECTED_MODEL_ID, null)
        return models.firstOrNull { it.id == savedId } ?: models.first()
    }

    @Synchronized
    fun setSelectedModelId(context: Context, id: String): Boolean {
        val p = prefs(context)
        if (p.getString(KEY_SELECTED_MODEL_ID, null) == id) return false
        p.edit().putString(KEY_SELECTED_MODEL_ID, id).apply()
        return true
    }

    @Synchronized
    fun selectModelByQuery(context: Context, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        val models = listModels(context)
        val match = models.firstOrNull { it.id == q }
            ?: models.firstOrNull { it.modelId.equals(q, ignoreCase = true) }
            ?: models.firstOrNull { it.resolvedLabel().equals(q, ignoreCase = true) }
            ?: return false
        setSelectedModelId(context, match.id)
        return true
    }

    @Synchronized
    fun upsertModel(context: Context, config: AgentModelConfig, select: Boolean = true): AgentModelConfig {
        ensureMigrated(context)
        val normalized = AgentModelConfig(
            id = config.id.trim().ifEmpty { UUID.randomUUID().toString() },
            baseUrl = config.baseUrl.trim(),
            modelId = config.modelId.trim(),
            apiKey = config.apiKey.trim(),
            displayName = config.displayName.trim(),
            reasoningEffort = AgentModelConfig.normalizeReasoningEffort(config.reasoningEffort),
        )
        val models = listModels(context).toMutableList()
        val idx = models.indexOfFirst { it.id == normalized.id }
        if (idx >= 0) {
            models[idx] = normalized
        } else {
            models.add(normalized)
        }
        val p = prefs(context)
        val editor = p.edit().putString(KEY_MODELS_JSON, encodeModels(models))
        if (select || p.getString(KEY_SELECTED_MODEL_ID, null).isNullOrEmpty()) {
            editor.putString(KEY_SELECTED_MODEL_ID, normalized.id)
        }
        editor.apply()
        return normalized
    }

    @Synchronized
    fun deleteModel(context: Context, id: String) {
        ensureMigrated(context)
        val p = prefs(context)
        val remaining = listModels(context).filterNot { it.id == id }
        val editor = p.edit().putString(KEY_MODELS_JSON, encodeModels(remaining))
        if (p.getString(KEY_SELECTED_MODEL_ID, null) == id) {
            val nextId = remaining.firstOrNull()?.id
            if (nextId != null) {
                editor.putString(KEY_SELECTED_MODEL_ID, nextId)
            } else {
                editor.remove(KEY_SELECTED_MODEL_ID)
            }
        }
        editor.apply()
    }
}
