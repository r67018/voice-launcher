package dev.voicelauncher.agent

import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Vendor-agnostic OpenAI Chat Completions API client supporting multimodal screenshot input
 * and multi-turn conversation history.
 * Works with OpenAI, Google Gemini OpenAI-compat, Amazon Bedrock Mantle, OpenRouter, DeepInfra, etc.
 */
class OpenAiCompatibleEngine(
    private val baseUrl: String,
    private val modelId: String,
    private val apiKey: String = "",
    private val reasoningEffort: String = "",
) : Closeable {

    class ChatMessage(
        val role: String,
        val text: String,
        val imageBytes: ByteArray? = null,
        val imageMimeType: String = "image/jpeg",
    )

    private val completionsUrl: String = resolveCompletionsUrl(baseUrl)
    private val useAnthropicCacheControl: Boolean = supportsAnthropicCacheControl(completionsUrl, modelId)

    fun complete(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 1024,
        imageBytes: ByteArray? = null,
        imageMimeType: String = "image/jpeg",
        effortOverride: String? = null,
    ): String {
        val list = buildList {
            if (systemPrompt.isNotBlank()) {
                add(ChatMessage(role = "system", text = systemPrompt))
            }
            add(
                ChatMessage(
                    role = "user",
                    text = userPrompt,
                    imageBytes = imageBytes,
                    imageMimeType = imageMimeType,
                ),
            )
        }
        return complete(messages = list, maxTokens = maxTokens, effortOverride = effortOverride)
    }

    fun complete(
        messages: List<ChatMessage>,
        maxTokens: Int = 1024,
        effortOverride: String? = null,
    ): String {
        val t0 = System.currentTimeMillis()
        val myGen = cancelGeneration
        val jsonMessages = JSONArray()
        var hasImage = false
        for ((index, msg) in messages.withIndex()) {
            val obj = JSONObject().put("role", msg.role)
            val img = msg.imageBytes
            if (img != null && img.isNotEmpty()) {
                hasImage = true
                val contentParts = JSONArray()
                contentParts.put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", msg.text),
                )
                val b64 = Base64.encodeToString(img, Base64.NO_WRAP)
                val mime = msg.imageMimeType.ifBlank { "image/jpeg" }
                contentParts.put(
                    JSONObject()
                        .put("type", "image_url")
                        .put(
                            "image_url",
                            JSONObject().put("url", "data:$mime;base64,$b64"),
                        ),
                )
                obj.put("content", contentParts)
            } else if (useAnthropicCacheControl && index == 0 && msg.role == "system" && msg.text.isNotEmpty()) {
                // Pin a single stable cache breakpoint on the system prompt so every turn hits cache
                // without invalidating or re-writing the prefix on moving history boundaries.
                val cachedTextPart = JSONObject()
                    .put("type", "text")
                    .put("text", msg.text)
                    .put("cache_control", JSONObject().put("type", "ephemeral"))
                obj.put("content", JSONArray().put(cachedTextPart))
            } else {
                obj.put("content", msg.text)
            }
            jsonMessages.put(obj)
        }

        val normalizedEffort = (effortOverride ?: reasoningEffort).trim().lowercase(Locale.ROOT)
        val payload = buildRequestPayload(
            modelId = modelId,
            jsonMessages = jsonMessages,
            maxTokens = maxTokens,
            reasoningEffort = normalizedEffort,
        )

        var conn: HttpURLConnection? = null
        var keepAliveReusable = false
        return try {
            val bodyBytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
            val connection = (URL(completionsUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = if (normalizedEffort == "high" || normalizedEffort == "xhigh") {
                    HIGH_EFFORT_READ_TIMEOUT_MS
                } else {
                    READ_TIMEOUT_MS
                }
                doOutput = true
                useCaches = false
                setFixedLengthStreamingMode(bodyBytes.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Connection", "keep-alive")
                if (apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                }
            }
            conn = connection
            activeConnection = connection
            if (cancelGeneration != myGen || Thread.currentThread().isInterrupted) {
                runCatching { connection.disconnect() }
                return ""
            }

            connection.outputStream.use { it.write(bodyBytes) }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val respText = stream?.use { input ->
                BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).readText()
            }.orEmpty()
            if (code in 200..299) {
                // Full response stream was drained & closed; leave socket in HttpURLConnection's keep-alive pool.
                keepAliveReusable = true
            }

            if (code !in 200..299) {
                Log.w(TAG, "HTTP $code from $completionsUrl: ${respText.take(300)}")
                throw IllegalStateException("APIエラー ($code): ${extractErrorMessage(respText)}")
            }

            val parsed = extractAssistantText(respText)
            val usageTag = extractUsageSummary(respText)
            Log.i(
                TAG,
                "model=$modelId effort=${normalizedEffort.ifEmpty { "default" }} msgs=${messages.size} img=$hasImage reqKB=${bodyBytes.size / 1024} elapsed=${System.currentTimeMillis() - t0}ms chars=${parsed.length}$usageTag",
            )
            parsed
        } catch (t: Throwable) {
            if (cancelGeneration != myGen || Thread.currentThread().isInterrupted) {
                Log.i(TAG, "OpenAI-compatible API call cancelled (${System.currentTimeMillis() - t0}ms)")
                ""
            } else {
                throw t
            }
        } finally {
            if (conn != null) {
                if (activeConnection === conn) {
                    activeConnection = null
                }
                if (!keepAliveReusable || cancelGeneration != myGen) {
                    runCatching { conn.disconnect() }
                }
            }
        }
    }

    override fun close() {
        cancelActive()
    }

    private fun extractAssistantText(respText: String): String {
        val root = JSONObject(respText)
        val choices = root.optJSONArray("choices") ?: return ""
        if (choices.length() == 0) return ""
        val message = choices.optJSONObject(0)?.optJSONObject("message") ?: return ""
        val content = message.opt("content")
        if (content == null || content === JSONObject.NULL) return ""
        if (content is String) return content
        if (content is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val part = content.optJSONObject(i) ?: continue
                val type = part.optString("type", "")
                if (type.isNotEmpty() && type != "text" && type != "output_text") continue
                val text = part.optString("text", "")
                if (text.isNotEmpty()) sb.append(text)
            }
            return sb.toString()
        }
        return content.toString()
    }

    private fun extractUsageSummary(respText: String): String {
        val usage = runCatching { JSONObject(respText).optJSONObject("usage") }.getOrNull() ?: return ""
        val prompt = usage.optInt("prompt_tokens", -1)
        val completion = usage.optInt("completion_tokens", -1)
        if (prompt < 0 && completion < 0) return ""
        val promptDetails = usage.optJSONObject("prompt_tokens_details")
        val cached = promptDetails?.optInt("cached_tokens", 0)
            ?.takeIf { it > 0 }
            ?: usage.optInt("cache_read_input_tokens", 0)
        val cacheWrite = promptDetails?.optInt("cache_write_tokens", 0)
            ?.takeIf { it > 0 }
            ?: usage.optInt("cache_creation_input_tokens", 0)
        val reasoning = usage.optJSONObject("completion_tokens_details")?.optInt("reasoning_tokens", 0) ?: 0
        return buildString {
            append(" in=").append(prompt)
            if (cached > 0 || cacheWrite > 0) {
                append("(cache=").append(cached)
                if (cacheWrite > 0) append(",w=").append(cacheWrite)
                append(")")
            }
            append(" out=").append(completion)
            if (reasoning > 0) {
                append("(think=").append(reasoning).append(")")
            }
        }
    }

    private fun extractErrorMessage(respText: String): String {
        val json = runCatching { JSONObject(respText) }.getOrNull()
        val msg = json?.optJSONObject("error")?.optString("message")
            ?.takeIf { it.isNotBlank() }
            ?: json?.optString("message")?.takeIf { it.isNotBlank() }
        return (msg ?: respText).replace('\n', ' ').take(160)
    }

    companion object {
        private const val TAG = "OpenAiCompatEngine"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val HIGH_EFFORT_READ_TIMEOUT_MS = 120_000

        internal fun buildRequestPayload(
            modelId: String,
            jsonMessages: JSONArray,
            maxTokens: Int,
            reasoningEffort: String,
        ): JSONObject {
            val normalizedEffort = reasoningEffort.trim().lowercase(Locale.ROOT)
            val effectiveMaxTokens = when (normalizedEffort) {
                "xhigh" -> maxOf(maxTokens, 16_384)
                "high" -> maxOf(maxTokens, 8_192)
                "medium" -> maxOf(maxTokens, 4_096)
                "low", "minimal" -> maxOf(maxTokens, 2_048)
                else -> maxTokens
            }.coerceIn(64, 32_768)

            val payload = JSONObject()
                .put("model", modelId)
                .put("messages", jsonMessages)
                .put("max_tokens", effectiveMaxTokens)

            val reasoningActive = normalizedEffort.isNotEmpty() && normalizedEffort != "none"
            if (!reasoningActive) {
                payload.put("temperature", 0.0)
            }
            if (normalizedEffort.isNotEmpty()) {
                payload.put("reasoning_effort", normalizedEffort)
            }
            return payload
        }

        @Volatile
        private var activeConnection: HttpURLConnection? = null

        @Volatile
        private var cancelGeneration: Long = 0L

        fun cancelActive() {
            cancelGeneration++
            val conn = activeConnection
            activeConnection = null
            if (conn != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    Thread { runCatching { conn.disconnect() } }.start()
                } else {
                    runCatching { conn.disconnect() }
                }
            }
        }

        internal fun supportsAnthropicCacheControl(url: String, modelId: String): Boolean {
            val u = url.lowercase(Locale.ROOT)
            val m = modelId.lowercase(Locale.ROOT)
            val isCompatibleHost = u.contains("openrouter.ai") || u.contains("anthropic.com")
            val isClaudeModel = m.contains("claude") || m.startsWith("anthropic/")
            return isCompatibleHost && isClaudeModel
        }

        fun resolveCompletionsUrl(rawBaseUrl: String): String {
            val trimmed = rawBaseUrl.trim().trimEnd('/')
            return if (trimmed.endsWith("/chat/completions", ignoreCase = true)) {
                trimmed
            } else {
                "$trimmed/chat/completions"
            }
        }
    }
}
