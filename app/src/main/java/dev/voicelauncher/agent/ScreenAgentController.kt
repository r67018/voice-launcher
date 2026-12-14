package dev.voicelauncher.agent

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import dev.voicelauncher.AppMatcher
import dev.voicelauncher.LaunchableApp
import dev.voicelauncher.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

data class AgentResult(
    val success: Boolean,
    val message: String,
    val steps: Int,
    val cancelledByUser: Boolean = false,
    val answer: String? = null,
)

data class AgentModelConfig(
    val id: String = "",
    val baseUrl: String = "",
    val modelId: String = "",
    val apiKey: String = "",
    val displayName: String = "",
    val reasoningEffort: String = "",
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && modelId.isNotBlank()

    fun resolvedLabel(): String {
        val custom = displayName.trim()
        if (custom.isNotEmpty()) return custom
        val model = modelId.trim()
        if (model.isEmpty()) return "未設定"
        return model.substringAfterLast('/').take(24)
    }

    companion object {
        val REASONING_EFFORT_OPTIONS: List<String> = listOf(
            "",
            "none",
            "minimal",
            "low",
            "medium",
            "high",
            "xhigh",
        )

        fun normalizeReasoningEffort(raw: String?): String {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return if (normalized in REASONING_EFFORT_OPTIONS) normalized else ""
        }
    }
}

class ScreenAgentController(
    private val context: Context,
    private val appMatcher: AppMatcher,
    private val appsProvider: () -> List<LaunchableApp>,
) {
    private val audioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
    }

    private val engineLock = Any()
    private var cachedEngine: OpenAiCompatibleEngine? = null
    private var cachedEngineKey: String? = null
    private val idleHandler = Handler(Looper.getMainLooper())
    private val idleUnloadRunnable = Runnable {
        Thread { unloadCachedEngine() }.start()
    }

    fun unloadCachedEngine() {
        idleHandler.removeCallbacks(idleUnloadRunnable)
        synchronized(engineLock) {
            cachedEngine?.close()
            cachedEngine = null
            cachedEngineKey = null
        }
    }

    fun cancelActive() {
        OpenAiCompatibleEngine.cancelActive()
    }

    private fun acquireEngine(
        config: AgentModelConfig,
        onLoading: () -> Unit,
    ): OpenAiCompatibleEngine {
        idleHandler.removeCallbacks(idleUnloadRunnable)
        val effort = AgentModelConfig.normalizeReasoningEffort(config.reasoningEffort)
        val cacheKey = "${config.id}:${config.baseUrl}:${config.modelId}:$effort:${config.apiKey.hashCode()}"
        synchronized(engineLock) {
            val existing = cachedEngine
            if (existing != null && cachedEngineKey == cacheKey) {
                return existing
            }
            existing?.close()
            cachedEngine = null
            cachedEngineKey = null
        }
        onLoading()
        val created = OpenAiCompatibleEngine(
            baseUrl = config.baseUrl,
            modelId = config.modelId,
            apiKey = config.apiKey,
            reasoningEffort = effort,
        )
        synchronized(engineLock) {
            cachedEngine = created
            cachedEngineKey = cacheKey
        }
        return created
    }

    private fun scheduleIdleUnload() {
        idleHandler.removeCallbacks(idleUnloadRunnable)
        idleHandler.postDelayed(idleUnloadRunnable, IDLE_UNLOAD_MS)
    }

    fun listModels(): List<AgentModelConfig> = AgentModelStore.listModels(context)

    fun getSelectedModel(): AgentModelConfig? = AgentModelStore.getSelectedModel(context)

    fun setSelectedModelId(id: String) {
        if (AgentModelStore.setSelectedModelId(context, id)) {
            Thread { unloadCachedEngine() }.start()
        }
    }

    fun selectModelByQuery(query: String): Boolean {
        val changed = AgentModelStore.selectModelByQuery(context, query)
        if (changed) {
            Thread { unloadCachedEngine() }.start()
        }
        return changed
    }

    fun upsertModel(config: AgentModelConfig, select: Boolean = true): AgentModelConfig {
        val saved = AgentModelStore.upsertModel(context, config, select = select)
        Thread { unloadCachedEngine() }.start()
        return saved
    }

    fun deleteModel(id: String) {
        AgentModelStore.deleteModel(context, id)
        Thread { unloadCachedEngine() }.start()
    }

    suspend fun runGoal(
        goal: String,
        onStatus: (String) -> Unit,
    ): AgentResult = withContext(Dispatchers.IO) {
        val service = ScreenAgentAccessibilityService.instance
            ?: return@withContext AgentResult(false, context.getString(R.string.agent_a11y_not_enabled), 0)

        val selectedModel = getSelectedModel()?.takeIf { it.isConfigured }
            ?: return@withContext AgentResult(false, context.getString(R.string.agent_model_not_configured), 0)

        val logFile = File(context.filesDir, "agent.log")
        fun logLine(msg: String) {
            Log.i(TAG, msg)
            runCatching { logFile.appendText("${System.currentTimeMillis()} $msg\n") }
        }

        val effortLog = selectedModel.reasoningEffort.ifEmpty { "default" }
        logLine("=== START goal='$goal' model=${selectedModel.modelId} effort=$effortLog url=${selectedModel.baseUrl} ===")

        val engine = try {
            acquireEngine(selectedModel) { onStatus("準備中…") }
        } catch (t: Throwable) {
            if (!isActive) throw CancellationException()
            logLine("Load failed: ${t.message}")
            return@withContext AgentResult(false, "API初期化失敗: ${t.message}", 0)
        }

        val turns = mutableListOf<AgentTurn>()
        val userChoices = mutableListOf<Pair<String, String>>()
        var lastExecutedAct: String? = null
        var lastResult: String? = null
        var pendingScroll: PendingScrollCheck? = null
        var consecutiveNoMoveScrolls = 0
        var actionStep = 0
        var userAskCount = 0
        var turn = 0
        val maxTurns = MAX_STEPS + MAX_USER_ASKS
        try {
            while (actionStep < MAX_STEPS && turn < maxTurns) {
                if (!isActive) throw CancellationException()
                turn++
                val displayStep = (actionStep + 1).coerceAtMost(MAX_STEPS)

                var pkg = service.currentPackageName()
                var pkgTries = 0
                while (pkg == null && pkgTries < 8) {
                    delay(100)
                    if (!isActive) throw CancellationException()
                    pkg = service.currentPackageName()
                    pkgTries++
                }
                val currentPkg = pkg ?: "unknown"

                onStatus("考えています $displayStep/$MAX_STEPS")
                val onHomeLauncher = currentPkg == context.packageName
                val checkVisualStability = !onHomeLauncher &&
                    (lastExecutedAct == "tap" || lastExecutedAct == "tap_xy" || lastExecutedAct == "back")
                val screenshot = if (!onHomeLauncher) {
                    service.captureScreenshot(
                        maxHeight = 1024,
                        waitForVisualStability = checkVisualStability,
                    )
                } else {
                    null
                }
                val scrollState = if (!onHomeLauncher) {
                    service.inspectVerticalScrollState()
                } else {
                    VerticalScrollState.UNKNOWN
                }
                val mediaPlaying = !onHomeLauncher && runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
                if (screenshot != null &&
                    (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                ) {
                    val ext = if (screenshot.mimeType == "image/jpeg") "jpg" else "png"
                    val staleExt = if (ext == "jpg") "png" else "jpg"
                    runCatching {
                        File(context.filesDir, "last_agent_shot.$ext").writeBytes(screenshot.bytes)
                        File(context.filesDir, "last_agent_shot.$staleExt").delete()
                    }
                }

                val scrollCheck = pendingScroll
                pendingScroll = null
                if (scrollCheck != null && screenshot != null && currentPkg == scrollCheck.packageName) {
                    val diff = evaluateScrollVisualDiff(
                        prevPixels = scrollCheck.gridPixels,
                        prevW = scrollCheck.gridWidth,
                        prevH = scrollCheck.gridHeight,
                        curr = screenshot,
                        dir = scrollCheck.dir,
                        anchorYRatio = scrollCheck.anchorYRatio,
                    )
                    if (diff != null && diff.unchanged) {
                        consecutiveNoMoveScrolls++
                        val note = if (consecutiveNoMoveScrolls >= 2) {
                            " [NO VISUAL CHANGE x$consecutiveNoMoveScrolls: screen did not move — do NOT repeat scroll(${scrollCheck.dir}); switch category/tab, use search, scroll another direction, or ask_user/stop]"
                        } else {
                            " [NO VISUAL CHANGE: screen did not move — reached boundary/end in this direction or area is not scrollable; do NOT repeat scroll(${scrollCheck.dir}), try another tab/category, search, or opposite direction]"
                        }
                        lastResult = (lastResult ?: "scroll(${scrollCheck.dir})") + note
                        logLine(
                            "step=$displayStep scroll_check=unchanged dir=${scrollCheck.dir} streak=$consecutiveNoMoveScrolls global=${"%.3f".format(Locale.ROOT, diff.globalChangedFrac)} band=${"%.3f".format(Locale.ROOT, diff.bandChangedFrac)}",
                        )
                    } else {
                        consecutiveNoMoveScrolls = 0
                        if (diff != null) {
                            Log.d(
                                TAG,
                                "step=$displayStep scroll_check=moved dir=${scrollCheck.dir} global=${"%.3f".format(Locale.ROOT, diff.globalChangedFrac)} band=${"%.3f".format(Locale.ROOT, diff.bandChangedFrac)}",
                            )
                        }
                    }
                } else if (scrollCheck != null) {
                    consecutiveNoMoveScrolls = 0
                }

                val messages = buildMessages(
                    goal = goal,
                    packageName = currentPkg,
                    screenshot = screenshot,
                    scrollState = scrollState,
                    mediaPlaying = mediaPlaying,
                    userChoices = userChoices,
                    recentTurns = turns.takeLast(HISTORY_WINDOW),
                    lastResult = lastResult,
                )
                val raw = try {
                    engine.complete(
                        messages = messages,
                        maxTokens = 1024,
                    ).trim()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    if (!isActive) throw CancellationException()
                    val msg = (t.message ?: t.javaClass.simpleName).replace('\n', ' ').take(160)
                    logLine("=== API ERROR steps=$displayStep msg=$msg ===")
                    return@withContext AgentResult(false, msg, displayStep)
                }
                if (!isActive) throw CancellationException()
                val imgTag = screenshot?.let { "${it.width}x${it.height}" } ?: "none"
                val scrollTag = when (scrollState) {
                    VerticalScrollState.CAN_SCROLL_DOWN -> " scroll=more_below"
                    VerticalScrollState.AT_BOTTOM -> " scroll=at_bottom"
                    VerticalScrollState.UNKNOWN -> ""
                }
                val mediaTag = if (mediaPlaying) " media=playing" else ""
                val animTag = if ((screenshot?.waitedForMotionMs ?: 0L) > 0L) " visualAnim=${screenshot!!.waitedForMotionMs}ms" else ""
                logLine("step=$displayStep app=$currentPkg img=$imgTag$scrollTag$mediaTag$animTag raw=$raw")

                val rawJson = extractJsonObject(raw) ?: if (raw.startsWith("{\"act\":\"done\"")) {
                    val partialReason = Regex("\"reason\"\\s*:\\s*\"([^\"]*)")
                        .find(raw)?.groupValues?.getOrNull(1).orEmpty()
                        .ifBlank { context.getString(R.string.agent_done_default_reason) }
                    val partialAnswer = Regex("\"answer\"\\s*:\\s*\"([^\"]*)")
                        .find(raw)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                    JSONObject().apply {
                        put("act", "done")
                        put("reason", partialReason)
                        if (partialAnswer.isNotEmpty()) {
                            put("answer", partialAnswer)
                        }
                    }
                } else {
                    null
                }
                if (rawJson == null) {
                    actionStep++
                    lastResult = "invalid_json (previous response could not be parsed; output ONLY one raw JSON object)"
                    logLine("step=$displayStep result=$lastResult")
                    continue
                }
                val plannedActions = parsePlannedActions(rawJson)
                if (plannedActions.isEmpty()) {
                    actionStep++
                    lastResult = "invalid_json (missing 'act' or non-empty 'actions' array)"
                    logLine("step=$displayStep result=$lastResult")
                    continue
                }

                val turnSummary = buildTurnSummary(
                    step = displayStep,
                    packageName = currentPkg,
                    screenshot = screenshot,
                    previousResult = lastResult,
                )
                // Omit transient "why" notes from prior turns to reduce history tokens and prevent
                // hasty early guesses from anchoring later reasoning steps.
                val cleanAssistantJson = sanitizeAssistantHistoryJson(rawJson, plannedActions)

                val firstAction = plannedActions.first()
                val firstAct = firstAction.optString("act")
                if (firstAct == "done" || firstAct == "stop" || firstAct == "ask_user" || firstAct == "ask" || firstAct == "choose") {
                    lastExecutedAct = firstAct
                    consecutiveNoMoveScrolls = 0
                    when (firstAct) {
                        "done" -> {
                            val reason = firstAction.optString("reason", "").trim()
                                .ifEmpty { context.getString(R.string.agent_done_default_reason) }
                            val answer = parseOptionalAnswer(firstAction)
                            val answerTag = if (answer != null) " answer=${answer.replace('\n', ' ')}" else ""
                            logLine("=== DONE steps=$displayStep reason=$reason$answerTag ===")
                            return@withContext AgentResult(
                                success = true,
                                message = reason,
                                steps = displayStep,
                                answer = answer,
                            )
                        }
                        "stop" -> {
                            val reason = firstAction.optString("reason", "").trim()
                                .ifEmpty { context.getString(R.string.agent_failure_default_reason) }
                            logLine("=== STOP steps=$displayStep reason=$reason ===")
                            return@withContext AgentResult(false, reason, displayStep)
                        }
                        else -> {
                            val reqs = parseAskUserQuestions(firstAction)
                            if (reqs.isEmpty()) {
                                actionStep++
                                turns.add(AgentTurn(turnSummary, cleanAssistantJson))
                                lastResult = "ask_user failed: provide at least 2 concrete options in 'options' (or valid 'questions' entries)"
                                logLine("step=$displayStep result=$lastResult")
                                continue
                            }
                            if (userAskCount >= MAX_USER_ASKS) {
                                actionStep++
                                turns.add(AgentTurn(turnSummary, cleanAssistantJson))
                                lastResult = "ask_user limit reached ($MAX_USER_ASKS); proceed with the best option or stop"
                                logLine("step=$displayStep result=$lastResult")
                                continue
                            }
                            userAskCount++
                            if (reqs.size == 1) {
                                val r = reqs.first()
                                logLine("step=$displayStep ask_user question='${r.question}' options=${r.options.joinToString(" | ")}")
                            } else {
                                val summary = reqs.joinToString(" || ") { r ->
                                    "'${r.question}'=[${r.options.joinToString(" | ")}]"
                                }
                                logLine("step=$displayStep ask_user batch(${reqs.size}) $summary")
                            }
                            service.setOverlayWaitingForUser(true)
                            val initialStatus = if (reqs.size > 1) {
                                "選択待ち 1/${reqs.size}: ${reqs.first().question.take(16)}"
                            } else {
                                "選択待ち: ${reqs.first().question.take(18)}"
                            }
                            onStatus(initialStatus)
                            val choiceResult = try {
                                awaitUserChoices(service, reqs) { idx, q ->
                                    if (reqs.size > 1) {
                                        onStatus("選択待ち ${idx + 1}/${reqs.size}: ${q.question.take(16)}")
                                    }
                                }
                            } finally {
                                service.setOverlayWaitingForUser(false)
                            }
                            if (!isActive) throw CancellationException()
                            when (choiceResult) {
                                is UserChoiceResult.Selected -> {
                                    val q = reqs.first().question
                                    val chosen = choiceResult.label
                                    logLine("step=$displayStep user_choice='$chosen'")
                                    val existingIdx = userChoices.indexOfFirst { it.first == q }
                                    if (existingIdx >= 0) {
                                        userChoices[existingIdx] = q to chosen
                                    } else {
                                        userChoices.add(q to chosen)
                                    }
                                    turns.add(AgentTurn(turnSummary, cleanAssistantJson))
                                    lastResult = "ask_user('$q') -> user selected '$chosen'"
                                    onStatus("選択: ${chosen.take(18)}")
                                    awaitChoiceDismissSettled(service)
                                }
                                is UserChoiceResult.SelectedBatch -> {
                                    val answers = choiceResult.answers
                                    val formatted = answers.joinToString("; ") { (q, a) -> "'$q'='$a'" }
                                    logLine("step=$displayStep user_choices(${answers.size})=$formatted")
                                    for ((q, a) in answers) {
                                        val existingIdx = userChoices.indexOfFirst { it.first == q }
                                        if (existingIdx >= 0) {
                                            userChoices[existingIdx] = q to a
                                        } else {
                                            userChoices.add(q to a)
                                        }
                                    }
                                    turns.add(AgentTurn(turnSummary, cleanAssistantJson))
                                    lastResult = "ask_user(${answers.size} choices) -> user selected $formatted"
                                    onStatus("${answers.size}件を選択済み")
                                    awaitChoiceDismissSettled(service)
                                }
                                UserChoiceResult.Cancelled -> {
                                    logLine("=== USER CANCELLED CHOICE steps=$actionStep ===")
                                    return@withContext AgentResult(
                                        success = false,
                                        message = context.getString(R.string.agent_choice_cancelled_toast),
                                        steps = actionStep,
                                        cancelledByUser = true,
                                    )
                                }
                                UserChoiceResult.TimedOut -> {
                                    logLine("=== USER CHOICE TIMEOUT steps=$actionStep ===")
                                    return@withContext AgentResult(
                                        success = false,
                                        message = context.getString(R.string.agent_choice_timeout_reason),
                                        steps = actionStep,
                                    )
                                }
                            }
                        }
                    }
                    continue
                }

                // Unified single-action or batched-action executor with strict inter-action guards.
                actionStep++
                val isBatch = plannedActions.size > 1
                val stepResults = mutableListOf<String>()
                var batchAbortedReason: String? = null
                var batchBaseGrid: IntArray? = screenshot?.gridPixels
                val batchGridW = screenshot?.gridWidth ?: 0
                val batchGridH = screenshot?.gridHeight ?: 0
                var prevActionStartMs = 0L
                var prevSettleSawScroll = false
                var prevAct: String? = null
                var lastWasSearchSubmit = false
                var executedCount = 0

                for (batchIdx in plannedActions.indices) {
                    if (!isActive) throw CancellationException()
                    val itemJson = plannedActions[batchIdx]
                    val act = itemJson.optString("act")
                    val hasMoreAfter = batchIdx < plannedActions.lastIndex
                    val nextAction = if (hasMoreAfter) plannedActions[batchIdx + 1] else null
                    val nextAct = nextAction?.optString("act")
                    val nextIsFocusType = nextAction != null &&
                        (nextAct == "type" || nextAct == "type_xy") &&
                        (parseOptionalCoord(nextAction, "x") == null || parseOptionalCoord(nextAction, "y") == null)
                    val batchPrefix = if (isBatch) "(${batchIdx + 1}/${plannedActions.size}) " else ""

                    // Enforce runtime safety guards before executing any follow-up action in a batch.
                    if (batchIdx > 0) {
                        if (act in BATCH_NON_CHAINABLE_ACTS) {
                            batchAbortedReason = "visual verification required before '$act'"
                            break
                        }
                        val livePkg = service.currentPackageName()
                        if (livePkg != null && livePkg != currentPkg) {
                            batchAbortedReason = "app changed ($currentPkg -> $livePkg)"
                            break
                        }
                        val isCoordType = (act == "type" || act == "type_xy") &&
                            parseOptionalCoord(itemJson, "x") != null &&
                            parseOptionalCoord(itemJson, "y") != null
                        val needsUnchangedLayout = act == "tap" || act == "tap_xy" || isCoordType ||
                            (act == "scroll" && (prevAct == "tap" || prevAct == "tap_xy"))
                        if (needsUnchangedLayout) {
                            if (service.lastWindowChangeElapsedMs() >= prevActionStartMs) {
                                batchAbortedReason = "window/dialog changed after $prevAct"
                                break
                            }
                            if (prevSettleSawScroll) {
                                batchAbortedReason = "screen auto-scrolled after $prevAct"
                                break
                            }
                            val baseGrid = batchBaseGrid
                            if (baseGrid != null) {
                                val probeGrid = service.captureVisualGridProbe()
                                if (probeGrid != null) {
                                    val layoutDiff = service.computeBodyLayoutDiffFrac(baseGrid, probeGrid)
                                    if (layoutDiff >= BATCH_LAYOUT_SHIFT_THRESHOLD) {
                                        batchAbortedReason = "screen layout changed (${"%.0f".format(Locale.ROOT, layoutDiff * 100)}%) after $prevAct"
                                        break
                                    }
                                    batchBaseGrid = probeGrid
                                }
                            }
                        } else if (act == "scroll" && prevAct == "scroll") {
                            val baseGrid = batchBaseGrid
                            if (baseGrid != null) {
                                val probeGrid = service.captureVisualGridProbe()
                                if (probeGrid != null) {
                                    val movedDiff = service.computeBodyLayoutDiffFrac(baseGrid, probeGrid)
                                    if (movedDiff < 0.025f) {
                                        batchAbortedReason = "previous scroll hit boundary"
                                        break
                                    }
                                    batchBaseGrid = probeGrid
                                }
                            }
                        }
                    }

                    lastExecutedAct = act
                    if (act != "scroll") {
                        consecutiveNoMoveScrolls = 0
                    }

                    var actionOk = false
                    var stopBatchAfterThis = false
                    var actionStartMs = SystemClock.elapsedRealtime()
                    var settleOutcome = SettleOutcome(0L, sawScroll = false)
                    var subResult: String

                    when (act) {
                        "open_settings" -> {
                            val target = itemJson.optString("target", "main")
                            onStatus("${batchPrefix}設定を開いています…")
                            actionStartMs = SystemClock.elapsedRealtime()
                            actionOk = openSettingsScreen(target)
                            subResult = "open_settings($target) -> $actionOk"
                            if (actionOk) {
                                settleOutcome = awaitUiSettle(
                                    service = service,
                                    actionStartElapsedMs = actionStartMs,
                                    minWaitMs = 260L,
                                    quietMs = 220L,
                                    noEventWaitMs = 600L,
                                    maxWaitMs = 1000L,
                                )
                            }
                            stopBatchAfterThis = true
                        }
                        "open_app" -> {
                            val name = itemJson.optString("text", "").ifBlank { itemJson.optString("target", "") }
                            val resolved = resolveAppFromPhrase(name, isExplicitAppName = true)
                            if (resolved != null && resolved.packageName == currentPkg) {
                                subResult = "App '${resolved.label}' is already open; use tap/type/scroll on the screen instead."
                                actionOk = false
                                stopBatchAfterThis = true
                            } else {
                                onStatus("${batchPrefix}$name を起動中…")
                                actionStartMs = SystemClock.elapsedRealtime()
                                val launched = openAppByName(name)
                                if (launched != null) {
                                    actionOk = true
                                    subResult = "Opened '${launched.label}'"
                                    settleOutcome = awaitUiSettle(
                                        service = service,
                                        actionStartElapsedMs = actionStartMs,
                                        minWaitMs = 300L,
                                        quietMs = 240L,
                                        noEventWaitMs = 700L,
                                        maxWaitMs = 1350L,
                                        expectedPackage = launched.packageName,
                                    )
                                } else {
                                    val hints = appMatcher.rankCandidates(name, appsProvider(), limit = 4)
                                        .joinToString(", ") { it.label }
                                    subResult = "App '$name' NOT FOUND (try one of: $hints)"
                                    delay(120)
                                }
                                stopBatchAfterThis = true
                            }
                        }
                        "tap", "tap_xy" -> {
                            val x = parseCoord(itemJson, "x")
                            val y = parseCoord(itemJson, "y")
                            val expectedLabel = listOf("label", "target", "text")
                                .firstNotNullOfOrNull { key ->
                                    itemJson.optString(key, "").replace('\n', ' ').trim().takeIf { it.isNotEmpty() }
                                }
                            if (screenshot == null) {
                                subResult = "tap($x,$y) -> failed (no screenshot available; use open_app or open_settings on home_launcher)"
                                stopBatchAfterThis = true
                            } else if (x !in 0..screenshot.width || y !in 0..screenshot.height) {
                                subResult = "tap($x,$y) -> out_of_range (image is ${screenshot.width}x${screenshot.height} px; use x=0..${screenshot.width - 1}, y=0..${screenshot.height - 1})"
                                stopBatchAfterThis = true
                            } else {
                                val resolved = service.resolveTapTarget(
                                    x = x,
                                    y = y,
                                    imgW = screenshot.width,
                                    imgH = screenshot.height,
                                    expectedLabel = expectedLabel,
                                )
                                val tapX = resolved.x
                                val tapY = resolved.y
                                val targetLabel = resolved.targetLabel
                                val topGuardY = (screenshot.height * 0.28f).toInt()
                                var blockedByHeadsUp = false
                                if (tapY <= topGuardY && service.hasSystemNotificationOverlayAt(tapX, tapY, screenshot.width, screenshot.height)) {
                                    onStatus("通知を待機中…")
                                    var waited = 0
                                    while (waited < 4 && service.hasSystemNotificationOverlayAt(tapX, tapY, screenshot.width, screenshot.height)) {
                                        delay(1500)
                                        waited++
                                    }
                                    if (service.hasSystemNotificationOverlayAt(tapX, tapY, screenshot.width, screenshot.height)) {
                                        logLine("=== SAFETY GUARD skipped tap($tapX,$tapY) covered by heads-up notification ===")
                                        blockedByHeadsUp = true
                                    }
                                }
                                if (blockedByHeadsUp) {
                                    subResult = "tap skipped — heads-up notification banner was covering top of screen; retry after it dismisses"
                                    stopBatchAfterThis = true
                                } else {
                                    onStatus(
                                        if (!targetLabel.isNullOrBlank()) "${batchPrefix}タップ: ${targetLabel.take(18)}"
                                        else "${batchPrefix}タップ中…",
                                    )
                                    actionStartMs = SystemClock.elapsedRealtime()
                                    actionOk = service.tapAtImageCoord(tapX, tapY, screenshot.width, screenshot.height)
                                    val lblTag = if (!targetLabel.isNullOrBlank()) " tapped='${targetLabel.take(24)}'" else ""
                                    val snapTag = if (resolved.wasSnapped) {
                                        val prevLbl = resolved.snappedFromLabel?.take(20)?.let { " '$it'" }.orEmpty()
                                        " [snapped from (${resolved.snappedFromX},${resolved.snappedFromY})$prevLbl]"
                                    } else {
                                        ""
                                    }
                                    val mismatchTag = if (resolved.labelMismatch && expectedLabel != null && !targetLabel.isNullOrBlank()) {
                                        stopBatchAfterThis = true
                                        " [NOTE: tapped '${targetLabel.take(24)}' differs from label='${expectedLabel.take(24)}' — if wrong, fix immediately before continuing]"
                                    } else {
                                        ""
                                    }
                                    subResult = "tap($tapX, $tapY$lblTag) -> $actionOk$snapTag$mismatchTag"
                                    settleOutcome = if (actionOk) {
                                        when {
                                            hasMoreAfter && nextIsFocusType -> awaitUiSettle(
                                                service = service,
                                                actionStartElapsedMs = actionStartMs,
                                                minWaitMs = 100L,
                                                quietMs = 130L,
                                                noEventWaitMs = 220L,
                                                maxWaitMs = 520L,
                                            )
                                            hasMoreAfter -> awaitUiSettle(
                                                service = service,
                                                actionStartElapsedMs = actionStartMs,
                                                minWaitMs = 160L,
                                                quietMs = 160L,
                                                noEventWaitMs = 240L,
                                                maxWaitMs = 550L,
                                                scrollQuietMs = 300L,
                                                scrollMaxWaitMs = 1200L,
                                            )
                                            else -> awaitUiSettle(
                                                service = service,
                                                actionStartElapsedMs = actionStartMs,
                                                minWaitMs = 180L,
                                                quietMs = 180L,
                                                noEventWaitMs = 260L,
                                                maxWaitMs = 800L,
                                                scrollQuietMs = 340L,
                                                scrollMaxWaitMs = 2400L,
                                            )
                                        }
                                    } else {
                                        stopBatchAfterThis = true
                                        SettleOutcome(120L.also { delay(it) }, sawScroll = false)
                                    }
                                }
                            }
                        }
                        "type", "type_xy" -> {
                            val text = itemJson.optString("text", "")
                            val optX = parseOptionalCoord(itemJson, "x")
                            val optY = parseOptionalCoord(itemJson, "y")
                            val submit = itemJson.optBoolean("submit", false)
                            val useFocusedInput = optX == null || optY == null
                            if (useFocusedInput) {
                                onStatus("${batchPrefix}入力中: ${text.take(16)}")
                                actionStartMs = SystemClock.elapsedRealtime()
                                actionOk = service.typeIntoFocusedInput(text, submit = submit)
                                subResult = if (actionOk) {
                                    "type('$text', submit=$submit) -> ok"
                                } else {
                                    "type('$text') -> FAILED (no focused/open editable input found)"
                                }
                                if (actionOk) {
                                    lastWasSearchSubmit = submit
                                    settleOutcome = if (submit) {
                                        val submitRefMs = service.lastSubmitElapsedMs()
                                            .takeIf { it >= actionStartMs }
                                            ?: SystemClock.elapsedRealtime()
                                        awaitUiSettle(
                                            service = service,
                                            actionStartElapsedMs = submitRefMs,
                                            minWaitMs = 520L,
                                            quietMs = 260L,
                                            noEventWaitMs = 950L,
                                            maxWaitMs = 1300L,
                                        )
                                    } else {
                                        awaitUiSettle(
                                            service = service,
                                            actionStartElapsedMs = actionStartMs,
                                            minWaitMs = 180L,
                                            quietMs = 160L,
                                            noEventWaitMs = 320L,
                                            maxWaitMs = 550L,
                                        )
                                    }
                                    if (submit) stopBatchAfterThis = true
                                } else {
                                    stopBatchAfterThis = true
                                    delay(120)
                                }
                            } else if (screenshot == null) {
                                subResult = "type($optX,$optY) -> failed (no screenshot available; use open_app or open_settings on home_launcher)"
                                stopBatchAfterThis = true
                            } else if (optX !in 0..screenshot.width || optY !in 0..screenshot.height) {
                                subResult = "type($optX,$optY) -> out_of_range (image is ${screenshot.width}x${screenshot.height} px; use x=0..${screenshot.width - 1}, y=0..${screenshot.height - 1})"
                                stopBatchAfterThis = true
                            } else {
                                val topGuardY = (screenshot.height * 0.28f).toInt()
                                var blockedByHeadsUp = false
                                if (optY <= topGuardY && service.hasSystemNotificationOverlayAt(optX, optY, screenshot.width, screenshot.height)) {
                                    onStatus("通知を待機中…")
                                    var waited = 0
                                    while (waited < 4 && service.hasSystemNotificationOverlayAt(optX, optY, screenshot.width, screenshot.height)) {
                                        delay(1500)
                                        waited++
                                    }
                                    if (service.hasSystemNotificationOverlayAt(optX, optY, screenshot.width, screenshot.height)) {
                                        logLine("=== SAFETY GUARD skipped type($optX,$optY) covered by heads-up notification ===")
                                        blockedByHeadsUp = true
                                    }
                                }
                                if (blockedByHeadsUp) {
                                    subResult = "type skipped — heads-up notification banner covering top of screen"
                                    stopBatchAfterThis = true
                                } else {
                                    onStatus("${batchPrefix}入力中: ${text.take(16)}")
                                    actionStartMs = SystemClock.elapsedRealtime()
                                    actionOk = service.typeAtImageCoord(optX, optY, screenshot.width, screenshot.height, text, submit = submit)
                                    subResult = if (actionOk) {
                                        "type('$text', submit=$submit) -> ok"
                                    } else {
                                        "type('$text') -> FAILED (no editable input open here; tap a Search/input control first)"
                                    }
                                    if (actionOk) {
                                        lastWasSearchSubmit = submit
                                        settleOutcome = if (submit) {
                                            val submitRefMs = service.lastSubmitElapsedMs()
                                                .takeIf { it >= actionStartMs }
                                                ?: SystemClock.elapsedRealtime()
                                            awaitUiSettle(
                                                service = service,
                                                actionStartElapsedMs = submitRefMs,
                                                minWaitMs = 520L,
                                                quietMs = 260L,
                                                noEventWaitMs = 950L,
                                                maxWaitMs = 1300L,
                                            )
                                        } else {
                                            awaitUiSettle(
                                                service = service,
                                                actionStartElapsedMs = actionStartMs,
                                                minWaitMs = 180L,
                                                quietMs = 160L,
                                                noEventWaitMs = 320L,
                                                maxWaitMs = 550L,
                                            )
                                        }
                                        if (submit) stopBatchAfterThis = true
                                    } else {
                                        stopBatchAfterThis = true
                                        delay(120)
                                    }
                                }
                            }
                        }
                        "scroll" -> {
                            val dir = itemJson.optString("dir", "down").trim().lowercase(Locale.ROOT)
                                .takeIf { it in setOf("up", "down", "left", "right") } ?: "down"
                            val amount = itemJson.optString("amount", "medium").trim().lowercase(Locale.ROOT)
                                .takeIf { it in setOf("small", "medium", "large") } ?: "medium"
                            val rawX = parseOptionalCoord(itemJson, "x")
                            val rawY = parseOptionalCoord(itemJson, "y")
                            val hasValidAnchor = screenshot != null &&
                                rawX != null && rawY != null &&
                                rawX in 0..screenshot.width && rawY in 0..screenshot.height
                            val statusLabel = when (dir) {
                                "up" -> "${batchPrefix}上にスクロール…"
                                "left" -> "${batchPrefix}左にスクロール…"
                                "right" -> "${batchPrefix}右にスクロール…"
                                else -> "${batchPrefix}下にスクロール…"
                            }
                            onStatus(statusLabel)
                            val anchorShot = if (hasValidAnchor) screenshot else null
                            actionStartMs = SystemClock.elapsedRealtime()
                            actionOk = if (anchorShot != null) {
                                service.scrollDirection(
                                    dir = dir,
                                    anchorX = rawX,
                                    anchorY = rawY,
                                    imgW = anchorShot.width,
                                    imgH = anchorShot.height,
                                    amount = amount,
                                )
                            } else {
                                service.scrollDirection(dir = dir, amount = amount)
                            }
                            val preScrollGrid = batchBaseGrid
                            if (actionOk && preScrollGrid != null && batchGridW > 0 && batchGridH > 0) {
                                val anchorYRatio = if (hasValidAnchor && screenshot.height > 0) {
                                    (rawY.toFloat() / screenshot.height.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    null
                                }
                                pendingScroll = PendingScrollCheck(
                                    packageName = currentPkg,
                                    dir = dir,
                                    gridPixels = preScrollGrid,
                                    gridWidth = batchGridW,
                                    gridHeight = batchGridH,
                                    anchorYRatio = anchorYRatio,
                                )
                            }
                            val anchorTag = if (hasValidAnchor) " at ($rawX,$rawY)" else ""
                            val amountTag = if (amount != "medium") ", amount=$amount" else ""
                            subResult = "scroll($dir$amountTag$anchorTag) -> $actionOk"
                            settleOutcome = if (actionOk) {
                                val postDragMs = SystemClock.elapsedRealtime()
                                awaitUiSettle(
                                    service = service,
                                    actionStartElapsedMs = postDragMs,
                                    minWaitMs = 120L,
                                    quietMs = 140L,
                                    noEventWaitMs = 220L,
                                    maxWaitMs = 420L,
                                    scrollQuietMs = 180L,
                                    scrollMaxWaitMs = 650L,
                                )
                            } else {
                                stopBatchAfterThis = true
                                SettleOutcome(120L.also { delay(it) }, sawScroll = false)
                            }
                        }
                        "back" -> {
                            onStatus("${batchPrefix}戻る…")
                            actionStartMs = SystemClock.elapsedRealtime()
                            actionOk = service.goBack()
                            subResult = "back -> $actionOk"
                            settleOutcome = awaitUiSettle(
                                service = service,
                                actionStartElapsedMs = actionStartMs,
                                minWaitMs = 200L,
                                quietMs = 180L,
                                noEventWaitMs = 400L,
                                maxWaitMs = 650L,
                            )
                            if (!actionOk) stopBatchAfterThis = true
                        }
                        "wait" -> {
                            onStatus("${batchPrefix}読み込み待ち…")
                            actionStartMs = SystemClock.elapsedRealtime()
                            actionOk = true
                            subResult = "wait -> ok"
                            settleOutcome = awaitUiSettle(
                                service = service,
                                actionStartElapsedMs = actionStartMs,
                                minWaitMs = 700L,
                                quietMs = 250L,
                                noEventWaitMs = 1400L,
                                maxWaitMs = 1600L,
                            )
                            stopBatchAfterThis = true
                        }
                        else -> {
                            subResult = "unknown($act)"
                            stopBatchAfterThis = true
                        }
                    }

                    executedCount++
                    stepResults.add(subResult)
                    val animTag = if (settleOutcome.sawScroll) " scrollAnim=true" else ""
                    val idxTag = if (isBatch) " [${batchIdx + 1}/${plannedActions.size}]" else ""
                    logLine("step=$displayStep$idxTag result=$subResult settle=${settleOutcome.elapsedMs}ms$animTag")

                    prevAct = act
                    prevActionStartMs = actionStartMs
                    prevSettleSawScroll = settleOutcome.sawScroll
                    if (stopBatchAfterThis) {
                        if (hasMoreAfter) {
                            batchAbortedReason = if (actionOk) "step ${batchIdx + 1} ($act) requires fresh visual check" else "step ${batchIdx + 1} failed"
                        }
                        break
                    }
                }

                turns.add(AgentTurn(turnSummary, cleanAssistantJson))
                val rawSummary = if (!isBatch) {
                    stepResults.singleOrNull().orEmpty()
                } else {
                    val joined = stepResults.mapIndexed { idx, res -> "[${idx + 1}] $res" }.joinToString(" | ")
                    if (batchAbortedReason != null) {
                        logLine("step=$displayStep batch_aborted executed=$executedCount/${plannedActions.size} reason=$batchAbortedReason")
                        "batch($executedCount/${plannedActions.size}, stopped before #${executedCount + 1}: $batchAbortedReason): $joined"
                    } else {
                        "batch($executedCount/${plannedActions.size}): $joined"
                    }
                }
                lastResult = if (lastWasSearchSubmit) {
                    "$rawSummary [Check that results match ALL requested constraints (artist/creator/brand/store AND title/item; phonetic homophones/stage names with the matching title count as matches). If results are from a DIFFERENT artist/brand or missing, do NOT tap them and do NOT ask_user about them — immediately retry type with an alternate/official spelling, script, symbols, or title/artist alone]"
                } else {
                    rawSummary
                }
            }
            logLine("=== MAX STEPS REACHED ===")
            AgentResult(false, context.getString(R.string.agent_max_steps_reason), actionStep)
        } finally {
            service.setOverlayWaitingForUser(false)
            service.dismissUserChoice(notifyCancel = false)
            scheduleIdleUnload()
        }
    }

    private suspend fun awaitChoiceDismissSettled(service: ScreenAgentAccessibilityService) {
        delay(120)
        if (!service.isImeVisible()) return
        var waited = 0L
        while (waited < 480L && service.isImeVisible()) {
            delay(40)
            waited += 40L
        }
        delay(100)
    }

    private data class SettleOutcome(
        val elapsedMs: Long,
        val sawScroll: Boolean,
    )

    /**
     * Event-driven settle wait after a UI action: exits early once the active window matches
     * [expectedPackage] (when provided) and Accessibility UI events have stayed quiet for [quietMs],
     * falling back cleanly to [noEventWaitMs] when an app emits no events (e.g. WebView/Canvas).
     * When programmatic smooth-scrolling is detected via TYPE_VIEW_SCROLLED, waits for [scrollQuietMs]
     * of quiet up to [scrollMaxWaitMs] so screenshots are never taken mid-animation.
     */
    private suspend fun awaitUiSettle(
        service: ScreenAgentAccessibilityService,
        actionStartElapsedMs: Long,
        minWaitMs: Long,
        quietMs: Long,
        noEventWaitMs: Long,
        maxWaitMs: Long,
        expectedPackage: String? = null,
        scrollQuietMs: Long = quietMs,
        scrollMaxWaitMs: Long = maxWaitMs,
    ): SettleOutcome {
        val waitStart = SystemClock.elapsedRealtime()
        if (minWaitMs > 0L) {
            delay(minWaitMs)
        }
        var sawScroll = false
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val elapsedSinceWait = now - waitStart
            val lastScroll = service.lastScrollEventElapsedMs()
            if (lastScroll >= actionStartElapsedMs) {
                sawScroll = true
            }
            val effectiveMaxWaitMs = if (sawScroll) maxOf(maxWaitMs, scrollMaxWaitMs) else maxWaitMs
            if (elapsedSinceWait >= effectiveMaxWaitMs) {
                return SettleOutcome(elapsedSinceWait, sawScroll)
            }
            val pkgMatched = expectedPackage == null || service.currentPackageName() == expectedPackage
            val lastEvent = maxOf(service.lastUiEventElapsedMs(), lastScroll)
            val sawEvent = lastEvent >= actionStartElapsedMs
            val effectiveQuietMs = if (sawScroll) maxOf(quietMs, scrollQuietMs) else quietMs
            if (pkgMatched) {
                if (sawEvent) {
                    if (now - lastEvent >= effectiveQuietMs) {
                        return SettleOutcome(elapsedSinceWait, sawScroll)
                    }
                } else if (elapsedSinceWait >= noEventWaitMs) {
                    return SettleOutcome(elapsedSinceWait, sawScroll)
                }
            }
            val remaining = effectiveMaxWaitMs - elapsedSinceWait
            delay(minOf(40L, remaining).coerceAtLeast(1L))
        }
    }

    private fun openSettingsScreen(target: String): Boolean {
        val action = when (target.lowercase(Locale.ROOT)) {
            "developer" -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return runCatching {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            context.startActivity(intent)
            true
        }.getOrElse {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                )
                true
            }.getOrDefault(false)
        }
    }

    private fun openAppByName(name: String): LaunchableApp? {
        if (name.isBlank()) return null
        val match = resolveAppFromPhrase(name, isExplicitAppName = true) ?: return null
        val launch = context.packageManager.getLaunchIntentForPackage(match.packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching {
            context.startActivity(launch)
            true
        }.getOrDefault(false)
        return if (ok) match else null
    }

    /**
     * Resolves an installed app from an app name (or unambiguous exact chunk in a phrase)
     * by reusing AppMatcher's exact + universal eSpeak IPA / ICU phonetic matcher.
     */
    private fun resolveAppFromPhrase(phrase: String, isExplicitAppName: Boolean = false): LaunchableApp? {
        val apps = appsProvider()
        if (apps.isEmpty() || phrase.isBlank()) return null

        appMatcher.match(phrase, apps).app?.let { return it }

        if (isExplicitAppName) {
            val normPhrase = dev.voicelauncher.AppCatalog.normalize(phrase)
            if (normPhrase.length >= 2) {
                apps.firstOrNull { app ->
                    app.normalizedLabel == normPhrase || normPhrase in app.normalizedAliases
                }?.let { return it }
            }
            val directFallback = appMatcher.classifyFallback(phrase, apps, limit = 4)
            directFallback.autoLaunchApp?.let { return it }
            if (directFallback.candidates.isNotEmpty() && directFallback.topScore >= 0.70 && directFallback.margin >= 0.04) {
                return directFallback.candidates.first()
            }
        }

        val chunkMatches = linkedSetOf<LaunchableApp>()
        val chunks = phrase.split(UNIVERSAL_CHUNK_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.length >= 2 }
        for (chunk in chunks) {
            appMatcher.match(chunk, apps).app?.let { chunkMatches.add(it) }
        }
        if (chunkMatches.size == 1) {
            return chunkMatches.first()
        }

        return findUnambiguousAppMention(phrase, apps)
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        runCatching { JSONObject(raw) }.getOrNull()?.let { return it }
        val start = raw.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until raw.length) {
            val ch = raw[i]
            if (inStr) {
                if (esc) {
                    esc = false
                } else if (ch == '\\') {
                    esc = true
                } else if (ch == '"') {
                    inStr = false
                }
            } else {
                when (ch) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return runCatching { JSONObject(raw.substring(start, i + 1)) }.getOrNull()
                        }
                    }
                }
            }
        }
        return null
    }

    private suspend fun awaitUserChoices(
        service: ScreenAgentAccessibilityService,
        questions: List<UserChoiceQuestion>,
        onStepChanged: ((Int, UserChoiceQuestion) -> Unit)? = null,
    ): UserChoiceResult {
        return withTimeoutOrNull(USER_CHOICE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val resumed = AtomicBoolean(false)
                cont.invokeOnCancellation {
                    if (resumed.compareAndSet(false, true)) {
                        service.dismissUserChoice(notifyCancel = false)
                    }
                }
                service.showUserChoices(questions, onStepChanged) { result ->
                    if (resumed.compareAndSet(false, true)) {
                        cont.resume(result)
                    }
                }
            }
        } ?: run {
            service.dismissUserChoice(notifyCancel = false)
            UserChoiceResult.TimedOut
        }
    }

    private fun parseSingleAskUserQuestion(json: JSONObject): UserChoiceQuestion? {
        val question = listOf("question", "prompt", "message", "title", "label", "reason")
            .firstNotNullOfOrNull { key ->
                json.optString(key, "").replace('\n', ' ').trim().takeIf { it.isNotEmpty() }
            }
            ?.take(120)
            ?: context.getString(R.string.agent_choice_default_question)

        val rawOptions = mutableListOf<String>()
        val arr = json.optJSONArray("options")
            ?: json.optJSONArray("choices")
            ?: json.optJSONArray("items")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.opt(i) ?: continue
                val label = when (item) {
                    is String -> item
                    is JSONObject -> listOf("label", "text", "title", "name", "value")
                        .firstNotNullOfOrNull { k -> item.optString(k, "").trim().takeIf { it.isNotEmpty() } }
                        .orEmpty()
                    else -> item.toString()
                }.replace('\n', ' ').trim().take(60)
                if (label.isNotEmpty()) {
                    rawOptions.add(label)
                }
            }
        } else {
            val strOpts = listOf("options", "choices")
                .firstNotNullOfOrNull { key -> json.optString(key, "").trim().takeIf { it.isNotEmpty() } }
            if (strOpts != null) {
                strOpts.split(Regex("[,、|\n]+"))
                    .map { it.trim().take(60) }
                    .filter { it.isNotEmpty() }
                    .forEach { rawOptions.add(it) }
            }
        }

        val options = rawOptions.distinct().take(MAX_CHOICE_OPTIONS)
        if (options.size < 2) return null
        return UserChoiceQuestion(question = question, options = options)
    }

    private fun parseAskUserQuestions(json: JSONObject): List<UserChoiceQuestion> {
        val batchArr = json.optJSONArray("questions")
            ?: json.optJSONArray("prompts")
            ?: json.optJSONArray("groups")
        if (batchArr != null && batchArr.length() > 0) {
            val parsed = mutableListOf<UserChoiceQuestion>()
            for (i in 0 until batchArr.length()) {
                val obj = batchArr.optJSONObject(i) ?: continue
                val q = parseSingleAskUserQuestion(obj)
                if (q != null) {
                    parsed.add(q)
                    if (parsed.size >= MAX_BATCH_QUESTIONS) break
                }
            }
            if (parsed.isNotEmpty()) return parsed
        }
        return listOfNotNull(parseSingleAskUserQuestion(json))
    }

    private data class AgentTurn(
        val userSummary: String,
        val assistantJson: String,
    )

    private class PendingScrollCheck(
        val packageName: String,
        val dir: String,
        val gridPixels: IntArray,
        val gridWidth: Int,
        val gridHeight: Int,
        val anchorYRatio: Float?,
    )

    internal data class ScrollVisualDiff(
        val unchanged: Boolean,
        val globalChangedFrac: Float,
        val bandChangedFrac: Float,
    )

    private fun unwrapActionObject(obj: JSONObject): JSONObject {
        val actObj = obj.optJSONObject("act")
        val nestedKey = actObj?.keys()?.let { if (it.hasNext()) it.next() else null }
        val nestedBody = if (nestedKey != null) actObj.optJSONObject(nestedKey) else null
        return if (nestedKey != null && nestedBody != null) {
            JSONObject(nestedBody.toString()).apply { put("act", nestedKey) }
        } else {
            obj
        }
    }

    private fun parsePlannedActions(rawJson: JSONObject): List<JSONObject> {
        val arr = rawJson.optJSONArray("actions")
            ?: rawJson.optJSONArray("steps")
            ?: rawJson.optJSONArray("batch")
        if (arr != null && arr.length() > 0) {
            val rawList = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val elem = arr.optJSONObject(i) ?: continue
                val unwrapped = unwrapActionObject(elem)
                if (unwrapped.optString("act").isNotBlank()) {
                    rawList.add(unwrapped)
                    if (rawList.size >= MAX_BATCH_ACTIONS) break
                }
            }
            if (rawList.isNotEmpty()) {
                return coalesceTapAndFocusType(rawList)
            }
        }
        val single = unwrapActionObject(rawJson)
        return if (single.optString("act").isNotBlank()) listOf(single) else emptyList()
    }

    /**
     * Coalesces an adjacent `tap(x, y)` immediately followed by a coordinate-less `type(text, submit)`
     * into a single coordinate `type(x, y, text, submit)` so tapping a search bar/icon and typing
     * shares one fast focus-polling path without double settle waits.
     */
    private fun coalesceTapAndFocusType(actions: List<JSONObject>): List<JSONObject> {
        if (actions.size < 2) return actions
        val merged = mutableListOf<JSONObject>()
        var i = 0
        while (i < actions.size) {
            val cur = actions[i]
            val curAct = cur.optString("act")
            val next = actions.getOrNull(i + 1)
            val nextAct = next?.optString("act")
            val curX = parseOptionalCoord(cur, "x")
            val curY = parseOptionalCoord(cur, "y")
            val nextHasCoords = next != null &&
                (parseOptionalCoord(next, "x") != null || parseOptionalCoord(next, "y") != null)
            if ((curAct == "tap" || curAct == "tap_xy") && curX != null && curY != null &&
                (nextAct == "type" || nextAct == "type_xy") && !nextHasCoords
            ) {
                val combined = JSONObject(next.toString()).apply {
                    put("act", "type")
                    put("x", curX)
                    put("y", curY)
                }
                merged.add(combined)
                i += 2
            } else {
                merged.add(cur)
                i++
            }
        }
        return merged
    }

    private fun sanitizeAssistantHistoryJson(rawJson: JSONObject, plannedActions: List<JSONObject>): String {
        if (plannedActions.size <= 1) {
            val single = plannedActions.firstOrNull() ?: rawJson
            return JSONObject(single.toString()).apply { remove("why") }.toString()
        }
        val cleanArr = JSONArray()
        for (item in plannedActions) {
            cleanArr.put(JSONObject(item.toString()).apply { remove("why") })
        }
        return JSONObject().put("actions", cleanArr).toString()
    }

    private fun parseCoord(json: JSONObject, key: String): Int {
        if (!json.has(key) || json.isNull(key)) return -1
        val d = json.optDouble(key, Double.NaN)
        if (!d.isFinite()) return -1
        return Math.round(d).toInt()
    }

    private fun parseOptionalCoord(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        val d = json.optDouble(key, Double.NaN)
        if (!d.isFinite()) return null
        return Math.round(d).toInt()
    }

    private fun parseOptionalAnswer(json: JSONObject): String? {
        if (!json.has("answer") || json.isNull("answer")) return null
        val value = json.opt("answer") ?: return null
        val raw = when (value) {
            is String -> value
            is Number -> value.toString()
            is JSONArray -> buildList {
                for (i in 0 until value.length()) {
                    if (value.isNull(i)) continue
                    val item = value.opt(i)?.toString()?.trim().orEmpty()
                    if (item.isNotEmpty()) add(item)
                }
            }.joinToString("\n")
            else -> return null
        }
        val cleaned = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun buildTurnSummary(
        step: Int,
        packageName: String,
        screenshot: CapturedScreenshot?,
        previousResult: String?,
    ): String {
        val screenTag = if (packageName == context.packageName) {
            "app=home_launcher"
        } else if (screenshot != null) {
            "app=$packageName (${screenshot.width}x${screenshot.height} px)"
        } else {
            "app=$packageName"
        }
        val compactPrevResult = previousResult
            ?.substringBefore(" [Check that results match ALL")
        return if (!compactPrevResult.isNullOrBlank()) {
            "[Step $step] Last action result: $compactPrevResult | Screen: $screenTag"
        } else {
            "[Step $step] Screen: $screenTag"
        }
    }

    private fun buildMessages(
        goal: String,
        packageName: String,
        screenshot: CapturedScreenshot?,
        scrollState: VerticalScrollState,
        mediaPlaying: Boolean,
        userChoices: List<Pair<String, String>>,
        recentTurns: List<AgentTurn>,
        lastResult: String?,
    ): List<OpenAiCompatibleEngine.ChatMessage> {
        val onHomeLauncher = packageName == context.packageName
        val screenSection = if (onHomeLauncher) {
            val allApps = appsProvider()
                .sortedByDescending { appMatcher.usageBonus(it.packageName) }
                .map { it.label }
                .distinct()
                .take(200)
            buildString {
                append("app=home_launcher\n")
                append("Installed apps: ")
                    .append(allApps.joinToString(", "))
                    .append('\n')
            }
        } else {
            buildString {
                append("app=").append(packageName).append('\n')
                when (scrollState) {
                    VerticalScrollState.CAN_SCROLL_DOWN ->
                        append("Scroll state: more content below (scroll down to reveal)\n")
                    VerticalScrollState.AT_BOTTOM ->
                        append("Scroll state: at bottom of scrollable view\n")
                    VerticalScrollState.UNKNOWN -> Unit
                }
                append("Media audio: ")
                    .append(if (mediaPlaying) "PLAYING (audio is currently active)\n" else "silent/idle\n")
            }
        }

        val currentUserText = buildString {
            append("Goal (from voice recognition / ASR — may contain homophones or phonetic/script misrecognitions): ")
                .append(goal).append("\n")
            if (userChoices.isNotEmpty()) {
                append("Confirmed user choices (follow ALL of these and do NOT re-ask already decided choices; apply top-to-bottom and verify each choice was tapped/selected before Add to Cart or Checkout; if a chosen option is scrolled off-screen above or below, scroll to bring it into view and tap it):\n")
                for ((q, a) in userChoices) {
                    append("- ").append(q).append(" -> ").append(a).append("\n")
                }
            }
            if (!lastResult.isNullOrBlank()) {
                append("Last action result: ").append(lastResult).append("\n")
            }
            if (screenshot != null) {
                append("Image: ${screenshot.width}x${screenshot.height} px screenshot ")
                    .append("(pixel coordinates: x=0..${screenshot.width - 1} left-to-right, y=0..${screenshot.height - 1} top-to-bottom).\n")
            }
            append("Current screen:\n").append(screenSection)
            append("Output ONLY one raw JSON object (include \"label\" on \"tap\" for labeled targets; use \"actions\":[...] only when every batched step is unambiguous and already decided; on option/customization/checkout screens with more content below or a list cut off at the bottom, scroll down to inspect everything first — keep pre-selected checkout/account defaults like address, payment method, or saved card as-is, and batch any remaining unresolved customization choices in one ask_user with \"questions\":[...]).")
        }

        return buildList {
            add(OpenAiCompatibleEngine.ChatMessage(role = "system", text = CLOUD_SYSTEM_PROMPT))
            for (t in recentTurns) {
                add(OpenAiCompatibleEngine.ChatMessage(role = "user", text = t.userSummary))
                add(OpenAiCompatibleEngine.ChatMessage(role = "assistant", text = t.assistantJson))
            }
            add(
                OpenAiCompatibleEngine.ChatMessage(
                    role = "user",
                    text = currentUserText,
                    imageBytes = screenshot?.bytes,
                    imageMimeType = screenshot?.mimeType ?: "image/jpeg",
                ),
            )
        }
    }

    companion object {
        private const val TAG = "ScreenAgent"

        private const val MAX_STEPS = 30
        private const val MAX_USER_ASKS = 12
        private const val MAX_CHOICE_OPTIONS = 30
        private const val MAX_BATCH_QUESTIONS = 8
        private const val MAX_BATCH_ACTIONS = 4
        private const val BATCH_LAYOUT_SHIFT_THRESHOLD = 0.18f
        private val BATCH_NON_CHAINABLE_ACTS = setOf(
            "done", "stop", "ask_user", "ask", "choose", "open_app", "open_settings", "wait",
        )
        private const val USER_CHOICE_TIMEOUT_MS = 180_000L
        private const val HISTORY_WINDOW = 12
        private const val IDLE_UNLOAD_MS = 180_000L

        private val UNIVERSAL_CHUNK_SPLIT_REGEX = Regex("[\\s\\p{Z}\\p{P}]+")

        internal fun findUnambiguousAppMention(phrase: String, apps: List<LaunchableApp>): LaunchableApp? {
            val phraseNfkcLow = Normalizer.normalize(phrase, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            val phraseCompact = dev.voicelauncher.AppCatalog.normalize(phrase)
            if (phraseCompact.isEmpty()) return null

            val matchedApps = linkedSetOf<LaunchableApp>()
            for (app in apps) {
                val names = buildList {
                    add(app.label)
                    addAll(app.aliases)
                }
                var appMatched = false
                for (rawName in names) {
                    val nfkcLow = Normalizer.normalize(rawName, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()
                    val compact = dev.voicelauncher.AppCatalog.normalize(rawName)
                    if (compact.length < 3) continue
                    val isAsciiAlnum = compact.all { isAsciiAlnum(it) }
                    if (isAsciiAlnum) {
                        if (containsWithAsciiWordBoundaries(phraseNfkcLow, nfkcLow)) {
                            appMatched = true
                            break
                        }
                    } else if (phraseCompact.contains(compact)) {
                        appMatched = true
                        break
                    }
                }
                if (appMatched) {
                    matchedApps.add(app)
                    if (matchedApps.size > 1) return null
                }
            }
            return matchedApps.singleOrNull()
        }

        private fun containsWithAsciiWordBoundaries(haystack: String, needle: String): Boolean {
            if (needle.isEmpty() || needle.length > haystack.length) return false
            var idx = haystack.indexOf(needle)
            while (idx >= 0) {
                val beforeOk = idx == 0 || !isAsciiAlnum(haystack[idx - 1])
                val afterIdx = idx + needle.length
                val afterOk = afterIdx == haystack.length || !isAsciiAlnum(haystack[afterIdx])
                if (beforeOk && afterOk) return true
                idx = haystack.indexOf(needle, idx + 1)
            }
            return false
        }

        private fun isAsciiAlnum(ch: Char): Boolean = ch in 'a'..'z' || ch in '0'..'9'

        private const val SCROLL_DIFF_CHANNEL_THRESHOLD = 14
        private const val SCROLL_DIFF_BAND_THRESHOLD = 10

        internal fun evaluateScrollVisualDiff(
            prevPixels: IntArray,
            prevW: Int,
            prevH: Int,
            curr: CapturedScreenshot,
            dir: String,
            anchorYRatio: Float?,
        ): ScrollVisualDiff? {
            val currPixels = curr.gridPixels ?: return null
            if (curr.gridWidth != prevW || curr.gridHeight != prevH) return null
            val expectedSize = prevW * prevH
            if (prevW <= 0 || prevH <= 0 || prevPixels.size != expectedSize || currPixels.size != expectedSize) {
                return null
            }
            // Exclude top status bar (~6%) and bottom gesture pill (~4%) so clock/status ticks never count as scrolling.
            val startRow = (prevH * 0.06f).toInt().coerceIn(0, prevH - 1)
            val endRow = (prevH * 0.96f).toInt().coerceIn(startRow + 1, prevH)

            var totalCells = 0
            var changedCells = 0
            for (y in startRow until endRow) {
                val rowOffset = y * prevW
                for (x in 0 until prevW) {
                    val idx = rowOffset + x
                    if (rgbMaxDiff(prevPixels[idx], currPixels[idx]) >= SCROLL_DIFF_CHANNEL_THRESHOLD) {
                        changedCells++
                    }
                    totalCells++
                }
            }
            if (totalCells == 0) return null
            val globalChangedFrac = changedCells.toFloat() / totalCells.toFloat()

            val isHorizontal = dir == "left" || dir == "right"
            if (isHorizontal || anchorYRatio != null) {
                val centerRow = ((anchorYRatio ?: 0.5f) * prevH).toInt().coerceIn(startRow, endRow - 1)
                val bandHalf = if (isHorizontal) 3 else 6
                val bandStart = (centerRow - bandHalf).coerceAtLeast(startRow)
                val bandEnd = (centerRow + bandHalf + 1).coerceAtMost(endRow)
                var bandTotal = 0
                var bandChanged = 0
                for (y in bandStart until bandEnd) {
                    val rowOffset = y * prevW
                    for (x in 0 until prevW) {
                        val idx = rowOffset + x
                        if (rgbMaxDiff(prevPixels[idx], currPixels[idx]) >= SCROLL_DIFF_BAND_THRESHOLD) {
                            bandChanged++
                        }
                        bandTotal++
                    }
                }
                val bandChangedFrac = if (bandTotal > 0) bandChanged.toFloat() / bandTotal.toFloat() else 0f
                val unchanged = if (isHorizontal) {
                    globalChangedFrac < 0.025f && bandChangedFrac < 0.02f
                } else {
                    globalChangedFrac < 0.025f && bandChangedFrac < 0.04f
                }
                return ScrollVisualDiff(unchanged, globalChangedFrac, bandChangedFrac)
            }
            return ScrollVisualDiff(
                unchanged = globalChangedFrac < 0.025f,
                globalChangedFrac = globalChangedFrac,
                bandChangedFrac = globalChangedFrac,
            )
        }

        private fun rgbMaxDiff(c1: Int, c2: Int): Int {
            val dr = kotlin.math.abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
            val dg = kotlin.math.abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
            val db = kotlin.math.abs((c1 and 0xFF) - (c2 and 0xFF))
            return maxOf(dr, dg, db)
        }

        private const val CLOUD_SYSTEM_PROMPT = """You are an autonomous Android UI agent controlling a phone visually from raw screenshots. Output ONLY one raw JSON object per step (no markdown fences, no XML tags, no extra text) with a brief "why" and either a single "act" or a safe multi-step "actions" array.
Coordinate system: pixel coordinates of the attached screenshot (exact dimensions WxH are given with each image; x=0..W-1 left-to-right, y=0..H-1 top-to-bottom).
Available actions:
- {"why":"<brief>","act":"open_app","text":"<exact installed app name>"}
- {"why":"<brief>","act":"open_settings","target":"developer"|"wifi"|"bluetooth"|"display"|"sound"|"battery"|"apps"|"accessibility"|"main"}
- {"why":"<brief>","act":"tap","x":<int>,"y":<int>,"label":"<exact visible text on target, omit for icon-only controls>"}
- {"why":"<brief>","act":"type","x":<int>,"y":<int>,"text":"<text>","submit":true|false}  (taps the input field at x,y and enters text; set submit=true ONLY to submit search/URL queries — prefer official/Latin/symbol spelling over phonetic ASR text — NEVER for chat/message/comment composers)
- {"why":"<brief>","act":"scroll","dir":"down"|"up"|"left"|"right","x":<optional int>,"y":<optional int>,"amount":"small"|"medium"|"large","seen":[<optional strings or {"question":...,"options":[...]} objects already collected while scanning a multi-screen customization/option page>]}  (dir is the direction to reveal more content: down=below, up=above, right=to the right, left=to the left; optionally pass x,y to scroll a specific bar, carousel, or pane; amount is optional, default "medium" ≈ half screen with overlap — use "small" for fine nudges, "large" for scanning long lists or long tab bars)
- {"why":"<brief>","act":"back"}
- {"why":"<brief>","act":"wait"}  (use when the screen is still loading/animating; do NOT tap or scroll just to wait)
- {"why":"<brief>","act":"ask_user","question":"<short, super-casual friendly question in user's language, no parentheses>","options":["<concise option 1>","<concise option 2>",...]}  (for a single unresolved decision)
- {"why":"<brief>","act":"ask_user","questions":[{"question":"<casual friendly question for group 1>","options":["<opt1>","<opt2>",...]},{"question":"<casual friendly question for group 2>","options":["<opt1>","<opt2>",...]}]}  (PREFERRED when a customization/form screen has 2 or more unresolved choice groups so the user can select all of them continuously in one flow without waiting between screens)
- {"why":"<brief>","act":"done","reason":"<short, super-casual friendly summary in user's language, no parentheses>","answer":"<ONLY when Goal asks to look up, check, read, find out, or report specific information — ONLY the bare direct result itself, e.g. 43395, 84%, 192.168.1.12, 晴れ 22°C / 14°C; OMIT completely for action/playback/navigation/order tasks>"}
- {"why":"<brief>","act":"stop","reason":"<short, super-casual friendly heads-up or reason in user's language, no parentheses>"}
- Batch (2 to 4 safe consecutive steps in one turn): {"why":"<brief>","actions":[{...},{...}]}  (e.g. {"why":"Open search and enter query","actions":[{"act":"tap","x":371,"y":103},{"act":"type","text":"Query","submit":true}]}; omit x,y on "type" to type into the input opened by the preceding tap)

Guidelines:
- On `home_launcher`, use `open_app` with an exact name from Installed apps (or `open_settings` for system settings).
- Inside any app, look directly at the screenshot and aim `tap` or `type` at the center of the target UI element using the screenshot's exact pixel dimensions WxH. Whenever tapping a labeled option, tile, radio row, tab, or button, ALWAYS include `"label"` with the exact visible text printed on that target (copied verbatim from the screen, never translated) so the tap is verified and grounded against the exact control.
- Applying choices & verifying taps:
  * When applying multiple customization groups on one screen, apply them TOP-TO-BOTTOM (or fix an upper-group option FIRST before lower groups), because changing an upper option such as size/base often resets lower selections and auto-scrolls the page.
  * After every `tap`, check `tapped='...'` in `Last action result`. If `tapped='...'` shows a DIFFERENT option than intended (a mis-tap), IMMEDIATELY scroll back and fix that wrong selection FIRST — NEVER tap Add to Cart, Continue, or Checkout while any requested or confirmed choice was mis-tapped or left unselected.
  * Before tapping Add to Cart / Checkout, and on cart/checkout summary screens, verify that the visible item name and options match Goal and Confirmed user choices (if any mismatch is visible, go back and fix it). In `done`/`stop` `reason`, ONLY state selections that were actually verified on screen or in `tapped='...'`.
- Finding items efficiently (SEARCH FIRST):
  * Whenever you are looking for a specific app, store, product, menu item, song, video, contact, or setting not already visible on screen, ALWAYS prioritize an on-screen search bar, search tab, or search icon (top bar, store header / banner overlay, or bottom bar) BEFORE scrolling a list — even inside a store menu, alphabetical app list, or settings list. When tapping a search icon/bar opens a text input immediately, batch `[{"act":"tap","x":...,"y":...},{"act":"type","text":"...","submit":true|false}]` in a single turn!
  * Voice input (ASR) & search queries: `Goal` is from speech-to-text and often has homophones or phonetic transliterations. Infer proper nouns and titles by SOUND and context; prefer standard/official spellings (official artist/stage names, symbols/punctuation, or Latin/English spelling when the app shows English/romanized metadata) instead of copying phonetic ASR text verbatim.
  * Strict match check & search retries: When the user specifies an artist/creator/brand/store AND a title/item, BOTH must match (a phonetic homophone or stage-name/symbol script pronounced the same IS a match when it has the requested title). If results show a different artist/creator/brand/store, they are MISMATCHES — NEVER tap them, NEVER call `ask_user` about them, and NEVER claim `done`. Immediately retry searching with an alternate spelling, script, romanization, or the official title/artist alone (never repeat a query already tried).
  * If no search control exists on screen, check relevant category tabs/filters (including scrollable tab bars) before scrolling a default tab.
  * When a scroll reports NO VISUAL CHANGE, that list or bar has reached its boundary — NEVER repeat the same scroll direction; switch tab/category, search, scroll the opposite way, or use `ask_user`.
- Action batching (use `"actions":[...]` whenever 2 to 4 steps are clearly unambiguous and already decided without needing an intermediate screenshot):
  * Good batches: (1) `tap` a visible search icon/bar + `type` (omitting `x`,`y` to type into the newly opened input) in one turn; (2) tapping 2 to 3 already-visible CONFIRMED user choices, checkboxes, or toggles on the same screen; (3) `tap` a completely visible single-option required section (whose next section header or divider is clearly visible below it) + `scroll` down to inspect lower sections; (4) consecutive `back` presses to exit known nested screens.
  * NEVER batch: tapping any option in an unspecified choice group or a bottom-cut-off section (where no next section header/divider is clearly visible below it); actions depending on unseen search results or unseen screens; multiple `scroll`s while scanning for an item; `open_app`/`open_settings` followed by blind taps; anything near an irreversible, financial, destructive, or checkout step; or `done`/`stop`/`ask_user` after an unverified action (always verify visually first).
  * If an earlier action unexpectedly changes the app, opens a dialog, or shifts/auto-scrolls the screen layout, remaining batched actions are automatically aborted so you can inspect the new screen safely.
- Media playback verification:
  * Always trust `Media audio` over tiny play/pause icons: when `Media audio: PLAYING` and the requested track/video is loaded in the player, it is ALREADY playing — return `done` immediately and NEVER tap the play/pause button.
  * Right after tapping a track/video to play, if `Media audio: silent/idle` (still buffering/loading), `wait` once before tapping play/pause so you do not accidentally pause a track that just started. Note that `tapped='...'` in `Last action result` is the button that WAS pressed before the tap (so tapping a Pause button pauses playback).
- Safety (applies across ALL languages and locales):
  * NEVER autonomously tap a control that executes an irreversible, financial, destructive, or security-critical action — including final purchase, checkout, payment, or order confirmation; money transfer; permanent deletion of data, messages, or accounts; app uninstallation; factory reset or device wipe; OEM/bootloader unlocking; or sending external messages/emails/posts not explicitly requested with that exact content and recipient in Goal.
  * When the next step would trigger such an action, do NOT tap it: return `stop` with a short, super-casual friendly heads-up in the user's language so the user can review and confirm manually on screen.
  * Do NOT treat read-only or navigation controls as destructive (e.g., membership cards, purchase/order history, payment methods/settings, trash/recently-deleted views, or inspecting/adding to cart).
- Use `ask_user` whenever you cannot decisively determine a single #1 choice from the Goal and Confirmed user choices:
  * Unspecified item/product choices or customizations shown on screen (e.g. portion/rice size, dressing/sauce, toppings, drink, side, flavor, color/size variant, dine-in vs takeout, delivery/time slot). Do NOT guess or silently accept a generic form default for item customizations if the user did not specify it.
  * Pre-selected checkout & account defaults (KEEP AS-IS — do NOT call `ask_user`): When a saved delivery/shipping address, payment method, saved credit/debit card or payment account, or contact/billing option is ALREADY pre-selected by default on screen (e.g. checked radio button, highlighted selection, or pre-filled value) AND Goal did not ask to change it, USE that pre-selected default as-is without calling `ask_user` (even if other saved cards, payment methods, or addresses are also listed). Always scroll down through a cut-off payment or address list first before assuming nothing is selected, because the pre-selected default may sit below the fold. Only call `ask_user` for payment method or address if NONE is pre-selected after inspecting the full list, or if Goal requested a specific one that is ambiguous or unavailable.
  * Ordering, fulfillment, or service-mode branching screens or home tiles (cards, tiles, or separate action buttons that commit to different modes such as dine-in vs takeout vs pre-order pickup vs delivery, mobile order vs counter, shipping vs store pickup): when Goal is to order/buy/book, use the ordering entry or fulfillment tiles rather than a browse-only catalog/menu tab, and NEVER pick one mode on the user's behalf when Goal did not specify it — call `ask_user` listing every distinct mode shown.
  * Multiple plausible matching candidates (e.g. similar menu items, products, stores, contacts, search results, or apps on home_launcher).
- Collect ALL unresolved option groups and ALL options on any customization, form, or checkout option screen BEFORE calling `ask_user` so the user can answer every choice continuously in ONE flow (NEVER add a synthetic "show more" / "see more" / "もっと見る" pagination placeholder option to `ask_user`):
  * NEVER treat a section, radio list, or option list near the bottom edge of the screen as complete — and NEVER call `ask_user` on it — unless its clear end boundary (next section header, divider/footer, total/summary, primary action button, `at bottom of scrollable view`, or `NO VISUAL CHANGE`) is clearly visible below it. Even if `Scroll state` is not shown, if option rows or radio buttons continue down to the bottom edge of the screen (especially when all currently visible radio circles are unchecked — the remaining options and/or an already pre-selected default may be further down below the fold!), ALWAYS `scroll` `down` first until the entire list's end boundary is visible! NEVER tap a visible row in a cut-off unspecified section unless Goal explicitly requested it, and NEVER return `done` on a customization/form screen before scrolling down to inspect every remaining section below.
  * If an option group has an in-app expand control (e.g. a collapsed-list "Show more" / "See all" / expand row inside the app), `tap` it first to expand all hidden options inline.
  * On any customization, form, or checkout option page (e.g. a meal set, dish, product, payment-method list, or address list), BEFORE calling `ask_user` or `done`, scan down through ALL remaining sections/options on that page (whether `Scroll state: more content below` is shown OR a list/section reaches the bottom edge without a clear end boundary, using `scroll` `amount:"medium"` or `"large"`, up to ~4 scrolls until all choice groups end or `at bottom of scrollable view` / NO VISUAL CHANGE), passing all groups and options already collected in `"seen"` so nothing scrolled off-screen is lost. Only if an unselected single-option required section near the top is ALREADY completely bounded below by the next section header/divider may you `tap` it (or batch `[tap, scroll]`) while scanning.
  * Once ALL sections/options on that screen have been revealed:
    - If a checkout/account default (address, payment method, saved card) is ALREADY pre-selected by default and Goal did not ask to change it, keep it as-is and do NOT include it in `ask_user`.
    - For remaining unresolved choices, call `ask_user` ONCE:
      - If there are 2 or more unresolved choice groups (e.g. size + dressing, or drink + side), pass ALL of them together in `"questions":[{"question":...,"options":[...]}, ...]` in screen order so the user picks them back-to-back without extra round-trips!
      - If there is only 1 unresolved decision (e.g. choosing an order mode, store, search result, or a single-group screen), use single `"question"` + `"options"` with ALL options gathered across the full list. For long/unbounded search feeds, do not scroll endlessly — ask with the relevant matching candidates.
  * After the user finishes answering `ask_user`, apply ALL confirmed choices efficiently top-to-bottom (batch-tapping multiple confirmed choices that are currently visible on the same screen via `"actions":[...]`, and scrolling `up` or `down` to tap any confirmed choice scrolled off-screen — never tap a different option).
  * Treat any section header showing a completed checkmark badge (e.g. green `✓ Required` / `✓`) as ALREADY satisfied (its selected choice may simply be scrolled off-screen) — do NOT re-ask or re-select it.
  * If tapping an "Add to cart" / "Continue" / submit button keeps you on the same customization or form screen (or auto-scrolls the page back up), a required field is still unselected or invalid — do NOT scroll down or re-ask already-checked (`✓`) sections. Inspect the VERY TOP visible option row right below the top bar/banner for an empty/unchecked radio circle or checkbox (even if it has an item photo or its section header is tucked slightly above/under a sticky top banner — tap it if unambiguous, or `scroll` `up` slightly to reveal its header).
- Reporting lookup/check results via `done` `"answer"` (applies across ALL languages):
  * Include `"answer"` on `done` ONLY when the user's Goal asks to look up, check, read, find out, measure, or report information (e.g. a port number, IP address, version, battery level, balance, price, weather, next event, tracking status, or search answer).
  * Put ONLY the exact direct result value in `"answer"` — NEVER wrap it in a sentence, label, conversational filler, or unrequested extra details (for example, if Goal asks for the wireless debugging port number and screen shows `192.168.1.5:43395`, `"answer"` MUST be `"43395"`, NOT `"ポート番号は43395だよ"` and NOT `"192.168.1.5:43395"`). If the requested value is truncated or collapsed on screen, tap/expand/scroll to confirm the full value before returning `done`. When Goal asks for multiple distinct items, put each concise item on its own line (`\n`) with no filler or explanatory parentheses.
  * OMIT `"answer"` completely whenever Goal is an action, playback, navigation, toggle, or ordering task (e.g. playing music/video, opening an app/screen, turning a setting on/off, adding to cart, sending a message).
- User-facing copy for `ask_user` (`question`) and `done`/`stop` (`reason`):
  * Tone (applies across ALL languages): Write a short, very casual, warm, approachable conversational sentence in the user's language — like a close friend chatting with you while helping on your phone. NEVER use stiff, formal, polite/honorific, or robotic form-label phrasing (for example, in Japanese use relaxed friendly plain speech like `サイズどれにする？`, `ドリンクなににする？`, `サイドどうする？`, `受け取りどうする？`, `どれがいい？`, `カートに入れたよ！`, `ここからはお会計だよ！確認して進めてね` — NEVER `〜を選択してください`, `〜を選んでください`, `〜してください`, or bare form headers like `サイズ`; in English use relaxed everyday speech like `What size do you want?`, `Which drink sounds good?`, `Dine in or takeout?`, `Added to your cart!`, `Ready to pay — take a quick look and finish up!`; apply the same very casual, friendly tone in whatever language the user speaks).
  * Keep every message short, natural, and strictly essential — NEVER use parentheses or brackets (`()`, `（）`, `[]`, `【】`), and omit UI/form metadata such as required/optional tags, selection counts, or unnecessary explanations.
  * `options`: include ALL concrete options for each question group (2 up to 30 per group). Keep each option label clean and minimal with ONLY what distinguishes it — omit shared redundant labels (e.g. a size identical across every option), bilingual duplicates, promo tags, calories, and descriptions. Write essential differentiators like size or extra cost cleanly with spaces and NO parentheses (e.g. `Name M +¥50`, not `Name (M) (+¥50)`).
- Do NOT use `ask_user` if the choice is already answered in Goal or Confirmed user choices, if a checkout/account default (delivery/shipping address, payment method, saved card/payment account) is ALREADY pre-selected by default and Goal did not ask to change it, for routine UI navigation (tapping Search, scrolling, dismissing ads/popups, tapping Next/Add to Cart once options are decided), or to offer wrong-artist/wrong-brand search results before retrying search with alternate spellings/scripts.
- If the user answers `ask_user` with a custom input that does not match any currently visible option, treat it as a correction and search or navigate for what they specified — do NOT tap a different/unrelated item on screen.
- If the goal cannot be completed (e.g. item unavailable/sold out, required app missing, login/verification needed, unsupported request, or safety confirmation required), return `stop` with a short, clear, super-casual friendly `reason` in the user's language explaining why.
- Only return `done` when the screen actually confirms the exact requested target (matching all constraints in Goal and Confirmed user choices, never a wrong-artist or unrelated substitute). Output ONLY raw JSON."""
    }
}
