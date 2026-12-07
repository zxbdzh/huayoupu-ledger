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
    private val query by lazy { AssistantQueryService(app.store, monthlyLimit = { app.monthlyBudget.cents() }) }
    // 测试可替换为假传输。
    @Volatile var transport: AssistantTransport = HttpAssistantTransport()

    @Volatile private var job: Job? = null
    @Volatile var runningSession: String? = null
        private set

    val isRunning: Boolean get() = job?.isActive == true

    fun cancel() {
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
        val shared = app.visionSettings
        // 校验和发送使用同一份目的地快照，设置页并发变更时不会把旧授权用于新地址。
        val (config, service, apiKey) = synchronized(shared) {
            Triple(settings.config(), shared.config(), shared.apiKey())
        }
        if (!settings.allows(config, service.baseUrl, apiKey)) return "请先在设置中开启账本助手并同意发送对话与统计汇总"
        if (apiKey == null) return "API Key 无法读取，请重新填写"
        val session = sessions.load(sessionId) ?: return "会话不存在"
        val index = sessions.startTurn(sessionId, text)
        if (index < 0) return "会话不存在"

        // 追问继承：取最近一轮已完成查询的条件，条件只在本地使用。
        val previous = lastCarry(session)
        val history = history(session)
        val collected = JSONArray()
        // 本轮用于作答的查询条件独立于展示，未选卡也能继续追问。
        var carry: JSONObject? = null
        var choice: JSONObject? = null
        runningSession = sessionId
        job = app.scope.launch {
            val result = try {
                AssistantRuntime(query, transport, categories()).run(
                    baseUrl = service.baseUrl,
                    apiKey = apiKey,
                    model = config.model,
                    question = text,
                    history = history,
                    previous = previous,
                    selection = selection,
                    onCard = { collected.put(it) },
                    onCarry = { latest -> carry = latest },
                    onChoice = { latest -> choice = latest },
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
            val state = when {
                result.status == "failed" -> "failed"
                else -> "completed"
            }
            sessions.finishTurn(sessionId, index, JSONObject()
                .put("question", text)
                .put("state", state)
                .put("status", result.status)
                .put("cards", collected)
                // 追问条件跟着轮次保存，明细不出卡时也能继承。
                .put("carry", carry ?: JSONObject.NULL)
                // 澄清候选跟着轮次保存，页面刷新后仍能点选。
                .put("choice", choice ?: JSONObject.NULL)
                .put("explanation", result.explanation)
                .put("error", result.error)
                .put("errorDetail", result.detail)
                .put("createdAt", System.currentTimeMillis()))
            runningSession = null
            job = null
            app.changed()
        }
        app.changed()
        return null
    }

    fun reportRecords(detail: JSONObject, category: String?, beforeAt: Long, beforeId: Long): JSONObject =
        query.reportRecords(detail, category, beforeAt, beforeId)

    /** 用户在澄清卡上点了候选：用原问句加选定条件重跑一轮。 */
    fun choose(sessionId: String, field: String, value: String): String? {
        if (field !in setOf("merchant", "account")) return "不支持的澄清字段"
        val session = sessions.load(sessionId) ?: return "会话不存在"
        val turns = session.optJSONArray("turns") ?: return "没有可澄清的问题"
        val question = (turns.length() - 1 downTo 0).asSequence()
            .mapNotNull { turns.optJSONObject(it) }
            .firstOrNull { it.optJSONObject("choice") != null }
            ?.optString("question")?.takeIf { it.isNotBlank() }
            ?: return "没有可澄清的问题"
        return ask(sessionId, question, JSONObject().put("filters", JSONObject().put(field, value)))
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

    /** 可回放上下文：只取最近一轮真正带查询条件的问句，旧主题不随追问发给模型。 */
    private fun history(session: JSONObject): List<Pair<String, String>> {
        val turn = lastQueryTurn(session) ?: return emptyList()
        val question = turn.optString("question").takeIf { it.isNotBlank() } ?: return emptyList()
        return listOf(question to turn.optString("status", "ok"))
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
    }
}
