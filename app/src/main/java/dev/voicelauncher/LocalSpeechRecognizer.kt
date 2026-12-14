package dev.voicelauncher

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

data class SpeechResult(
    val text: String,
    val avgLogProb: Float,
    val samples: FloatArray? = null,
    val speechDurMs: Double = 0.0,
    val beamMargin: Float = 0f,
    val nbest: List<Pair<String, Float>> = emptyList(),
)

private data class SpeculativeDecodeResult(
    val tr: TranscribeResult,
    val padded: FloatArray,
    val gain: Float,
    val elapsedMs: Long,
    val segSamplesCount: Int,
    val preRollCount: Int,
    val lang: String?,
)

class LocalSpeechRecognizer(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val nativeLibDir: String? = context.applicationInfo?.nativeLibraryDir
    private val modelsDir = File(context.filesDir, "models")
    private val recordingsDir = File(context.filesDir, "recordings")
    private val logFile = File(context.filesDir, "voice.log")
    private var engine: TranscribeEngine? = null
    private var vad: Vad? = null
    private val vadLock = Any()
    private var denoiser: OnlineSpeechDenoiser? = null
    private val denoiserLock = Any()

    @Volatile
    private var lastModelTouchMs: Long = 0L

    @Volatile
    var language: String? = null

    fun prefetchIfCold(minIdleMs: Long = 5_000L) {
        val activeEngine = engine ?: return
        val now = System.currentTimeMillis()
        if (now - lastModelTouchMs < minIdleMs) return
        lastModelTouchMs = now
        activeEngine.prefetch()
    }

    private fun detectOptimalAsrThreads(): Int {
        val total = Runtime.getRuntime().availableProcessors()
        if (total <= 2) return total.coerceAtLeast(1)
        val freqs = LongArray(total)
        var minFreq = Long.MAX_VALUE
        var maxFreq = 0L
        for (i in 0 until total) {
            val f = runCatching {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                    .readText().trim().toLong()
            }.getOrDefault(0L)
            if (f > 0L) {
                freqs[i] = f
                if (f < minFreq) minFreq = f
                if (f > maxFreq) maxFreq = f
            }
        }
        if (minFreq < maxFreq && maxFreq > 0L) {
            val perfCores = freqs.count { it > minFreq }
            if (perfCores >= 2) {
                return perfCores.coerceIn(2, 6)
            }
        }
        return total.coerceIn(2, 4)
    }

    fun prepare() {
        if (engine != null && vad != null) return

        val vadModel = File(modelsDir, "silero_vad.onnx")
        require(vadModel.exists()) { "Missing VAD model: ${vadModel.absolutePath}" }

        val ggufModel = findAsrModel()
            ?: error("Missing GGUF model in ${modelsDir.absolutePath}")

        val threads = detectOptimalAsrThreads()
        val created = TranscribeEngine(ggufModel.absolutePath, nThreads = threads, nativeLibDir = nativeLibDir)
        // Tiny silent warmup so mmap weights are paged in before the first utterance.
        created.transcribe(FloatArray(3200), language = null)
        lastModelTouchMs = System.currentTimeMillis()
        engine = created

        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadModel.absolutePath,
                threshold = 0.18f,
                minSilenceDuration = 0.10f,
                minSpeechDuration = 0.10f,
                windowSize = WINDOW_SIZE,
                maxSpeechDuration = 3.5f,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
        )
        vad = Vad(assetManager = null, config = vadConfig)

        val gtcrnModel = File(modelsDir, "gtcrn_simple.onnx")
        if (!gtcrnModel.exists()) {
            runCatching {
                modelsDir.mkdirs()
                appContext.assets.open("models/gtcrn_simple.onnx").use { input ->
                    gtcrnModel.outputStream().use { output -> input.copyTo(output) }
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed to extract gtcrn_simple.onnx from assets: ${e.message}")
            }
        }
        if (gtcrnModel.exists()) {
            runCatching {
                val d0 = System.currentTimeMillis()
                val d = OnlineSpeechDenoiser(
                    assetManager = null,
                    config = OnlineSpeechDenoiserConfig(
                        model = OfflineSpeechDenoiserModelConfig(
                            gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = gtcrnModel.absolutePath),
                            numThreads = 1,
                            provider = "cpu",
                        ),
                    ),
                )
                d.run(FloatArray(WINDOW_SIZE), SAMPLE_RATE)
                d.reset()
                denoiser = d
                Log.d(TAG, "GTCRN OnlineSpeechDenoiser initialized in ${System.currentTimeMillis() - d0}ms (frameShift=${d.frameShiftInSamples})")
            }.onFailure { e ->
                Log.w(TAG, "GTCRN OnlineSpeechDenoiser init failed, falling back to HPF-only: ${e.message}")
            }
        }
        Log.d(TAG, "ASR (${ggufModel.name}, threads=$threads, libDir=$nativeLibDir) + Silero VAD initialized")
    }

    fun setCandidates(candidates: List<String>) {
        val nodes = engine?.setCandidates(candidates) ?: -1
        Log.d(TAG, "Constraint trie updated: ${candidates.size} apps -> $nodes nodes")
    }

    fun transcribeUnconstrained(paddedSamples: FloatArray): String {
        val activeEngine = engine ?: return ""
        val t0 = System.currentTimeMillis()
        val lang = language
        val text = activeEngine.transcribeUnconstrained(paddedSamples, language = lang)
        val elapsed = System.currentTimeMillis() - t0
        Log.d(TAG, "Cohere2Nano-Unconstrained (${elapsed}ms, lang=${lang ?: "auto"}): '$text'")
        return text
    }

    private fun findAsrModel(): File? {
        val files = modelsDir.listFiles() ?: return null
        val ggufs = files
            .filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
            .sortedBy { it.name }
        return ggufs.firstOrNull { it.name.contains("cohere", ignoreCase = true) && it.name.contains("Q4_0", ignoreCase = true) }
            ?: ggufs.firstOrNull { it.name.contains("cohere", ignoreCase = true) }
            ?: ggufs.firstOrNull { it.name.contains("sensevoice", ignoreCase = true) }
            ?: ggufs.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    fun listen(
        recordOnly: Boolean = false,
        useVoiceCommunication: Boolean = false,
        onAudioBands: (FloatArray) -> Unit = {},
        canEarlyFire: (String) -> Boolean = { false },
        isSameApp: (String, String) -> Boolean = { _, _ -> false },
    ): Flow<SpeechResult> = flow {
        val activeEngine = requireNotNull(engine) { "TranscribeEngine not prepared" }
        val activeVad = requireNotNull(vad) { "VAD not prepared" }
        synchronized(vadLock) {
            activeVad.reset()
        }
        if (recordOnly && !recordingsDir.exists()) {
            recordingsDir.mkdirs()
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuf, WINDOW_SIZE * 4)
        // Use MIC when no speaker media is playing for full natural sensitivity to soft muttering ("ボソ声").
        // Switch to VOICE_RECOGNITION + AEC only while speaker media is active to suppress playback echo.
        val audioSource = if (useVoiceCommunication) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val audioRecord = AudioRecord(
            audioSource,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize,
        )
        val aec = if (useVoiceCommunication && AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply {
                    enabled = true
                }
            }.getOrNull()
        } else {
            null
        }
        val srcName = if (useVoiceCommunication) "VOICE_RECOGNITION" else "MIC"
        Log.d(TAG, "AudioRecord source=$srcName (ducked=$useVoiceCommunication), AEC available=${AcousticEchoCanceler.isAvailable()}, enabled=${aec?.enabled == true}")

        val shortBuffer = ShortArray(WINDOW_SIZE)
        val floatBuffer = FloatArray(WINDOW_SIZE)
        val hpfBuffer = FloatArray(WINDOW_SIZE)
        val bandMags = FloatArray(BAND_FREQS.size)
        val bandLevels = FloatArray(BAND_FREQS.size)
        val ringBuf = FloatArray(HISTORY_SAMPLES)
        var totalWritten = 0L
        var noiseFloor = 0.0025f
        var vadNoiseFloor = 0.0020f
        var smoothVadGain = 1.0f
        var hpfPrevX = 0f
        var hpfPrevY = 0f

        val specScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var speechActive = false
        var speechStartSample = 0L
        var lastVoiceSample = 0L
        var specJob: Deferred<SpeculativeDecodeResult>? = null
        var specEndSample = 0L
        var specSegLen = 0
        var specInvalidated = false

        synchronized(denoiserLock) {
            denoiser?.reset()
        }
        audioRecord.startRecording()
        try {
            while (currentCoroutineContext().isActive) {
                val read = audioRecord.read(shortBuffer, 0, WINDOW_SIZE)
                if (read <= 0) continue

                var sumSq = 0.0
                for (i in 0 until read) {
                    val v = shortBuffer[i] / 32768.0f
                    floatBuffer[i] = v
                    ringBuf[((totalWritten + i) % HISTORY_SAMPLES).toInt()] = v
                    // Continuous 1st-order ~80Hz HPF for RMS & VAD: removes AC hum / handling rumble
                    // without touching clean raw PCM in ringBuf.
                    val y = 0.9695f * (hpfPrevY + v - hpfPrevX)
                    hpfPrevX = v
                    hpfPrevY = y
                    hpfBuffer[i] = y
                    sumSq += (y * y).toDouble()
                }
                totalWritten += read

                val rms = kotlin.math.sqrt(sumSq / read).toFloat()
                // Track ambient noise floor gently so quiet rooms and noisy rooms both settle to crisp dots
                noiseFloor = if (rms < noiseFloor) {
                    noiseFloor * 0.90f + rms * 0.10f
                } else if (rms < noiseFloor * 1.6f) {
                    noiseFloor * 0.985f + rms * 0.015f
                } else {
                    noiseFloor
                }.coerceIn(0.0006f, 0.015f)

                // Smooth noise-gated pre-VAD expander on HPF'd audio:
                // - 1.0x during silence/room-hum so GTCRN & Silero VAD stay calm (zero 3s hangs)
                // - Smoothly boosts soft muttering ("ボソ声") up to 16.0x (targeting RMS ~0.08)
                //   before GTCRN so quiet voice is extracted while sniffles/taps are suppressed.
                val vadGate = maxOf(noiseFloor * 1.35f, 0.0007f)
                val targetVadGain = if (rms <= vadGate) {
                    1.0f
                } else {
                    val g = (0.08f / rms).coerceIn(1.0f, 16.0f)
                    val ramp = (((rms / vadGate) - 1.0f) * 2.5f).coerceIn(0f, 1f)
                    1.0f + (g - 1.0f) * ramp
                }
                smoothVadGain = if (targetVadGain > smoothVadGain) {
                    smoothVadGain * 0.45f + targetVadGain * 0.55f
                } else {
                    smoothVadGain * 0.55f + targetVadGain * 0.45f
                }
                val boostedVad = if (smoothVadGain > 1.02f) {
                    FloatArray(read) { i -> (hpfBuffer[i] * smoothVadGain).coerceIn(-1f, 1f) }
                } else if (read == WINDOW_SIZE) {
                    hpfBuffer
                } else {
                    hpfBuffer.copyOf(read)
                }

                // Neural voice extraction (GTCRN): suppresses non-speech impulses (taps, knocks, sniffles)
                // before Silero VAD and waveform visualization, while ringBuf preserves clean raw PCM for ASR.
                val vadSamples = synchronized(denoiserLock) {
                    val d = denoiser
                    if (d != null) d.run(boostedVad, SAMPLE_RATE).samples else boostedVad
                }
                val vadRms = if (vadSamples.isNotEmpty()) {
                    var vSum = 0.0
                    for (s in vadSamples) vSum += (s * s).toDouble()
                    kotlin.math.sqrt(vSum / vadSamples.size).toFloat()
                } else {
                    0f
                }
                vadNoiseFloor = if (vadRms < vadNoiseFloor) {
                    vadNoiseFloor * 0.90f + vadRms * 0.10f
                } else if (vadRms < vadNoiseFloor * 1.6f) {
                    vadNoiseFloor * 0.985f + vadRms * 0.015f
                } else {
                    vadNoiseFloor
                }.coerceIn(0.0006f, 0.025f)

                computeAudioBands(vadSamples, vadRms, vadNoiseFloor, bandMags, bandLevels)
                onAudioBands(bandLevels)

                val readySegments = mutableListOf<Pair<FloatArray, FloatArray>>()
                var vadSpeechNow = false
                synchronized(vadLock) {
                    if (vad != null && vadSamples.isNotEmpty()) {
                        activeVad.acceptWaveform(vadSamples)
                        vadSpeechNow = activeVad.isSpeechDetected()
                        while (!activeVad.empty()) {
                            val seg = activeVad.front()
                            val segStart = seg.start.toLong()
                            val oldestAvail = maxOf(0L, totalWritten - HISTORY_SAMPLES)
                            val preStart = maxOf(oldestAvail, segStart - PRE_ROLL_SAMPLES)
                            val preLen = (segStart - preStart).coerceIn(0L, PRE_ROLL_SAMPLES.toLong()).toInt()
                            val preRoll = FloatArray(preLen)
                            for (k in 0 until preLen) {
                                preRoll[k] = ringBuf[((preStart + k) % HISTORY_SAMPLES).toInt()]
                            }
                            // Pull un-boosted original PCM from ringBuf when available so ASR gets clean audio
                            val segLen = seg.samples.size
                            val rawSeg = if (segStart >= oldestAvail && segStart + segLen <= totalWritten) {
                                FloatArray(segLen) { k ->
                                    ringBuf[((segStart + k) % HISTORY_SAMPLES).toInt()]
                                }
                            } else {
                                seg.samples.copyOf()
                            }
                            readySegments.add(rawSeg to preRoll)
                            activeVad.pop()
                        }
                    }
                }

                // Speculative early decode: overlap ASR inference with VAD end-of-speech silence window
                // Supports multi-word re-triggering and confidence-gated early fire for non-colliding apps.
                if (readySegments.isEmpty()) {
                    if (!speechActive && vadSpeechNow) {
                        speechActive = true
                        speechStartSample = maxOf(0L, totalWritten - WINDOW_SIZE * 4L)
                        lastVoiceSample = totalWritten
                        specInvalidated = false
                    } else if (speechActive && !vadSpeechNow) {
                        speechActive = false
                        val curSpec = specJob
                        if (curSpec != null) {
                            specInvalidated = true
                            if (curSpec.isCompleted) specJob = null
                        }
                    }

                    if (speechActive) {
                        // Re-arm speculative decode if an earlier 1st-word decode was invalidated and has finished
                        val existingSpec = specJob
                        if (existingSpec != null && specInvalidated && existingSpec.isCompleted) {
                            specJob = null
                            specInvalidated = false
                        }

                        val voiceRmsThreshold = maxOf(vadNoiseFloor * 1.45f, 0.0035f)
                        if (vadRms > voiceRmsThreshold) {
                            lastVoiceSample = totalWritten
                            if (specJob != null && totalWritten > specEndSample) {
                                specInvalidated = true
                            }
                        } else {
                            val activeSpecNow = specJob
                            val quietSamples = totalWritten - lastVoiceSample

                            // 2-tier confidence-gated early fire: if speculative decode already finished
                            // and the matched app is not a prefix of another app, launch without waiting for full VAD tail.
                            // Tier 1 (ultra-confident): fires at 64ms quiet; Tier 2 (confident): fires at 96ms quiet.
                            if (
                                activeSpecNow != null &&
                                !specInvalidated &&
                                activeSpecNow.isCompleted &&
                                !recordOnly &&
                                quietSamples >= 2L * WINDOW_SIZE
                            ) {
                                val specOut = runCatching { activeSpecNow.getCompleted() }.getOrNull()
                                val trCand = specOut?.tr
                                val unanimous = trCand != null && trCand.nbest.size >= 2 &&
                                    trCand.nbest.drop(1).all { isSameApp(trCand.text, it.first) }
                                val tier1 = trCand != null &&
                                    trCand.avgLogProb > -0.60f &&
                                    (trCand.beamMargin >= 1.00f || unanimous)
                                val tier2 = trCand != null &&
                                    quietSamples >= 3L * WINDOW_SIZE &&
                                    trCand.avgLogProb > -0.95f &&
                                    (trCand.beamMargin >= 0.65f || unanimous)
                                if (
                                    specOut != null &&
                                    trCand != null &&
                                    trCand.text.isNotEmpty() &&
                                    (tier1 || tier2) &&
                                    canEarlyFire(trCand.text)
                                ) {
                                    lastModelTouchMs = System.currentTimeMillis()
                                    val quietMs = (quietSamples * 1000L) / SAMPLE_RATE
                                    val tr = specOut.tr
                                    val gainTag = if (specOut.gain > 1.05f) ", gain=${"%.1f".format(specOut.gain)}x" else ""
                                    val msg = "Cohere2Nano-FastTrie [EARLY-FIRE] (quiet=${quietMs}ms, asr=${specOut.elapsedMs}ms, lang=${specOut.lang ?: "auto"}, logp=${"%.2f".format(tr.avgLogProb)}, mgn=${"%.2f".format(tr.beamMargin)}$gainTag, ${specOut.segSamplesCount}+pre${specOut.preRollCount} samples): '${tr.text}'"
                                    Log.d(TAG, msg)
                                    runCatching { logFile.appendText("${System.currentTimeMillis()} $msg\n") }
                                    synchronized(vadLock) {
                                        vad?.reset()
                                    }
                                    speechActive = false
                                    specJob = null
                                    specInvalidated = false
                                    val segDurMs = specOut.segSamplesCount * 1000.0 / SAMPLE_RATE
                                    emit(SpeechResult(tr.text, tr.avgLogProb, specOut.padded, segDurMs, tr.beamMargin, tr.nbest))
                                    continue
                                }
                            }

                            val speechLenNow = lastVoiceSample - speechStartSample
                            val minSpecQuiet = if (speechLenNow >= 2048L) 1L * WINDOW_SIZE else 2L * WINDOW_SIZE
                            if (
                                specJob == null &&
                                !recordOnly &&
                                speechLenNow >= 1536L &&
                                quietSamples >= minSpecQuiet
                            ) {
                                val oldestAvail = maxOf(0L, totalWritten - HISTORY_SAMPLES)
                                val segStart = maxOf(oldestAvail, speechStartSample)
                                val segEnd = minOf(totalWritten, lastVoiceSample + 2L * WINDOW_SIZE)
                                val segLen = (segEnd - segStart).toInt()
                                if (segLen >= 1536) {
                                    val preStart = maxOf(oldestAvail, segStart - PRE_ROLL_SAMPLES)
                                    val preLen = (segStart - preStart).coerceIn(0L, PRE_ROLL_SAMPLES.toLong()).toInt()
                                    val padded = FloatArray(PAD_SAMPLES + preLen + segLen + PAD_SAMPLES)
                                    for (k in 0 until preLen) {
                                        padded[PAD_SAMPLES + k] = ringBuf[((preStart + k) % HISTORY_SAMPLES).toInt()]
                                    }
                                    for (k in 0 until segLen) {
                                        padded[PAD_SAMPLES + preLen + k] = ringBuf[((segStart + k) % HISTORY_SAMPLES).toInt()]
                                    }
                                    val gain = normalizeQuietSpeech(padded, PAD_SAMPLES + preLen, segLen, noiseFloor)
                                    val lang = language
                                    specEndSample = totalWritten
                                    specSegLen = segLen
                                    specInvalidated = false
                                    specJob = specScope.async {
                                        val t0 = System.currentTimeMillis()
                                        val tr = activeEngine.transcribe(padded, language = lang)
                                        val elapsed = System.currentTimeMillis() - t0
                                        SpeculativeDecodeResult(tr, padded, gain, elapsed, segLen, preLen, lang)
                                    }
                                }
                            }
                        }
                    }
                }

                for ((segSamples, preRoll) in readySegments) {
                    speechActive = false
                    val segDurMs = segSamples.size * 1000.0 / SAMPLE_RATE
                    if (recordOnly) {
                        specJob?.cancel()
                        specJob = null
                        emit(SpeechResult("${segDurMs.toInt()}ms", 0f, segSamples, segDurMs))
                        continue
                    }

                    val activeSpec = specJob
                    val canUseSpec = activeSpec != null &&
                        !specInvalidated &&
                        abs(segSamples.size - specSegLen) <= WINDOW_SIZE * 4
                    specJob = null
                    specInvalidated = false

                    if (canUseSpec) {
                        val waitT0 = System.currentTimeMillis()
                        val specOut = activeSpec.await()
                        val tr = specOut.tr
                        val sameAppTie = tr.nbest.size >= 2 && isSameApp(tr.nbest[0].first, tr.nbest[1].first)
                        if (tr.text.isNotEmpty() && tr.avgLogProb >= -1.10f && (tr.beamMargin >= 0.25f || sameAppTie)) {
                            lastModelTouchMs = System.currentTimeMillis()
                            val waitMs = lastModelTouchMs - waitT0
                            val gainTag = if (specOut.gain > 1.05f) ", gain=${"%.1f".format(specOut.gain)}x" else ""
                            val msg = "Cohere2Nano-FastTrie [SPEC] (wait=${waitMs}ms, asr=${specOut.elapsedMs}ms, lang=${specOut.lang ?: "auto"}, logp=${"%.2f".format(tr.avgLogProb)}, mgn=${"%.2f".format(tr.beamMargin)}$gainTag, ${specOut.segSamplesCount}+pre${specOut.preRollCount} samples): '${tr.text}'"
                            Log.d(TAG, msg)
                            runCatching { logFile.appendText("${System.currentTimeMillis()} $msg\n") }
                            emit(SpeechResult(tr.text, tr.avgLogProb, specOut.padded, segDurMs, tr.beamMargin, tr.nbest))
                            continue
                        }
                    } else if (activeSpec != null) {
                        runCatching { activeSpec.join() }
                    }

                    val t0 = System.currentTimeMillis()
                    val padded = FloatArray(PAD_SAMPLES + preRoll.size + segSamples.size + PAD_SAMPLES)
                    preRoll.copyInto(padded, destinationOffset = PAD_SAMPLES)
                    segSamples.copyInto(padded, destinationOffset = PAD_SAMPLES + preRoll.size)
                    val gain = normalizeQuietSpeech(padded, PAD_SAMPLES + preRoll.size, segSamples.size, noiseFloor)
                    val lang = language
                    val tr = activeEngine.transcribe(padded, language = lang)
                    val text = tr.text
                    val avgLogProb = tr.avgLogProb
                    val beamMargin = tr.beamMargin
                    lastModelTouchMs = System.currentTimeMillis()
                    val elapsed = lastModelTouchMs - t0
                    val gainTag = if (gain > 1.05f) ", gain=${"%.1f".format(gain)}x" else ""
                    val msg = "Cohere2Nano-FastTrie (${elapsed}ms, lang=${lang ?: "auto"}, logp=${"%.2f".format(avgLogProb)}, mgn=${"%.2f".format(beamMargin)}$gainTag, ${segSamples.size}+pre${preRoll.size} samples): '$text'"
                    Log.d(TAG, msg)
                    runCatching { logFile.appendText("${System.currentTimeMillis()} $msg\n") }
                    if (text.isNotEmpty()) {
                        emit(SpeechResult(text, avgLogProb, padded, segDurMs, beamMargin, tr.nbest))
                    }
                }
            }
        } finally {
            specScope.cancel()
            runCatching { aec?.release() }
            runCatching { audioRecord.stop() }
            audioRecord.release()
        }
    }.flowOn(Dispatchers.Default)

    private fun computeAudioBands(
        vadSamples: FloatArray,
        vadRms: Float,
        vadNoiseFloor: Float,
        bandMags: FloatArray,
        bandLevels: FloatArray,
    ) {
        val visualGate = maxOf(vadNoiseFloor * 1.8f, 0.0035f)
        if (vadRms <= visualGate || vadSamples.isEmpty()) {
            bandLevels.fill(0f)
            return
        }
        val ratio = vadRms / visualGate
        val voiceEnergy = (kotlin.math.ln(ratio.toDouble()) / kotlin.math.ln(6.5)).toFloat().coerceIn(0.15f, 1f)
        var maxMag = 1e-6f
        for (b in BAND_COEFFS.indices) {
            val coeff = BAND_COEFFS[b]
            var s1 = 0f
            var s2 = 0f
            for (i in vadSamples.indices) {
                val s0 = vadSamples[i] + coeff * s1 - s2
                s2 = s1
                s1 = s0
            }
            val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0f)
            val mag = kotlin.math.sqrt(power)
            bandMags[b] = mag
            if (mag > maxMag) maxMag = mag
        }
        for (b in bandMags.indices) {
            val rel = kotlin.math.sqrt((bandMags[b] / maxMag).coerceIn(0f, 1f))
            bandLevels[b] = (voiceEnergy * BAND_WEIGHTS[b] * (0.40f + 0.60f * rel)).coerceIn(0f, 1f)
        }
    }

    /**
     * Captures a free-form voice prompt while [isHeld] remains true (push-to-talk, up to 30s),
     * drains a short tail after release to avoid clipping the final syllable, then decodes
     * the captured speech with Cohere unconstrained decoding for the LLM screen agent.
     */
    @SuppressLint("MissingPermission")
    suspend fun recordFreeformPushToTalk(
        isHeld: () -> Boolean,
        useVoiceCommunication: Boolean = false,
        onAudioBands: (FloatArray) -> Unit = {},
        onRecordingStopped: () -> Unit = {},
    ): String = withContext(Dispatchers.Default) {
        val activeEngine = requireNotNull(engine) { "TranscribeEngine not prepared" }
        val activeVad = requireNotNull(vad) { "VAD not prepared" }
        synchronized(vadLock) {
            activeVad.reset()
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuf, WINDOW_SIZE * 4)
        val audioSource = if (useVoiceCommunication) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val audioRecord = AudioRecord(
            audioSource,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize,
        )
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            Log.e(TAG, "AudioRecord failed to initialize for push-to-talk")
            return@withContext ""
        }
        val aec = if (useVoiceCommunication && AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply {
                    enabled = true
                }
            }.getOrNull()
        } else {
            null
        }

        val shortBuffer = ShortArray(WINDOW_SIZE)
        val floatBuffer = FloatArray(WINDOW_SIZE)
        val hpfBuffer = FloatArray(WINDOW_SIZE)
        val bandMags = FloatArray(BAND_FREQS.size)
        val bandLevels = FloatArray(BAND_FREQS.size)
        val maxSamples = SAMPLE_RATE * PTT_MAX_DURATION_SEC
        val captured = FloatArray(maxSamples)
        var capturedLen = 0

        var noiseFloor = 0.0025f
        var vadNoiseFloor = 0.0020f
        var smoothVadGain = 1.0f
        var hpfPrevX = 0f
        var hpfPrevY = 0f
        var firstSpeechSample = -1
        var lastSpeechSample = -1
        var tailWindowsRemaining = -1

        synchronized(denoiserLock) {
            denoiser?.reset()
        }
        audioRecord.startRecording()
        try {
            while (currentCoroutineContext().isActive && capturedLen < maxSamples) {
                val heldNow = isHeld()
                if (!heldNow) {
                    if (tailWindowsRemaining < 0) {
                        tailWindowsRemaining = PTT_TAIL_WINDOWS_AFTER_RELEASE
                    }
                    if (tailWindowsRemaining == 0) {
                        break
                    }
                    tailWindowsRemaining--
                }

                val read = audioRecord.read(shortBuffer, 0, WINDOW_SIZE)
                if (read < 0) break
                if (read == 0) continue

                var sumSq = 0.0
                for (i in 0 until read) {
                    val v = shortBuffer[i] / 32768.0f
                    floatBuffer[i] = v
                    val y = 0.9695f * (hpfPrevY + v - hpfPrevX)
                    hpfPrevX = v
                    hpfPrevY = y
                    hpfBuffer[i] = y
                    sumSq += (y * y).toDouble()
                }

                val chunkStart = capturedLen
                val toCopy = minOf(read, maxSamples - capturedLen)
                if (toCopy > 0) {
                    floatBuffer.copyInto(captured, destinationOffset = capturedLen, endIndex = toCopy)
                    capturedLen += toCopy
                }

                val rms = kotlin.math.sqrt(sumSq / read).toFloat()
                noiseFloor = if (rms < noiseFloor) {
                    noiseFloor * 0.90f + rms * 0.10f
                } else if (rms < noiseFloor * 1.6f) {
                    noiseFloor * 0.985f + rms * 0.015f
                } else {
                    noiseFloor
                }.coerceIn(0.0006f, 0.015f)

                val vadGate = maxOf(noiseFloor * 1.35f, 0.0007f)
                val targetVadGain = if (rms <= vadGate) {
                    1.0f
                } else {
                    val g = (0.08f / rms).coerceIn(1.0f, 16.0f)
                    val ramp = (((rms / vadGate) - 1.0f) * 2.5f).coerceIn(0f, 1f)
                    1.0f + (g - 1.0f) * ramp
                }
                smoothVadGain = if (targetVadGain > smoothVadGain) {
                    smoothVadGain * 0.45f + targetVadGain * 0.55f
                } else {
                    smoothVadGain * 0.55f + targetVadGain * 0.45f
                }
                val boostedVad = if (smoothVadGain > 1.02f) {
                    FloatArray(read) { i -> (hpfBuffer[i] * smoothVadGain).coerceIn(-0.98f, 0.98f) }
                } else {
                    hpfBuffer.copyOf(read)
                }

                val vadInput = synchronized(denoiserLock) {
                    val d = denoiser
                    if (d != null) {
                        val out = d.run(boostedVad, SAMPLE_RATE).samples
                        if (out.size == read) out else boostedVad
                    } else {
                        boostedVad
                    }
                }

                var vadSumSq = 0.0
                for (i in 0 until read) {
                    val s = vadInput[i]
                    vadSumSq += (s * s).toDouble()
                }
                val vadRms = kotlin.math.sqrt(vadSumSq / read).toFloat()
                vadNoiseFloor = if (vadRms < vadNoiseFloor) {
                    vadNoiseFloor * 0.90f + vadRms * 0.10f
                } else if (vadRms < vadNoiseFloor * 1.6f) {
                    vadNoiseFloor * 0.985f + vadRms * 0.015f
                } else {
                    vadNoiseFloor
                }.coerceIn(0.0006f, 0.025f)

                if (heldNow) {
                    computeAudioBands(vadInput, vadRms, vadNoiseFloor, bandMags, bandLevels)
                    onAudioBands(bandLevels)
                }

                synchronized(vadLock) {
                    if (vad != null) {
                        activeVad.acceptWaveform(vadInput)
                        val speechNow = activeVad.isSpeechDetected()
                        if (speechNow) {
                            if (firstSpeechSample < 0) {
                                firstSpeechSample = chunkStart
                            }
                            lastSpeechSample = capturedLen
                        }
                        while (!activeVad.empty()) {
                            val seg = activeVad.front()
                            val segStart = seg.start.coerceIn(0, capturedLen)
                            val segEnd = (seg.start + seg.samples.size).coerceIn(segStart, capturedLen)
                            if (firstSpeechSample < 0 || segStart < firstSpeechSample) {
                                firstSpeechSample = segStart
                            }
                            if (segEnd > lastSpeechSample) {
                                lastSpeechSample = segEnd
                            }
                            activeVad.pop()
                        }
                    }
                }
            }
        } finally {
            runCatching { aec?.release() }
            runCatching { audioRecord.stop() }
            audioRecord.release()
        }

        currentCoroutineContext().ensureActive()
        onRecordingStopped()

        if (firstSpeechSample < 0 || lastSpeechSample <= firstSpeechSample || capturedLen < MIN_PTT_AUDIO_SAMPLES) {
            Log.d(TAG, "Cohere2Nano-PTT skipped: no speech detected (${capturedLen * 1000L / SAMPLE_RATE}ms held)")
            return@withContext ""
        }

        val trimStart = (firstSpeechSample - PTT_PRE_ROLL_SAMPLES).coerceAtLeast(0)
        val trimEnd = (lastSpeechSample + PTT_POST_ROLL_SAMPLES).coerceAtMost(capturedLen)
        val speechLen = trimEnd - trimStart
        if (speechLen < MIN_PTT_AUDIO_SAMPLES) {
            return@withContext ""
        }

        val padded = FloatArray(PAD_SAMPLES + speechLen + PAD_SAMPLES)
        captured.copyInto(padded, destinationOffset = PAD_SAMPLES, startIndex = trimStart, endIndex = trimEnd)
        val gain = normalizeQuietSpeech(padded, PAD_SAMPLES, speechLen, noiseFloor)
        val t0 = System.currentTimeMillis()
        val rawText = activeEngine.transcribeUnconstrained(padded, language = language).trim()
        val elapsed = System.currentTimeMillis() - t0
        lastModelTouchMs = System.currentTimeMillis()
        val durMs = (speechLen * 1000L) / SAMPLE_RATE
        val totalMs = (capturedLen * 1000L) / SAMPLE_RATE
        Log.d(TAG, "Cohere2Nano-PTT (${elapsed}ms, gain=${"%.1f".format(gain)}x, ${durMs}ms/${totalMs}ms): '$rawText'")
        runCatching {
            logFile.appendText("${System.currentTimeMillis()} Cohere2Nano-PTT (${elapsed}ms, ${durMs}ms/${totalMs}ms): '$rawText'\n")
        }

        currentCoroutineContext().ensureActive()
        val cleanedCheck = rawText.trim('。', '、', '.', ',', '!', '?', '！', '？', ' ', '　')
        if (cleanedCheck.isEmpty()) "" else rawText
    }

    private fun normalizeQuietSpeech(
        padded: FloatArray,
        speechOffset: Int,
        speechLen: Int,
        noiseFloor: Float = 0.001f,
    ): Float {
        // 1st-order ~80Hz high-pass filter at 16kHz (RC/(RC+dt)=0.9695): strips DC offset & handling rumble
        // before energy measurement and gain amplification (<0.1ms).
        if (padded.isNotEmpty()) {
            var prevX = padded[0]
            var prevY = 0f
            for (i in padded.indices) {
                val x = padded[i]
                val y = 0.9695f * (prevY + x - prevX)
                padded[i] = y
                prevX = x
                prevY = y
            }
        }
        var peak = 0f
        var sumSq = 0.0
        val end = minOf(padded.size, speechOffset + speechLen)
        val count = (end - speechOffset).coerceAtLeast(1)
        for (i in speechOffset until end) {
            val s = padded[i]
            val a = abs(s)
            if (a > peak) peak = a
            sumSq += (s * s).toDouble()
        }
        val speechRms = kotlin.math.sqrt(sumSq / count).toFloat()
        // Leave pure silence / room-hum and already-loud speech untouched.
        if (peak < 0.0008f || speechRms < maxOf(noiseFloor * 1.15f, 0.00035f) || peak >= 0.45f) {
            return 1.0f
        }
        // RMS-aware gain targeting normal conversational level (~0.09 RMS) so soft muttering ("ボソ声")
        // isn't crushed by a single plosive spike, with smooth tanh soft-limiting above 0.85.
        val rmsGain = 0.09f / speechRms
        val peakGain = 0.65f / peak
        val gain = maxOf(peakGain, minOf(rmsGain, peakGain * 2.5f)).coerceIn(1.0f, 40.0f)
        for (i in padded.indices) {
            val v = padded[i] * gain
            padded[i] = when {
                v > 0.85f -> 0.85f + 0.14f * kotlin.math.tanh(((v - 0.85f) / 0.14f).toDouble()).toFloat()
                v < -0.85f -> -0.85f + 0.14f * kotlin.math.tanh(((v + 0.85f) / 0.14f).toDouble()).toFloat()
                else -> v
            }
        }
        return gain
    }

    fun saveWav16kMono(samples: FloatArray, outFile: File) {
        val dataSize = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataSize)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(dataSize)
        }.array()
        DataOutputStream(outFile.outputStream().buffered()).use { out ->
            out.write(header)
            val pcmBuf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) {
                val clamped = (s * 32767.0f).toInt().coerceIn(-32768, 32767).toShort()
                pcmBuf.putShort(clamped)
            }
            out.write(pcmBuf.array())
        }
    }

    override fun close() {
        synchronized(vadLock) {
            vad?.release()
            vad = null
        }
        synchronized(denoiserLock) {
            denoiser?.release()
            denoiser = null
        }
        engine?.close()
        engine = null
    }

    companion object {
        private const val TAG = "VoiceLauncher"
        private const val SAMPLE_RATE = 16000
        private const val WINDOW_SIZE = 512
        private const val PAD_SAMPLES = 1000
        private const val PRE_ROLL_SAMPLES = 2400 // exact 150ms before segment.start
        private const val PTT_PRE_ROLL_SAMPLES = 4800 // 300ms before first VAD speech sample
        private const val PTT_POST_ROLL_SAMPLES = 4000 // 250ms after last VAD speech sample
        private const val MIN_PTT_AUDIO_SAMPLES = 1600 // 100ms minimum trimmed audio
        private const val PTT_MAX_DURATION_SEC = 30
        private const val PTT_TAIL_WINDOWS_AFTER_RELEASE = 4 // ~128ms tail to avoid clipping final syllable
        private const val HISTORY_SAMPLES = 160000 // 10s circular PCM history
        private const val NOISE_GATE_RMS = 0.014f
        private val BAND_FREQS = floatArrayOf(260f, 520f, 950f, 1450f, 2100f, 1150f, 400f)
        private val BAND_WEIGHTS = floatArrayOf(0.55f, 0.78f, 0.95f, 1.0f, 0.95f, 0.78f, 0.55f)
        private val BAND_COEFFS = FloatArray(BAND_FREQS.size) { i ->
            (2.0 * kotlin.math.cos(2.0 * kotlin.math.PI * BAND_FREQS[i] / SAMPLE_RATE)).toFloat()
        }
    }
}
