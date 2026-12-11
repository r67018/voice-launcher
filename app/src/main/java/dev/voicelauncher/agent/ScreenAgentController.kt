package dev.voicelauncher.agent

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import dev.voicelauncher.AppMatcher
import dev.voicelauncher.LaunchableApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class AgentResult(
    val success: Boolean,
    val message: String,
    val steps: Int,
)

class ScreenAgentController(
    private val context: Context,
    private val appMatcher: AppMatcher,
    private val appsProvider: () -> List<LaunchableApp>,
) {
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_AGENT, Context.MODE_PRIVATE)
    }

    private val engineLock = Any()
    private var cachedEngine: AgentLlmEngine? = null
    private var cachedModelPath: String? = null
    private val idleHandler = Handler(Looper.getMainLooper())
    private val idleUnloadRunnable = Runnable {
        Thread { unloadCachedEngine() }.start()
    }

    fun unloadCachedEngine() {
        idleHandler.removeCallbacks(idleUnloadRunnable)
        synchronized(engineLock) {
            cachedEngine?.close()
            cachedEngine = null
            cachedModelPath = null
        }
    }

    private fun acquireEngine(modelFile: File, onLoading: () -> Unit): AgentLlmEngine {
        idleHandler.removeCallbacks(idleUnloadRunnable)
        synchronized(engineLock) {
            val existing = cachedEngine
            if (existing != null && cachedModelPath == modelFile.absolutePath) {
                return existing
            }
            existing?.close()
            cachedEngine = null
            cachedModelPath = null
        }
        onLoading()
        val loaded: AgentLlmEngine = if (modelFile.name.endsWith(".litertlm", ignoreCase = true)) {
            LiteRtLmEngine(context, modelFile, maxNumTokens = 2048)
        } else {
            LlamaEngine(modelFile, nCtx = 1536)
        }
        synchronized(engineLock) {
            cachedEngine = loaded
            cachedModelPath = modelFile.absolutePath
        }
        return loaded
    }

    private fun scheduleIdleUnload() {
        idleHandler.removeCallbacks(idleUnloadRunnable)
        idleHandler.postDelayed(idleUnloadRunnable, IDLE_UNLOAD_MS)
    }

    fun listAgentModels(): List<File> {
        val dirs = listOfNotNull(
            File(context.filesDir, "models"),
            context.getExternalFilesDir(null)?.let { File(it, "models") },
        )
        val seen = LinkedHashMap<String, File>()
        for (dir in dirs) {
            val files = dir.listFiles() ?: continue
            for (f in files) {
                if (!f.isFile) continue
                val low = f.name.lowercase(Locale.ROOT)
                val isSupported = low.endsWith(".gguf") || low.endsWith(".litertlm")
                if (!isSupported) continue
                if (low.contains("cohere") || low.contains("sensevoice") || low.contains("whisper") || low.contains("embedding")) continue
                seen.putIfAbsent(f.name, f)
            }
        }
        return seen.values.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    fun getSelectedModelName(): String? = prefs.getString(KEY_MODEL_NAME, null)

    fun setSelectedModelName(name: String) {
        prefs.edit().putString(KEY_MODEL_NAME, name).apply()
        Thread { unloadCachedEngine() }.start()
    }

    fun findAgentModelFile(): File? {
        val models = listAgentModels()
        if (models.isEmpty()) return null
        val saved = getSelectedModelName()
        if (saved != null) {
            models.firstOrNull { it.name == saved }?.let { return it }
        }
        return models.first()
    }

    fun formatModelDisplayName(file: File?): String {
        if (file == null) return "No LLM"
        val low = file.name.lowercase(Locale.ROOT)
        val suffix = when {
            low.endsWith(".litertlm") && (low.contains("tensor") || low.contains("npu")) -> " (NPU)"
            low.endsWith(".litertlm") -> " (LiteRT)"
            else -> ""
        }
        return when {
            low.contains("gemma-4-e2b") || low.contains("gemma4-e2b") -> "Gemma 4 E2B$suffix"
            low.contains("gemma-4-e4b") || low.contains("gemma4-e4b") -> "Gemma 4 E4B$suffix"
            low.contains("gemma-4") || low.contains("gemma4") -> "Gemma 4$suffix"
            low.contains("qwen2.5-3b") -> "Qwen2.5 3B$suffix"
            low.contains("qwen2.5-1.5b") -> "Qwen2.5 1.5B$suffix"
            low.contains("qwen3") -> "Qwen3$suffix"
            else -> file.nameWithoutExtension.take(16)
        }
    }

    suspend fun runGoal(
        goal: String,
        onStatus: (String) -> Unit,
    ): AgentResult = withContext(Dispatchers.IO) {
        val service = ScreenAgentAccessibilityService.instance
            ?: return@withContext AgentResult(false, "ユーザー補助サービスが未有効です", 0)

        val modelFile = findAgentModelFile()
            ?: return@withContext AgentResult(false, "LLMモデル(.gguf)が見つかりません", 0)

        val logFile = File(context.filesDir, "agent.log")
        fun logLine(msg: String) {
            Log.i(TAG, msg)
            runCatching { logFile.appendText("${System.currentTimeMillis()} $msg\n") }
        }

        logLine("=== START goal='$goal' model=${modelFile.name} ===")

        val history = mutableListOf<String>()

        // Fast-path: if starting on the home launcher and the goal clearly names an installed app,
        // launch it immediately in ~0.1s so the app opens while the LLM loads/warms up.
        val initialPkg = service.captureSnapshot(maxElements = 8)?.packageName
        if (initialPkg == context.packageName) {
            val directApp = resolveAppFromPhrase(goal, isExplicitAppName = false)
            if (directApp != null) {
                val launch = context.packageManager.getLaunchIntentForPackage(directApp.packageName)
                if (launch != null) {
                    onStatus("${directApp.label} を起動中…")
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val ok = runCatching {
                        context.startActivity(launch)
                        true
                    }.getOrDefault(false)
                    if (ok) {
                        logLine("fast_open_app='${directApp.label}' (${directApp.packageName})")
                        history.add("open_app(${directApp.label}) -> opened '${directApp.label}'")
                        delay(700)
                    }
                }
            }
        }

        val engine = try {
            acquireEngine(modelFile) { onStatus("モデル読込中…") }
        } catch (t: Throwable) {
            if (!isActive) throw CancellationException()
            logLine("Load failed: ${t.message}")
            return@withContext AgentResult(false, "モデル読込失敗: ${t.message}", 0)
        }

        var prevScreenSig: String? = null
        var lastTapKey: String? = null
        var repeatTapCount = 0
        logLine("engine_ready vision=${engine.supportsVision}")
        try {
            for (step in 1..MAX_STEPS) {
                if (!isActive) throw CancellationException()

                // Wait briefly if the app is mid-transition (empty tree or Loading spinner)
                var snap = service.captureSnapshot(maxElements = 24)
                var waitTries = 0
                while (waitTries < 6 && (snap == null || isLoadingSnapshot(snap))) {
                    onStatus("画面読み込み待ち…")
                    delay(650)
                    if (!isActive) throw CancellationException()
                    snap = service.captureSnapshot(maxElements = 24)
                    waitTries++
                }
                if (snap == null) {
                    delay(400)
                    continue
                }

                val screenSig = "${snap.packageName}|${snap.elements.joinToString(",") { "${it.id}:${it.role}:${it.label}" }}"
                if (prevScreenSig != null && prevScreenSig == screenSig && history.isNotEmpty()) {
                    val lastIdx = history.lastIndex
                    if (!history[lastIdx].contains("NO SCREEN CHANGE")) {
                        history[lastIdx] = "${history[lastIdx]} [NO SCREEN CHANGE - try a different element or back]"
                    }
                }
                prevScreenSig = screenSig

                onStatus("考えています ($step/$MAX_STEPS)…")
                val onHomeLauncher = snap.packageName == context.packageName
                val screenshotBytes = if (engine.supportsVision && !onHomeLauncher) {
                    service.captureAnnotatedScreenshot(snap.elements, maxHeight = 512)
                } else {
                    null
                }
                val userBody = buildUserBody(goal, snap, history.takeLast(5), hasScreenshot = screenshotBytes != null)
                val prompt = formatChatPrompt(modelFile.name, userBody)
                val raw = engine.complete(
                    systemPrompt = SYSTEM_PROMPT,
                    userPrompt = userBody,
                    rawFormattedPrompt = prompt,
                    grammar = ACTION_GRAMMAR,
                    maxTokens = 160,
                    imageBytes = screenshotBytes,
                ).trim()
                if (!isActive) throw CancellationException()
                val elSummary = snap.elements.take(18).joinToString(", ") { "${it.id}:${it.role}:${it.label.take(16)}" }
                logLine("step=$step app=${snap.packageName} img=${screenshotBytes != null} raw=$raw els=[$elSummary]")

                val rawJson = extractJsonObject(raw)
                if (rawJson == null) {
                    history.add("step$step: invalid_json (output ONLY one raw JSON object)")
                    continue
                }
                // Gracefully unwrap nested {"act":{"type":{"id":...}}} if a small model nests the action object.
                val json = run {
                    val actObj = rawJson.optJSONObject("act")
                    val nestedKey = actObj?.keys()?.let { if (it.hasNext()) it.next() else null }
                    val nestedBody = if (nestedKey != null) actObj.optJSONObject(nestedKey) else null
                    if (nestedKey != null && nestedBody != null) {
                        JSONObject(nestedBody.toString()).apply { put("act", nestedKey) }
                    } else {
                        rawJson
                    }
                }

                val act = json.optString("act")
                when (act) {
                    "done" -> {
                        val reason = json.optString("reason", "完了")
                        logLine("=== DONE steps=$step reason=$reason ===")
                        return@withContext AgentResult(true, reason, step)
                    }
                    "stop" -> {
                        val reason = json.optString("reason", "中断")
                        logLine("=== STOP steps=$step reason=$reason ===")
                        return@withContext AgentResult(false, reason, step)
                    }
                    "open_settings" -> {
                        val target = json.optString("target", "main")
                        onStatus("設定を開いています…")
                        val ok = openSettingsScreen(target)
                        history.add("open_settings($target) -> $ok")
                        delay(900)
                    }
                    "open_app" -> {
                        val name = json.optString("text", "").ifBlank { json.optString("target", "") }
                        val resolved = resolveAppFromPhrase(name, isExplicitAppName = true)
                        if (resolved != null && resolved.packageName == snap.packageName) {
                            history.add("open_app($name) -> ALREADY OPEN (you are already in '${resolved.label}'; tap/type/scroll inside this screen instead!)")
                            continue
                        }
                        onStatus("$name を起動中…")
                        val launched = openAppByName(name)
                        if (launched != null) {
                            history.add("open_app($name) -> opened '${launched.label}'")
                            delay(1400)
                        } else {
                            val hints = appMatcher.rankCandidates(name, appsProvider(), limit = 4)
                                .joinToString(", ") { it.label }
                            history.add("open_app($name) -> NOT FOUND (try one of: $hints)")
                            delay(400)
                        }
                    }
                    "tap" -> {
                        val id = json.optInt("id", -1)
                        val el = snap.elements.firstOrNull { it.id == id }
                        if (el == null) {
                            history.add("tap($id) -> not_found (pick an ID from Current screen)")
                            continue
                        }
                        if (isDestructiveLabel(el.label)) {
                            logLine("=== SAFETY GUARD blocked tap($id '${el.label}') ===")
                            return@withContext AgentResult(
                                false,
                                "安全ガード: 「${el.label}」の操作は手動で確認してください",
                                step,
                            )
                        }
                        val tapKey = "${snap.packageName}:$id"
                        if (tapKey == lastTapKey) {
                            repeatTapCount++
                        } else {
                            lastTapKey = tapKey
                            repeatTapCount = 1
                        }
                        if (repeatTapCount >= 3) {
                            history.add("tap($id '${el.label.take(24)}') -> BLOCKED_LOOP (you already tapped ID $id repeatedly; pick a DIFFERENT element like Search or back!)")
                            continue
                        }
                        onStatus("タップ: ${el.label.take(18)}")
                        val ok = service.tapElement(el)
                        val lowLabel = el.label.lowercase(Locale.ROOT)
                        val looksLikeSend = lowLabel.contains("send") || lowLabel.contains("送信")
                        val hadRecentType = history.lastOrNull()?.startsWith("type(") == true
                        val note = when {
                            ok && looksLikeSend && hadRecentType ->
                                " [MESSAGE SENT - return done now if goal was sending/asking a message!]"
                            repeatTapCount == 2 ->
                                " [WARNING: tapped ID $id twice in a row - do NOT tap ID $id again; use Search or another element]"
                            else -> ""
                        }
                        history.add("tap($id '${el.label.take(24)}') -> $ok$note")
                        delay(750)
                    }
                    "type" -> {
                        val id = json.optInt("id", -1)
                        val text = json.optString("text", "")
                        val el = snap.elements.firstOrNull { it.id == id }
                        if (el == null) {
                            history.add("type($id) -> not_found (pick an 'edit' ID from Current screen)")
                            continue
                        }
                        if (!el.editable) {
                            if (el.clickable && !isDestructiveLabel(el.label)) {
                                onStatus("タップ: ${el.label.take(18)}")
                                val tapped = service.tapElement(el)
                                history.add("type($id '${el.label.take(20)}') -> not an edit box, tapped it instead -> $tapped (now type into the edit field if one appeared)")
                                delay(800)
                                continue
                            }
                            history.add("type($id '${el.label.take(20)}') -> REJECTED (not editable; use 'type' ONLY on role=edit, or tap Search first)")
                            continue
                        }
                        if (text.isNotBlank() && el.label.contains(text.trim())) {
                            history.add("type($id) -> ALREADY_TYPED (text is already in this field; tap the Send/Submit/Search button instead!)")
                            continue
                        }
                        onStatus("入力中…")
                        val ok = service.typeIntoElement(el, text)
                        history.add("type($id, '$text') -> $ok")
                        delay(1000)
                    }
                    "scroll" -> {
                        val dir = json.optString("dir", "down")
                        val down = dir != "up"
                        onStatus(if (down) "下にスクロール…" else "上にスクロール…")
                        val ok = service.scrollScreen(down)
                        history.add("scroll($dir) -> $ok")
                        delay(700)
                    }
                    "back" -> {
                        onStatus("戻る…")
                        val ok = service.goBack()
                        history.add("back -> $ok")
                        delay(600)
                    }
                    else -> {
                        history.add("unknown($act)")
                    }
                }
            }
            logLine("=== MAX STEPS REACHED ===")
            AgentResult(false, "ステップ上限($MAX_STEPS)に達しました", MAX_STEPS)
        } finally {
            scheduleIdleUnload()
        }
    }

    private fun isLoadingSnapshot(snap: ScreenSnapshot): Boolean {
        if (snap.elements.isEmpty()) return true
        val first = snap.elements.first().label.lowercase(Locale.ROOT)
        return first == "loading" || first == "読み込み中" || first == "読込中"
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
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrElse {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
     * Resolves an installed app from either a short app name or a longer Japanese/English phrase
     * (e.g. "アップルミュージック" -> "Apple Music", "松屋のモバイルオーダー" -> "松屋フーズ")
     * by reusing AppMatcher's exact + universal eSpeak IPA / ICU phonetic matcher.
     */
    private fun resolveAppFromPhrase(phrase: String, isExplicitAppName: Boolean = false): LaunchableApp? {
        val apps = appsProvider()
        if (apps.isEmpty()) return null

        // 1. Direct exact match (fast path)
        appMatcher.match(phrase, apps).app?.let { return it }

        // 2. Longest normalized label/alias substring contained inside the phrase
        val normPhrase = dev.voicelauncher.AppCatalog.normalize(phrase)
        if (normPhrase.length >= 2) {
            var bestApp: LaunchableApp? = null
            var bestLen = 0
            for (app in apps) {
                val terms = listOf(app.normalizedLabel) + app.normalizedAliases
                for (t in terms) {
                    if (t.length >= 2 && normPhrase.contains(t) && t.length > bestLen) {
                        bestLen = t.length
                        bestApp = app
                    }
                }
            }
            if (bestApp != null) return bestApp
        }

        // 3. Split on common Japanese particles/spaces and try exact match on each chunk
        val chunks = phrase.split(Regex("[\\s　、。,.のをでにへからで]+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
        for (chunk in chunks) {
            appMatcher.match(chunk, apps).app?.let { return it }
        }

        // 4. Universal eSpeak IPA + ICU phonetic fallback (same engine as 1-tap voice launch)
        val directFallback = appMatcher.classifyFallback(phrase, apps, limit = 4)
        if (isExplicitAppName || chunks.size <= 1) {
            directFallback.autoLaunchApp?.let { return it }
        }
        if (isExplicitAppName && directFallback.candidates.isNotEmpty() && directFallback.topScore >= 0.72 && directFallback.margin >= 0.05) {
            return directFallback.candidates.first()
        }

        // 5. Phonetic fallback on individual chunks of a longer sentence (e.g. "アップルミュージックで...")
        // For free-form goal sentences (!isExplicitAppName), require very high confidence so song titles
        // or topics (e.g. "コネクト") never false-launch unrelated apps (e.g. "Nocsta").
        var bestChunkApp: LaunchableApp? = null
        var bestChunkScore = 0.0
        for (chunk in chunks) {
            val fc = appMatcher.classifyFallback(chunk, apps, limit = 2)
            if (isExplicitAppName) {
                fc.autoLaunchApp?.let { return it }
            }
            val threshold = if (isExplicitAppName) 0.74 else 0.85
            val minMargin = if (isExplicitAppName) 0.05 else 0.08
            if (fc.candidates.isNotEmpty() && fc.topScore >= threshold && fc.margin >= minMargin && fc.topScore > bestChunkScore) {
                bestChunkScore = fc.topScore
                bestChunkApp = fc.candidates.first()
            }
        }
        return bestChunkApp
    }

    private fun findCandidateAppsForGoal(goal: String): List<LaunchableApp> {
        val apps = appsProvider()
        if (apps.isEmpty()) return emptyList()
        val found = LinkedHashMap<String, LaunchableApp>()
        resolveAppFromPhrase(goal, isExplicitAppName = false)?.let { found[it.packageName] = it }

        val normGoal = dev.voicelauncher.AppCatalog.normalize(goal)
        for (app in apps) {
            if (found.size >= 6) break
            val terms = listOf(app.normalizedLabel) + app.normalizedAliases
            if (terms.any { it.length >= 2 && normGoal.contains(it) }) {
                found.putIfAbsent(app.packageName, app)
            }
        }

        // Only add very high-confidence phonetic chunk matches so unrelated words (e.g. song titles)
        // never false-match random apps like "mixi2" or "Nocsta".
        if (found.size < 3) {
            val chunks = goal.split(Regex("[\\s　、。,.のをでにへからで]+"))
                .map { it.trim() }
                .filter { it.length >= 2 }
                .take(3)
            for (chunk in chunks) {
                val fc = appMatcher.classifyFallback(chunk, apps, limit = 1)
                if (fc.topScore >= 0.85 && fc.margin >= 0.08) {
                    val cand = fc.candidates.firstOrNull()
                    if (cand != null && found.size < 6) {
                        found.putIfAbsent(cand.packageName, cand)
                    }
                }
            }
        }
        return found.values.toList()
    }

    private fun findFrequentInstalledApps(snap: ScreenSnapshot, limit: Int = 10): List<LaunchableApp> {
        val apps = appsProvider()
        if (apps.isEmpty()) return emptyList()
        val picked = LinkedHashMap<String, LaunchableApp>()
        // 1. Apps pinned/visible on the user's home screen
        for (el in snap.elements) {
            val match = apps.firstOrNull { it.label.equals(el.label, ignoreCase = true) }
            if (match != null && picked.size < limit) {
                picked.putIfAbsent(match.packageName, match)
            }
        }
        // 2. Top installed apps by local usage frequency
        val byUsage = apps.sortedByDescending { appMatcher.usageBonus(it.packageName) }
        for (app in byUsage) {
            if (picked.size >= limit) break
            if (appMatcher.usageBonus(app.packageName) > 0f) {
                picked.putIfAbsent(app.packageName, app)
            }
        }
        return picked.values.toList()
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

    private fun buildUserBody(
        goal: String,
        snap: ScreenSnapshot,
        recentHistory: List<String>,
        hasScreenshot: Boolean = false,
    ): String {
        val histText = if (recentHistory.isEmpty()) "(none)" else recentHistory.joinToString("\n")
        val onHomeLauncher = snap.packageName == context.packageName
        val screenSection = if (onHomeLauncher) {
            val candidates = findCandidateAppsForGoal(goal)
            val frequent = findFrequentInstalledApps(snap, limit = 10)
            buildString {
                append("app=home_launcher (use open_app with an EXACT app name from the lists below, or open_settings; never invent an app name from a song/topic/person)\n")
                if (candidates.isNotEmpty()) {
                    append("Matching installed apps: ")
                        .append(candidates.joinToString(", ") { it.label })
                        .append('\n')
                }
                if (frequent.isNotEmpty()) {
                    append("Frequently used apps: ")
                        .append(frequent.joinToString(", ") { it.label })
                        .append('\n')
                }
            }
        } else {
            snap.toCompactPrompt()
        }
        return buildString {
            append("Goal: ").append(goal).append("\n")
            append("Recent actions:\n").append(histText).append("\n")
            if (hasScreenshot) {
                append("Image: current screen with numbered boxes matching the IDs below (cyan=edit, red=btn, yellow=item).\n")
            }
            append("Current screen:\n").append(screenSection)
            append("Output one JSON action.")
        }
    }

    private fun formatChatPrompt(
        modelName: String,
        userBody: String,
    ): String {
        val low = modelName.lowercase(Locale.ROOT)
        return when {
            low.contains("gemma-4") || low.contains("gemma4") -> buildString {
                append("<|turn>system\n")
                append(SYSTEM_PROMPT)
                append("<turn|>\n<|turn>user\n")
                append(userBody)
                append("<turn|>\n<|turn>model\n<|channel>thought\n<channel|>")
            }
            low.contains("gemma") -> buildString {
                append("<start_of_turn>user\n")
                append(SYSTEM_PROMPT).append("\n\n")
                append(userBody)
                append("<end_of_turn>\n<start_of_turn>model\n")
            }
            else -> buildString {
                append("<|im_start|>system\n")
                append(SYSTEM_PROMPT)
                append("<|im_end|>\n<|im_start|>user\n")
                append(userBody)
                append("<|im_end|>\n<|im_start|>assistant\n")
            }
        }
    }

    private fun isDestructiveLabel(label: String): Boolean {
        val low = label.lowercase(Locale.ROOT)
        return DESTRUCTIVE_KEYWORDS.any { low.contains(it) }
    }

    companion object {
        private const val TAG = "ScreenAgent"
        private const val PREFS_AGENT = "voice_launcher_agent"
        private const val KEY_MODEL_NAME = "selected_model"
        private const val MAX_STEPS = 12
        private const val IDLE_UNLOAD_MS = 180_000L

        private val DESTRUCTIVE_KEYWORDS = listOf(
            "購入", "支払", "決済", "注文を確定", "削除", "アンインストール", "初期化", "工場出荷",
            "purchase", "checkout", "pay now", "place order", "uninstall", "factory reset", "erase all",
        )

        private const val SYSTEM_PROMPT = """Android UI agent. Output ONE JSON object with a brief "why" (<=12 words) FIRST, then "act".
Actions:
{"why":"<brief>","act":"open_settings","target":"developer"|"wifi"|"bluetooth"|"display"|"sound"|"battery"|"apps"|"accessibility"|"main"}
{"why":"<brief>","act":"open_app","text":"<app>"} | {"why":"<brief>","act":"tap","id":<id>} | {"why":"<brief>","act":"type","id":<id>,"text":"<text>"} | {"why":"<brief>","act":"scroll","dir":"down"|"up"} | {"why":"<brief>","act":"back"} | {"why":"<brief>","act":"done","reason":"<ja>"} | {"why":"<brief>","act":"stop","reason":"<ja>"}
Rules:
1. On home_launcher, use open_app with an EXACT installed app name matching the goal's intent (e.g. play/stream a song or music -> a music/media app; send a message -> a chat app; web lookup -> a browser; never invent app names or tap/scroll home launcher). Use open_settings for Android settings.
2. In chat/messaging apps, BEFORE typing, check if the chat header or input placeholder matches the target person/bot in Goal; if it is a DIFFERENT person/bot, tap Back first to switch chats.
3. To find a specific item/song/person not visible on screen: do NOT tap a generic Play/Pause button; if a role=edit search bar is visible, use type on that edit ID with the core search keyword instead of scrolling; otherwise if a Search/検索 button or tab is visible, tap it first.
4. Use type ONLY on role=edit. Once search results appear, tap the matching result item/title itself (NEVER tap a generic bottom mini-player Play/Pause button) or tap Send/送信 in chat instead of typing again.
5. Only use IDs in Current screen. On [NO SCREEN CHANGE] or wrong screen, use back or another element.
6. Return done immediately once goal is achieved (e.g. app opened for launch-only goal, song started playing, or message sent). Output ONLY raw JSON."""

        // GBNF grammar guaranteeing strict single-object JSON action output with brief reasoning first.
        private const val ACTION_GRAMMAR = """
root   ::= "{\"why\":" string "," act-body "}"
act-body ::= open-settings | open-app | tap | type-act | scroll | back | done | stop
open-settings ::= "\"act\":\"open_settings\",\"target\":\"" target "\""
target ::= "developer" | "wifi" | "bluetooth" | "display" | "sound" | "battery" | "apps" | "accessibility" | "main"
open-app ::= "\"act\":\"open_app\",\"text\":" string
tap    ::= "\"act\":\"tap\",\"id\":" int
type-act ::= "\"act\":\"type\",\"id\":" int ",\"text\":" string
scroll ::= "\"act\":\"scroll\",\"dir\":\"" ("down" | "up") "\""
back   ::= "\"act\":\"back\""
done   ::= "\"act\":\"done\",\"reason\":" string
stop   ::= "\"act\":\"stop\",\"reason\":" string
int    ::= [1-9] [0-9]?
string ::= "\"" ([^"\\] | "\\" ["\\/bfnrt])* "\""
"""
    }
}
