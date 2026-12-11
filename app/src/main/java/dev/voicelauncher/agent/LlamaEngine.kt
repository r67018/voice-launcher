package dev.voicelauncher.agent

import android.util.Log
import java.io.Closeable
import java.io.File

/**
 * Thin JNI wrapper around an isolated static llama.cpp build (libllama_jni.so)
 * supporting GBNF grammar-constrained JSON generation for on-device screen control.
 */
class LlamaEngine(
    modelFile: File,
    nCtx: Int = 2048,
    nThreads: Int = detectThreads(),
) : AgentLlmEngine {

    private var handle: Long = 0L

    init {
        require(modelFile.exists()) { "Missing LLM GGUF model: ${modelFile.absolutePath}" }
        val t0 = System.currentTimeMillis()
        handle = nativeLoadModel(modelFile.absolutePath, nCtx, nThreads)
        check(handle != 0L) { "Failed to load LLM model: ${modelFile.name}" }
        Log.i(TAG, "Loaded ${modelFile.name} in ${System.currentTimeMillis() - t0}ms (ctx=$nCtx, threads=$nThreads)")
    }

    override fun complete(
        systemPrompt: String,
        userPrompt: String,
        rawFormattedPrompt: String,
        grammar: String?,
        maxTokens: Int,
        imageBytes: ByteArray?,
    ): String = complete(rawFormattedPrompt, grammar, maxTokens)

    fun complete(prompt: String, grammar: String? = null, maxTokens: Int = 96): String {
        val h = handle
        if (h == 0L) return ""
        val t0 = System.currentTimeMillis()
        val out = nativeComplete(h, prompt, grammar, maxTokens)
        Log.d(TAG, "complete (${System.currentTimeMillis() - t0}ms): $out")
        return out
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            nativeFree(h)
            Log.i(TAG, "Unloaded LLM model")
        }
    }

    private external fun nativeLoadModel(modelPath: String, nCtx: Int, nThreads: Int): Long
    private external fun nativeComplete(handle: Long, prompt: String, grammar: String?, maxTokens: Int): String
    private external fun nativeFree(handle: Long)

    companion object {
        private const val TAG = "LlamaEngine"

        init {
            System.loadLibrary("llama_jni")
        }

        fun cancelActive() {
            nativeCancel()
            LiteRtLmEngine.cancelActive()
        }

        @JvmStatic
        private external fun nativeCancel()

        private fun detectThreads(): Int {
            val cores = Runtime.getRuntime().availableProcessors()
            return cores.coerceIn(4, 6)
        }
    }
}
