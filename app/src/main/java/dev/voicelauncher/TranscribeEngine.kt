package dev.voicelauncher

import java.io.Closeable

class TranscribeEngine(private val modelPath: String, nThreads: Int = 4) : Closeable {
    private var handle: Long = nativeOpen(modelPath, nThreads)
    private var currentCandidates: List<String> = emptyList()

    init {
        require(handle != 0L) { "Failed to open GGUF model: $modelPath" }
    }

    fun prefetch() {
        nativePrefetch(modelPath)
    }

    @Synchronized
    fun setCandidates(candidates: List<String>): Int {
        val h = handle
        if (h == 0L) return -1
        currentCandidates = candidates
        return nativeSetCandidates(h, candidates.toTypedArray())
    }

    @Synchronized
    fun transcribe(pcm: FloatArray, language: String? = null): Triple<String, Float, Float> {
        val h = handle
        if (h == 0L || pcm.isEmpty()) return Triple("", -100f, 0f)
        val text = nativeTranscribe(h, pcm, language).trim()
        val avgLogProb = nativeLastAvgLogProb(h)
        val beamMargin = nativeLastBeamMargin(h)
        return Triple(text, avgLogProb, beamMargin)
    }

    @Synchronized
    fun transcribeUnconstrained(pcm: FloatArray, language: String? = null): String {
        val h = handle
        if (h == 0L || pcm.isEmpty()) return ""
        nativeSetCandidates(h, null)
        return try {
            nativeTranscribe(h, pcm, language).trim()
        } finally {
            if (currentCandidates.isNotEmpty()) {
                nativeSetCandidates(h, currentCandidates.toTypedArray())
            }
        }
    }

    @Synchronized
    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            nativeClose(h)
        }
    }

    private external fun nativeOpen(modelPath: String, nThreads: Int): Long
    private external fun nativePrefetch(modelPath: String)
    private external fun nativeSetCandidates(handle: Long, candidates: Array<String>?): Int
    private external fun nativeTranscribe(handle: Long, pcm: FloatArray, language: String?): String
    private external fun nativeLastAvgLogProb(handle: Long): Float
    private external fun nativeLastBeamMargin(handle: Long): Float
    private external fun nativeClose(handle: Long)

    companion object {
        init {
            System.loadLibrary("transcribe_jni")
        }
    }
}
