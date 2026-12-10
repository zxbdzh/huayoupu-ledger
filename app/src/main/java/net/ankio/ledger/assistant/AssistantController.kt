package net.ankio.ledger.assistant

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.ledger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 助手在本机的唯一运行入口：全应用同时最多一轮，
 * 负责授权检查、历史裁剪、卡片收集与轮次落盘。
 */
class AssistantController(private val app: LedgerApp) {
    val settings by lazy { AssistantSettings(app) }
    val sessions by lazy { AssistantSessionStore(app) }
    internal val memory by lazy { AssistantMemory(app) }
    private val query by lazy { AssistantQueryService(app.store, monthlyLimit = { app.monthlyBudget.cents() }) }
    // 测试可替换为假传输。
    @Volatile var transport: AssistantTransport = HttpAssistantTransport()

    /** 待确认商户只放在内存，切换会话、继续提问或停用偏好即失效。 */
    private data class HabitOffer(val sessionId: String, val turn: Int, val merchant: String)
    private var displayedSession: String? = null
    private var habitOffer: HabitOffer? = null
    private var habitRequest = 0L
    private var estimateOffer: Pair<String, Int>? = null

    @Synchronized fun showSession(id: String) {
        if (displayedSession != id) {
            clearHabitOffer()
            estimateOffer = null
        }
        displayedSession = id
    }

    @Synchronized fun sessionForPage(id: String): JSONObject? {
        val session = sessions.load(id) ?: return null
        val turns = session.optJSONArray("turns") ?: return session
        val offer = habitOffer?.takeIf { it.sessionId == id && it.turn == turns.length() - 1 } ?: return session
        turns.optJSONObject(offer.turn)?.takeIf { it.optString("state") == "completed" }?.put("choice",
            JSONObject().put("field", "habit").put("merchant", offer.merchant).put("candidates", JSONArray(HABIT_CHOICES)),
        )
        return session
    }

    @Synchronized fun saveMemory(active: Boolean, name: String, style: String): Boolean {
        val saved = memory.save(active, name, style)
        if (saved && !active) clearHabitOffer()
        return saved
    }

    private fun clearHabitOffer() {
        habitRequest++
        habitOffer = null
    }

    @Volatile private var job: Job? = null
    @Volatile var runningSession: String? = null
        private set

    val isRunning: Boolean get() = job?.isActive == true

    @Synchronized fun cancel() {
        clearHabitOffer()
        job?.cancel()
        job = null
        runningSession = null
        app.changed()
    }

    /** 启动一轮；返回错误文案表示未能开始。[selection] 用于澄清后继续原查询。 */
    @Synchronized fun ask(sessionId: String, question: String, selection: JSONObject? = null): String? {
        val text = question.trim()
        if (text.isEmpty()) return "请输入问题"
        if (text.length > MAX_QUESTION) return "问题过长"
        if (isRunning) return "正在查询，请稍候"
        val session = sessions.load(sessionId) ?: return "会话不存在"
        val profile = memory.profile()
        clearHabitOffer()
        val request = habitRequest
        if (REMEMBERED_MERCHANTS.matches(text.trimEnd('？', '?', '。'))) {
            val answer = when {
                !profile.active -> "本机偏好已停用，可以在助手设置中重新启用。"
                profile.merchants.isEmpty() -> "还没有记住的商户。"
                else -> "已记住的商户：" + profile.merchants.sorted().joinToString("、")
            }
            return finishLocalTurn(sessionId, text, answer)
        }
        val shared = app.visionSettings
        // 校验和发送使用同一份目的地快照，设置页并发变更时不会把旧授权用于新地址。
        val (config, service, apiKey) = synchronized(shared) {
            Triple(settings.config(), shared.config(), shared.apiKey())
        }
        if (!settings.allows(config, service.baseUrl, apiKey)) return "请先在设置中开启账本助手并同意发送对话与统计汇总"
        if (apiKey == null) return "API Key 无法读取，请重新填写"
        // 自由输入的同意也只绑定最后一轮提议；换话题、拒绝或另起会话后不再沿用。
        val currentSelection = selection ?: replySelection(session, text)
        estimateOffer = null
        val queryQuestion = if (selection == null &&
            (currentSelection?.has("comparison") == true || currentSelection?.has("estimate") == true)) {
            lastTurn(session)?.let(::clarificationQuestion).orEmpty()
        } else text
        val index = sessions.startTurn(sessionId, text)
        if (index < 0) return "会话不存在"

        // 追问继承：取最近一轮已完成查询的条件，条件只在本地使用。
        val previous = lastCarry(session)
        val (historySummary, history) = history(session)
        val collected = JSONArray()
        val trace = JSONArray()
        // 本轮用于作答的查询条件独立于展示，未选卡也能继续追问。
        var carry: JSONObject? = null
        var choice: JSONObject? = null
        var merchantGroups = emptyList<String>()
        var merchantDetail: JSONObject? = null
        runningSession = sessionId
        job = app.scope.launch {
            val runningJob = coroutineContext[Job]
            // 增量正文按 120ms 节流写回合，页面 300ms 轮询即可看到逐段生成。
            var lastStreamAt = 0L
            val result = try {
                AssistantRuntime(query, transport, categories()).run(
                    baseUrl = service.baseUrl,
                    apiKey = apiKey,
                    model = config.model,
                    question = queryQuestion,
                    history = history,
                    historySummary = historySummary,
                    previous = previous,
                    selection = currentSelection,
                    answerStyle = { memory.profile().let { if (it.active) it.style else "" } },
                    onMerchantGroups = { groups, detail -> merchantGroups = groups; merchantDetail = detail },
                    onTrace = { source -> for (i in 0 until source.length()) trace.put(source.getJSONObject(i)) },
                    onDelta = { text ->
                        val now = System.currentTimeMillis()
                        if (now - lastStreamAt >= 120) {
                            lastStreamAt = now
                            sessions.streamTurn(sessionId, index, text)
                        }
                    },
                    onCard = { collected.put(it) },
                    onCarry = { latest -> carry = latest },
                    onChoice = { latest ->
                        // 连续澄清时，已经点选的账户或商户不能被下一张澄清卡丢掉。
                        if (latest.optString("field") != "advice") {
                            currentSelection?.optJSONObject("filters")?.let { latest.put("confirmedFilters", it) }
                        }
                        choice = latest
                    },
                )
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                // 总预算超时也走失败态，否则轮次会一直停在运行中。
                AssistantResult(status = "failed", error = "模型服务响应超时，请重试", detail = "Timeout")
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                // 服务异常可能回显请求，不记录异常正文或堆栈。
                android.util.Log.w("Assistant", "查询失败: ${error.javaClass.simpleName}")
                AssistantResult(status = "failed", error = failureText(error), detail = diagnostic(error))
            }
            // 只从用户本轮看到的商户排行提议，确认前不把候选写进会话或偏好存储。
            val proposedMerchant = if (result.status == "ok" && choice == null && profile.active &&
                profile.merchants.size < AssistantMemory.MAX_MERCHANTS && merchantGroups.isNotEmpty()) {
                val candidates = merchantGroups.filter { it.length <= 100 && it !in profile.merchants }
                runCatching { merchantDetail?.let { query.frequentMerchant(candidates, it) } }.getOrNull()
            } else null
            val state = when {
                result.status == "failed" -> "failed"
                else -> "completed"
            }
            synchronized(this@AssistantController) {
                // 取消后可能已经启动新一轮，旧任务不能覆盖历史或清除新任务状态。
                if (job !== runningJob || runningJob?.isCancelled == true) return@launch
                sessions.finishTurn(sessionId, index, JSONObject()
                    .put("question", text)
                    // 用户的补充短句照常展示，后续澄清仍使用最初的查询问句。
                    .apply { if (queryQuestion != text) put("queryQuestion", queryQuestion) }
                    .put("state", state)
                    .put("status", result.status)
                    .put("cards", collected)
                    .put("tools", trace)
                    .put("carry", carry ?: JSONObject.NULL)
                    .put("choice", choice ?: JSONObject.NULL)
                    .put("explanation", result.explanation)
                    .put("error", result.error)
                    .put("errorDetail", result.detail)
                    .put("createdAt", System.currentTimeMillis()))
                if (choice?.optString("field") == "estimate" && displayedSession == sessionId) estimateOffer = sessionId to index
                if (request == habitRequest && proposedMerchant != null && displayedSession == sessionId && memory.profile().active) {
                    habitOffer = HabitOffer(sessionId, index, proposedMerchant)
                }
                runningSession = null
                job = null
            }
            app.changed()
            // 历史超预算时在后台压成要点，失败不影响已经给出的回答。
            maybeCompact(sessionId)
        }
        app.changed()
        return null
    }

    fun reportRecords(detail: JSONObject, category: String?, beforeAt: Long, beforeId: Long): JSONObject =
        query.reportRecords(detail, category, beforeAt, beforeId)

    /** 用户在澄清卡上点了候选：用原问句加选定条件重跑一轮。 */
    @Synchronized fun choose(sessionId: String, field: String, value: String, turnIndex: Int = -1): String? {
        val session = sessions.load(sessionId) ?: return "会话不存在"
        val latestIndex = (session.optJSONArray("turns")?.length() ?: 0) - 1
        // 授权按钮必须指向它展示时的轮次；旧页面晚到的点击不能接受另一条新提议。
        if (turnIndex != latestIndex && (turnIndex >= 0 || field in setOf("advice", "comparison", "habit", "estimate"))) return "这个选择已失效，请重新提问"
        if (field == "estimate" && (displayedSession != sessionId || isRunning || estimateOffer != (sessionId to turnIndex) ||
                turnIndex != latestIndex ||
                lastTurn(session)?.optString("status") != "needs_clarification" ||
                lastTurn(session)?.optJSONObject("choice")?.optString("field") != "estimate")) {
            return "这个选择已失效，请重新提问"
        }
        val last = lastTurn(session) ?: return "没有可澄清的问题"
        if (field == "habit") {
            val offer = habitOffer
            if (isRunning || offer?.sessionId != sessionId || offer.turn != turnIndex ||
                last.optString("state") != "completed" || value !in HABIT_CHOICES) return "这个选择已失效，请重新提问"
            val accept = value == HABIT_CHOICES.first()
            if (accept && !memory.remember(offer.merchant)) return "偏好保存失败，请检查本机偏好设置"
            clearHabitOffer()
            val answer = if (accept) "已记住这个商户，可在助手设置中管理。" else "好的，这次不会记住。"
            return finishLocalTurn(sessionId, value, answer)
        }
        val choice = last.optJSONObject("choice") ?: return "这个选择已失效，请重新提问"
        val candidates = choice.optJSONArray("candidates") ?: return "没有可选条件"
        if (last.optString("state") != "completed" || choice.optString("field") != field ||
            (0 until candidates.length()).none { candidates.optString(it) == value }) return "这个选择已失效，请重新提问"
        val selected = choiceSelection(choice, value) ?: return "不支持的澄清字段"
        val question = if (field == "advice") value else clarificationQuestion(last)
        return ask(sessionId, question, selected)
    }

    private fun finishLocalTurn(sessionId: String, question: String, answer: String): String? {
        val index = sessions.startTurn(sessionId, question)
        if (index < 0) return "会话不存在"
        sessions.finishTurn(sessionId, index, JSONObject().put("question", question)
            .put("state", "completed").put("status", "ok").put("explanation", answer)
            .put("createdAt", System.currentTimeMillis()))
        app.changed()
        return null
    }

    private fun clarificationQuestion(turn: JSONObject): String =
        turn.optString("queryQuestion").ifBlank { turn.optString("question") }

    private fun lastTurn(session: JSONObject): JSONObject? = session.optJSONArray("turns")?.let {
        it.optJSONObject(it.length() - 1)
    }

    private fun choiceSelection(choice: JSONObject, value: String): JSONObject? = when (val field = choice.optString("field")) {
        "merchant", "account" -> JSONObject().apply {
            val confirmed = choice.optJSONObject("confirmedFilters")
            val filters = if (confirmed == null) JSONObject() else JSONObject(confirmed.toString())
            put("filters", filters.put(field, value))
            choice.optString("comparison").takeIf(String::isNotBlank)?.let { put("comparison", it) }
        }
        "comparison" -> JSONObject().put("comparison", value)
        "estimate" -> if (value in AssistantQueryService.ESTIMATE_CHOICES && choice.optJSONObject("estimateArgs") != null) {
            JSONObject().put("estimate", value).put("estimateTool", choice.optString("estimateTool"))
                .put("estimateArgs", JSONObject(choice.getJSONObject("estimateArgs").toString()))
        } else null
        "advice" -> choice.optJSONObject("evidence")?.let {
            JSONObject().put("advice", value).put("adviceEvidence", JSONObject(it.toString()))
        }
        else -> null
    }

    private fun replySelection(session: JSONObject, text: String): JSONObject? {
        val last = lastTurn(session)?.takeIf { it.optString("state") == "completed" } ?: return null
        val choice = last.optJSONObject("choice") ?: return null
        val reply = text.trim().trimEnd('。', '！', '!', '？', '?')
        return when (choice.optString("field")) {
            "estimate" -> {
                val index = (session.optJSONArray("turns")?.length() ?: 0) - 1
                if (estimateOffer != (session.optString("id") to index)) return null
                val value = when (reply) {
                    "按可识别记录估算", "同意", "可以", "好的", "好", "同意估算", "按可识别记录估算吧" -> AssistantQueryService.ESTIMATE_CHOICES.first()
                    "不估算", "不要", "不用", "不用了", "拒绝", "不需要" -> AssistantQueryService.ESTIMATE_CHOICES.last()
                    else -> return null
                }
                choiceSelection(choice, value)
            }
            "advice" -> {
                val value = when (reply) {
                    "想听建议", "想听", "好的", "好", "可以", "同意", "要", "要建议" -> "想听建议"
                    "只看事实", "不用", "不用了", "不需要", "不要", "拒绝" -> "只看事实"
                    else -> return null
                }
                choiceSelection(choice, value)
            }
            "comparison" -> {
                val value = when (reply) {
                    "本月至今与上月同期", "和上个月比", "和上月比", "上个月", "上月" -> "本月至今与上月同期"
                    "本月至今与前三个月同期月均", "和前三个月同期月均比" -> "本月至今与前三个月同期月均"
                    else -> return null
                }
                choiceSelection(choice, value)
            }
            else -> null
        }
    }

    /** 取消后本轮标记为已中断，晚到结果不会写回。 */
    fun interrupt(sessionId: String) {
        val session = sessions.load(sessionId) ?: return
        val turns = session.optJSONArray("turns") ?: return
        if (turns.length() == 0) return
        val last = turns.optJSONObject(turns.length() - 1) ?: return
        if (last.optString("state") != "running") return
        sessions.finishTurn(sessionId, turns.length() - 1, JSONObject(last.toString()).put("state", "interrupted"))
    }

    /** 把底层异常翻译成用户能照着处理的一句话，不回显上游正文。 */
    private fun failureText(error: Exception): String = when (error) {
        is AssistantHttpException -> when (error.code) {
            401, 403 -> "模型服务拒绝访问，请检查 API Key"
            404 -> "服务地址或模型名不对，请到 AI 设置中核对"
            408 -> "模型服务响应超时，请重试"
            429 -> "模型服务请求太频繁，稍后再试"
            in 500..599 -> "模型服务暂时不可用，稍后再试"
            else -> "模型服务返回错误（HTTP ${error.code}）"
        }
        is AssistantServiceException -> "模型服务返回错误，请稍后重试"
        is AssistantProtocolException -> "返回内容无法识别，请检查 API 地址是否以 /v1 结尾"
        is com.google.adk.kt.agents.LlmCallsLimitExceededException ->
            "查询步骤太多，没能给出结论，换个更具体的问法试试"
        is java.net.SocketTimeoutException -> "模型服务响应超时，请重试"
        is java.net.UnknownHostException, is java.net.ConnectException -> "网络不通，请检查网络或服务地址"
        is java.io.IOException -> "网络连接中断，请重试"
        else -> "查询中断，请重试"
    }

    /** 诊断码：异常类名加上项目内的第一个栈帧，页面一屏就能看全。 */
    private fun diagnostic(error: Exception): String {
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("net.ankio") }
            ?: error.stackTrace.firstOrNull()
        val at = frame?.let { "${it.fileName ?: it.className}:${it.lineNumber}" }.orEmpty()
        return (error.javaClass.simpleName + if (at.isBlank()) "" else " @ $at").take(80)
    }

    /** 可回放上下文：会话摘要 + 预算内最近的问句；更早的轮次已压成要点。 */
    private fun history(session: JSONObject): Pair<String?, List<Pair<String, String>>> {
        val turns = session.optJSONArray("turns") ?: return null to emptyList()
        val summary = session.optString("summary").takeIf { it.isNotBlank() }
        val from = session.optInt("summaryThrough", 0).coerceIn(0, turns.length())
        val recent = (from until turns.length()).mapNotNull { index ->
            val turn = turns.optJSONObject(index) ?: return@mapNotNull null
            val question = turn.optString("question").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            question to turn.optString("status", "ok")
        }
        // 从最近往前累加，超出预算的更早轮次交给摘要，不再逐条回放。
        var used = 0
        val kept = ArrayDeque<Pair<String, String>>()
        for (item in recent.asReversed()) {
            val cost = item.first.length + item.second.length
            if (used + cost > HISTORY_CHAR_BUDGET) break
            used += cost
            kept.addFirst(item)
        }
        return summary to kept.toList()
    }

    /** 历史超出预算时把最早一半轮次压成要点；失败保留原文，不影响本轮回答。 */
    private fun maybeCompact(sessionId: String) {
        val session = sessions.load(sessionId) ?: return
        val turns = session.optJSONArray("turns") ?: return
        val from = session.optInt("summaryThrough", 0).coerceIn(0, turns.length())
        val pending = (from until turns.length()).mapNotNull { index ->
            turns.optJSONObject(index)?.optString("question")?.takeIf { it.isNotBlank() }
        }
        if (pending.size < 4 || pending.sumOf { it.length } <= HISTORY_CHAR_BUDGET) return
        val batch = pending.take(maxOf(1, pending.size / 2))
        val previous = session.optString("summary").takeIf { it.isNotBlank() }
        val config = settings.config()
        val service = app.visionSettings.config()
        val apiKey = app.visionSettings.apiKey() ?: return
        val client = transport
        if (config.model.isBlank() || service.baseUrl.isBlank()) return
        val endpoint = service.baseUrl.trimEnd('/') + "/chat/completions"
        app.scope.launch {
            // 摘要只发送问句本身，明细和金额始终留在本机。
            runCatching {
                val body = JSONObject().put("model", config.model).put("temperature", 0)
                    .put("messages", org.json.JSONArray()
                        .put(JSONObject().put("role", "system").put("content", SUMMARY_PROMPT))
                        .put(JSONObject().put("role", "user").put("content", buildString {
                            if (previous != null) appendLine("已有要点：$previous")
                            batch.forEach { appendLine("- $it") }
                        })))
                val response = client.complete(endpoint, apiKey, body)
                val text = response.getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").optString("content").trim()
                if (text.isNotEmpty()) sessions.setSummary(sessionId, text, from + batch.size)
            }
        }
    }

    /** 最近一轮带查询条件的已完成轮次；继承条件和回放问句必须来自同一轮。 */
    private fun lastQueryTurn(session: JSONObject): JSONObject? {
        val turns = session.optJSONArray("turns") ?: return null
        for (i in turns.length() - 1 downTo 0) {
            val turn = turns.optJSONObject(i) ?: continue
            if (turn.optString("state") != "completed") continue
            if (carryOf(turn) != null) return turn
        }
        return null
    }

    /** 最近一轮保存的继承条件；旧会话没有该字段时回退到卡片里的 carry。 */
    private fun lastCarry(session: JSONObject): JSONObject? = lastQueryTurn(session)?.let(::carryOf)

    private fun carryOf(turn: JSONObject): JSONObject? {
        turn.optJSONObject("carry")?.let { return it }
        val cards = turn.optJSONArray("cards") ?: return null
        val card = cards.optJSONObject(cards.length() - 1) ?: return null
        return card.optJSONObject("detail")?.optJSONObject("carry")
    }

    /** 本机全部分类名（含自定义），用于识别追问里是否已经指定了新范围。 */
    private fun categories(): Set<String> =
        app.store.categoryNames(net.ankio.ledger.core.Direction.EXPENSE).toSet() +
            app.store.categoryNames(net.ankio.ledger.core.Direction.INCOME).toSet()

    private companion object {
        const val MAX_QUESTION = 500
        /** 回放历史约 8000 字，超过就摘要；比模型窗口保守得多。 */
        const val HISTORY_CHAR_BUDGET = 8000
        const val SUMMARY_PROMPT = "把下面的查账问题压成 3 条以内要点，保留时间和范围，不要编造金额。"
        val HABIT_CHOICES = listOf("记住商户", "这次不记")
        val REMEMBERED_MERCHANTS = Regex("(?:查看|列出)?(?:你)?(?:已经|已)?记住的商户(?:有哪些|是什么)?|你记住了哪些商户")
    }
}
