package dev.voicelauncher.agent

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.Closeable
import java.io.File
import java.util.Locale

interface AgentLlmEngine : Closeable {
    fun complete(
        systemPrompt: String,
        userPrompt: String,
        rawFormattedPrompt: String,
        grammar: String? = null,
        maxTokens: Int = 96,
    ): String
}

/**
 * LiteRT-LM wrapper supporting hardware-accelerated .litertlm models (Tensor G5 NPU / GPU / CPU).
 */
class LiteRtLmEngine(
    context: Context,
    modelFile: File,
    maxNumTokens: Int = 2048,
) : AgentLlmEngine {

    private var engine: Engine? = null
    private var backendName: String = "CPU"

    init {
        require(modelFile.exists()) { "Missing LiteRT-LM model: ${modelFile.absolutePath}" }
        val t0 = System.currentTimeMillis()
        val low = modelFile.name.lowercase(Locale.ROOT)
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val cacheDir = context.cacheDir.absolutePath

        val candidates: List<Pair<String, Backend>> = when {
            low.contains("tensor") || low.contains("npu") || low.contains("qualcomm") -> listOf(
                "NPU" to Backend.NPU(nativeLibDir),
                "CPU" to Backend.CPU(),
            )
            else -> listOf(
                "GPU" to Backend.GPU(),
                "CPU" to Backend.CPU(),
            )
        }

        var lastError: Throwable? = null
        for ((name, backend) in candidates) {
            try {
                val cfg = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = backend,
                    maxNumTokens = maxNumTokens,
                    cacheDir = cacheDir,
                )
                val e = Engine(cfg)
                e.initialize()
                engine = e
                backendName = name
                Log.i(TAG, "Loaded ${modelFile.name} on $name in ${System.currentTimeMillis() - t0}ms")
                break
            } catch (t: Throwable) {
                Log.w(TAG, "LiteRT-LM $name init failed for ${modelFile.name}: ${t.message}")
                lastError = t
            }
        }
        check(engine != null) {
            "Failed to load LiteRT-LM model ${modelFile.name}: ${lastError?.message}"
        }
    }

    override fun complete(
        systemPrompt: String,
        userPrompt: String,
        rawFormattedPrompt: String,
        grammar: String?,
        maxTokens: Int,
    ): String {
        val e = engine ?: return ""
        val t0 = System.currentTimeMillis()
        val convConfig = ConversationConfig(
            systemInstruction = Contents.of(systemPrompt),
            samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
            thinkingConfig = ThinkingConfig(enableThinking = true, thinkingTokenBudget = 64),
            maxOutputToken = maxOf(maxTokens + 256, 384),
        )
        var conv: Conversation? = null
        return try {
            conv = e.createConversation(convConfig)
            activeConversation = conv
            val msg = conv.sendMessage(userPrompt)
            val raw = msg.toString()
            val endThought = raw.lastIndexOf("<channel|>")
            val text = if (endThought >= 0) raw.substring(endThought + "<channel|>".length).trim() else raw.trim()
            Log.i(TAG, "Step timing [$backendName]: total=${System.currentTimeMillis() - t0}ms rawLen=${raw.length} out=${text.take(120)}")
            text
        } catch (t: Throwable) {
            Log.e(TAG, "LiteRT-LM complete failed [$backendName]: ${t.message}")
            ""
        } finally {
            if (activeConversation === conv) activeConversation = null
            runCatching { conv?.close() }
        }
    }

    override fun close() {
        val e = engine
        engine = null
        if (e != null) {
            runCatching { e.close() }
            Log.i(TAG, "Unloaded LiteRT-LM model [$backendName]")
        }
    }

    companion object {
        private const val TAG = "LiteRtLmEngine"

        @Volatile
        private var activeConversation: Conversation? = null

        fun cancelActive() {
            runCatching { activeConversation?.cancelProcess() }
        }
    }
}
