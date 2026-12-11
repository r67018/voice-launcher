package dev.voicelauncher.agent

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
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
    val supportsVision: Boolean get() = false

    fun complete(
        systemPrompt: String,
        userPrompt: String,
        rawFormattedPrompt: String,
        grammar: String? = null,
        maxTokens: Int = 96,
        imageBytes: ByteArray? = null,
    ): String
}

/**
 * LiteRT-LM wrapper supporting hardware-accelerated .litertlm models (Tensor G5 NPU / GPU / CPU)
 * and optional multimodal vision input (Set-of-Mark screenshots).
 */
class LiteRtLmEngine(
    context: Context,
    modelFile: File,
    maxNumTokens: Int = 2048,
) : AgentLlmEngine {

    private var engine: Engine? = null
    private var backendName: String = "CPU"
    private var visionEnabled: Boolean = false

    override val supportsVision: Boolean
        get() = visionEnabled

    init {
        require(modelFile.exists()) { "Missing LiteRT-LM model: ${modelFile.absolutePath}" }
        val t0 = System.currentTimeMillis()
        val low = modelFile.name.lowercase(Locale.ROOT)
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val cacheDir = context.cacheDir.absolutePath

        data class BackendCandidate(
            val label: String,
            val backend: Backend,
            val visionBackend: Backend?,
        )

        val candidates: List<BackendCandidate> = when {
            low.contains("tensor") || low.contains("npu") || low.contains("qualcomm") -> listOf(
                BackendCandidate("NPU+VisionGPU", Backend.NPU(nativeLibDir), Backend.GPU()),
                BackendCandidate("NPU+VisionCPU", Backend.NPU(nativeLibDir), Backend.CPU()),
                BackendCandidate("NPU", Backend.NPU(nativeLibDir), null),
                BackendCandidate("CPU+VisionCPU", Backend.CPU(), Backend.CPU()),
                BackendCandidate("CPU", Backend.CPU(), null),
            )
            else -> listOf(
                BackendCandidate("GPU+VisionGPU", Backend.GPU(), Backend.GPU()),
                BackendCandidate("GPU", Backend.GPU(), null),
                BackendCandidate("CPU+VisionCPU", Backend.CPU(), Backend.CPU()),
                BackendCandidate("CPU", Backend.CPU(), null),
            )
        }

        var lastError: Throwable? = null
        for (cand in candidates) {
            try {
                val cfg = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = cand.backend,
                    visionBackend = cand.visionBackend,
                    maxNumTokens = maxNumTokens,
                    maxNumImages = if (cand.visionBackend != null) 1 else null,
                    cacheDir = cacheDir,
                )
                val e = Engine(cfg)
                e.initialize()
                engine = e
                backendName = cand.label
                visionEnabled = cand.visionBackend != null
                Log.i(TAG, "Loaded ${modelFile.name} on ${cand.label} in ${System.currentTimeMillis() - t0}ms")
                break
            } catch (t: Throwable) {
                Log.w(TAG, "LiteRT-LM ${cand.label} init failed for ${modelFile.name}: ${t.message}")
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
        imageBytes: ByteArray?,
    ): String {
        val e = engine ?: return ""
        val t0 = System.currentTimeMillis()
        val convConfig = ConversationConfig(
            systemInstruction = Contents.of(systemPrompt),
            samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
            thinkingConfig = ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0),
            maxOutputToken = maxTokens,
        )
        var conv: Conversation? = null
        return try {
            conv = e.createConversation(convConfig)
            activeConversation = conv
            val useImage = imageBytes != null && visionEnabled
            val msg = if (useImage) {
                conv.sendMessage(
                    Contents.of(
                        Content.ImageBytes(imageBytes!!),
                        Content.Text(userPrompt),
                    ),
                )
            } else {
                conv.sendMessage(userPrompt)
            }
            val raw = msg.toString()
            val endThought = raw.lastIndexOf("<channel|>")
            val text = if (endThought >= 0) raw.substring(endThought + "<channel|>".length).trim() else raw.trim()
            Log.i(TAG, "Step timing [$backendName img=$useImage]: total=${System.currentTimeMillis() - t0}ms rawLen=${raw.length} out=${text.take(120)}")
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
