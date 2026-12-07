package net.ankio.ledger.assistant

import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import net.ankio.ledger.data.CategoryCatalog
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** 一轮运行的结果；卡片已在运行过程中通过回调交给本地页面。 */
data class AssistantResult(
    val status: String,
    val explanation: String = "",
    val error: String = "",
    /** 诊断码：异常简单类名，仅失败时展示，方便远程定位问题。 */
    val detail: String = "",
)

/**
 * 一轮对话的编排：构造 Agent、限定预算、收集本地卡片、把纯文本解释回传。
 * 每轮使用独立 ADK 会话，历史只以“用户问题 + 受控状态”的摘要重新注入。
 */
class AssistantRuntime(
    private val queryService: AssistantQueryService,
    private val transport: AssistantTransport,
    /** 本机分类名（含自定义），用于识别问题是否带来了新主题。 */
    private val knownCategories: Set<String> = emptySet(),
) {
    suspend fun run(
        baseUrl: String,
        apiKey: String,
        model: String,
        question: String,
        history: List<Pair<String, String>> = emptyList(),
        previous: JSONObject? = null,
        /** 用户在澄清卡上点选的候选条件。 */
        selection: JSONObject? = null,
        onCard: (JSONObject) -> Unit,
        /** 本轮最后一次查询的继承条件，由调用方随轮次保存。 */
        onCarry: (JSONObject) -> Unit = {},
        /** 条件有多个匹配时回传候选。 */
        onChoice: (JSONObject) -> Unit = {},
    ): AssistantResult {
        val intent = question.trim()
        // 只忽略句尾礼貌语，避免带额外操作的请求也被当成状态核对。
        val statusIntent = STATUS_POLITE_SUFFIX.replace(intent, "").trimEnd()
        if (WRITE_REQUEST.containsMatchIn(intent) && !READ_STATUS_REQUEST.containsMatchIn(statusIntent) &&
            !HYPOTHETICAL_REQUEST.containsMatchIn(intent)) return writeRefusal()
        // 先识别明确的退款汇总问题，否则模型漏传退款条件会拿普通支出作答。
        if (REFUND_TOTAL_REQUEST.containsMatchIn(intent)) {
            return AssistantResult(status = "unsupported", explanation = "暂不支持汇总退款金额，可查询退款账单明细。")
        }
        val redaction = AssistantRedaction()
        return try {
            val toolsUsed = AtomicInteger(0)
            val cards = linkedMapOf<String, JSONObject>()
            val failures = mutableListOf<Triple<String, String, String>>()
            var localAnswer = ""
            var unsupportedTool = false
            // 内容类问题仍由本机回答；即使模型误用了统计工具，也不把统计当成商品或菜品明细。
            val suppressCards = isContentQuestion(question)
            val followUp = isFollowUp(question)
            // 自带新主题或自带时间与统计谓词的完整问句都按新查询处理，旧分类、商户和金额门槛一律不带。
            val newTopic = followUp && (introducesTopic(question) || isSelfContained(question))
            // 工具执行与后续回放共用同一个口径，内部控制值不混入工具结果。
            // 省略式追问沿用上一轮的口径（随 carry 保存）；问题自己说了指标时不覆盖。
            val inheritedMetric = previous?.optString("metric")?.takeIf { it in METRIC_VALUES }
            val decision = metricDecision(question)
            // 省略式追问才继承上一轮口径；本轮自己说了口径（含明确排除）时以本轮为准。
            val metric = if (followUp && !newTopic && !decision.explicit && inheritedMetric != null) {
                inheritedMetric
            } else {
                decision.metric
            }
            val queryPrevious = when {
                !followUp -> null
                metric == "balance" -> withoutDirection(
                    if (newTopic && namesTime(question)) null else if (newTopic) structuralOnly(previous) else previous,
                )
                newTopic && namesTime(question) -> null
                newTopic -> structuralOnly(previous)
                else -> previous
            }
            val querySelection = if (metric == "balance") withoutDirection(selection) else selection
            // 只有真正的省略追问才需要旧问句的语境；完整问题加语气词不必回放历史。
            val needsContext = followUp && !newTopic
            val tools = AssistantTools.all(
                queryService, queryPrevious,
                onCard = { card -> if (!suppressCards) cards[card.getString("kind")] = card },
                // 口径随条件一起保存，追问才能沿用；QueryService 不认识该键，只在本机传递。
                onCarry = { carry -> onCarry(JSONObject(carry.toString()).put("metric", metric)) },
                selection = querySelection,
                onChoice = onChoice,
                requiredMetric = metric,
                onResult = { name, result ->
                    val status = result.getString("status")
                    // 修正后成功就使用新查询结果，不让同一工具的旧筛选错误盖住答案。
                    if (status == "ok") failures.removeAll { it.first == name && it.second == "invalid_filter" }
                    else failures += Triple(name, status, result.optString("message"))
                    if (status == "ok") {
                        val card = result.getJSONObject("card")
                        when (name) {
                            "ledger_list" -> localAnswer = ledgerListAnswer(card)
                            "ledger_budget" -> localAnswer = budgetAnswer(card)
                        }
                    }
                },
            ).map { tool ->
                object : com.google.adk.kt.tools.FunctionTool(tool.name, tool.description) {
                    override fun declaration() = tool.declaration()
                    override suspend fun execute(ctx: com.google.adk.kt.tools.ToolContext, args: Map<String, Any?>): Any {
                        if (toolsUsed.incrementAndGet() > MAX_TOOL_CALLS) return mapOf("status" to "unavailable")
                        // 只还原交给本机查询的副本，ADK 历史仍保留模型返回的占位符。
                        val localArgs = redaction.restoreArguments(args)
                        if (localArgs == null) {
                            failures += Triple(tool.name, "invalid_filter", "无法识别查询中的遮盖内容，请重新输入筛选条件")
                            return AssistantOutbound.toolPayload(tool.name, "invalid_filter", null)
                        }
                        val queryArgs = JSONObject(localArgs.toString()).apply {
                            if (metric == "balance") remove("direction")
                            // 用户明确说了口径、口径来自上一轮继承、或模型漏传/传了非法值时，
                            // 用本机判定的指标兜底；只有「本轮没指定、也没继承」时才信模型。
                            // 只有 baseline 且没有自定义基期才是金额月报；否则仍是普通对比，必须按本轮指标。
                            val modelMetric = optString("metric")
                            val monthlyReport = optString("baseline") == "recent_three_months" &&
                                optString("baseFrom").isBlank() && optString("baseThrough").isBlank()
                            val pinned = decision.explicit || (followUp && !newTopic && inheritedMetric != null)
                            if (tool.name == "ledger_compare" && metric in setOf("amount", "count") &&
                                !monthlyReport &&
                                (pinned || modelMetric !in setOf("amount", "count"))
                            ) {
                                put("metric", metric)
                            }
                        }
                        return tool.execute(ctx, queryArgs.keys().asSequence().associateWith { queryArgs.get(it) })
                    }
                }
            }
            val agent = LlmAgent.builder()
                .name(AGENT_NAME)
                .model(AssistantModel(transport, baseUrl, apiKey, model, tools.map { it.declaration() }, redaction, metric) {
                    unsupportedTool = true
                })
                .instruction(AssistantPrompt.INSTRUCTION)
                .tools(tools)
                .build()
            val runner = InMemoryRunner(agent, APP_NAME)
            try {
                val sessionId = UUID.randomUUID().toString()
                runner.sessionService.createSession(SessionKey(APP_NAME, USER_ID, sessionId))
                val prompt = replay(history, question, needsContext, redaction)
                val events = withTimeout(TIMEOUT_MS) {
                    runner.runAsync(
                        APP_NAME, USER_ID, sessionId,
                        Content(role = "user", parts = listOf(Part(text = prompt))),
                        emptyMap(),
                        RunConfig(streamingMode = StreamingMode.SSE, maxLlmCalls = MAX_LLM_CALLS),
                    ).toList()
                }
                if (unsupportedTool) return writeRefusal()
                val error = events.firstNotNullOfOrNull { it.errorMessage?.takeIf(String::isNotBlank) }
                val failure = failures.firstOrNull { it.second == "needs_clarification" } ?: failures.firstOrNull()
                if (failure != null) return AssistantResult(status = failure.second, explanation = failure.third)
                if (localAnswer.isNotBlank()) return AssistantResult(status = "ok", explanation = localAnswer)
                if (toolsUsed.get() > MAX_TOOL_CALLS) return AssistantResult(status = "failed", error = "查询步骤太多，换个更具体的问法试试")
                if (error != null) {
                    cards.values.toList().takeLast(MAX_CARDS).forEach(onCard)
                    val message = if (cards.isEmpty()) "解释没有返回，请重试" else "解释没有返回，可查看下方卡片或重试"
                    return AssistantResult(status = "failed", error = message, detail = "EventError")
                }
                if (suppressCards && toolsUsed.get() > 0) return AssistantResult(status = "ok", explanation = "请按商户或分类重新询问账单明细。")
                val text = events.lastOrNull()?.content?.takeIf { content ->
                    content.role == "model" && content.parts.none { it.functionCall != null || it.functionResponse != null }
                }?.parts?.mapNotNull { it.text }?.joinToString("").orEmpty().trim()
                val restored = redaction.restore(text)
                val marker = restored.lineSequence().lastOrNull()?.trim().orEmpty()
                val explanation = CARD_MARKER.replace(restored, "").trim()
                // 模型没有写权限。即使没有发起工具调用，也不能展示它声称完成了修改的文字。
                if (WRITE_SUCCESS.containsMatchIn(explanation)) return writeRefusal()
                if (explanation.isBlank()) {
                    cards.values.toList().takeLast(MAX_CARDS).forEach(onCard)
                    return AssistantResult(status = "failed", error = "模型没有给出文字回答，请重试")
                }
                val selected = CARD_MARKER.matchEntire(marker)?.groupValues?.get(1)?.split(',')?.map(String::trim).orEmpty()
                if ("none" !in selected) selected.distinct().mapNotNull(cards::get).take(MAX_CARDS).forEach(onCard)
                AssistantResult(status = "ok", explanation = explanation)
            } finally {
                runner.close()
            }
        } finally {
            redaction.close()
        }
    }

    private fun writeRefusal() = AssistantResult(
        status = "unsupported",
        explanation = "我只能查账，未执行任何修改。请在账本页面手动处理。",
    )

    private fun budgetAnswer(card: JSONObject): String {
        val month = card.getString("from").take(7)
        if (!card.has("limit")) return "账本尚未设置每月支出限额。"
        val remaining = card.getLong("remaining")
        val status = if (remaining < 0) "超支 ${centsToText(-remaining)} 元" else "剩余 ${centsToText(remaining)} 元"
        return "$month 的月支出限额为 ${centsToText(card.getLong("limit"))} 元，已用 ${centsToText(card.getLong("spent"))} 元，$status。限额每月沿用。"
    }

    private fun ledgerListAnswer(card: JSONObject): String {
        val detail = card.getJSONObject("detail")
        val reviewing = detail.optString("state") == "review"
        val refunds = detail.optString("refund") == "any"
        val reimbursement = detail.optString("reimbursement") == "required"
        if (!reviewing && !refunds && !reimbursement) return listAnswer(card)
        val title = when {
            reviewing && refunds -> "待确认退款"
            reviewing -> "待确认账单"
            refunds && reimbursement -> "需要报销的已入账退款"
            refunds -> "已入账退款"
            else -> "需要报销的账单"
        }
        val rows = card.getJSONArray("rows")
        return buildString {
            val listed = rows.length()
            val count = card.optLong("matchedCount", listed.toLong())
            append("${card.getString("from")} 至 ${card.getString("through")}，共 $count 笔$title。")
            if (count > listed) append("本次列出 $listed 笔。")
            if (reimbursement) append("账本未记录这些账单是否已结清。")
            for (i in 0 until listed) {
                val row = rows.getJSONObject(i)
                val merchant = row.optString("merchant").ifBlank { "未记录商户" }
                val refundRecord = row.has("refunded")
                append("\n- $merchant · ")
                if (refundRecord) {
                    if (row.has("originalAmount")) append("原付 ${centsToText(row.getLong("originalAmount"))} 元 · ")
                    val label = if (!reviewing) "已退" else if (row.optString("refundMode") == "single") "本次成功退款" else "累计成功退款"
                    append("$label ${centsToText(row.getLong("refunded"))} 元 · ")
                }
                // 待确认退款的识别金额不能当作最终实付；原因和退款口径沿用详情页。
                if (reviewing && refundRecord) append("实付待核实")
                else if (row.isNull("amount")) append("金额待核实")
                else append("${if (refundRecord) "实付 " else ""}${centsToText(row.getLong("amount"))} 元")
                val reason = row.optString("reason")
                if (reviewing && reason.isNotBlank()) append(" · 待确认原因：$reason")
            }
        }
    }

    /** 明细文字由本机按账单生成；当账单数量较多时进行归纳，否则列举。 */
    private fun listAnswer(card: JSONObject): String {
        val rows = card.getJSONArray("rows")
        if (rows.length() == 0) return "没有找到相关账单。"

        // 归纳逻辑：当账单笔数较多时，按金额分组统计
        if (rows.length() > 5) {
            val merchantMap = mutableMapOf<String, Long>()
            var totalAmount = 0L
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val merchant = row.optString("merchant").trim().let { if (it.isEmpty() || it in GENERIC_MERCHANTS) "其他" else it }
                val amount = row.optLong("amount", 0L)
                merchantMap[merchant] = merchantMap.getOrDefault(merchant, 0L) + amount
                totalAmount += amount
            }

            val sortedMerchants = merchantMap.entries
                .sortedByDescending { it.value }
                .take(3)

            return buildString {
                append("共查到 ${rows.length()} 笔账单，合计 ${centsToText(totalAmount)} 元。\n")
                append("主要花在：")
                append(sortedMerchants.joinToString("、") { "${it.key}(${centsToText(it.value)}元)" })
                append("。")
                // 明细不出卡片，别让用户往下找；商户多时点明总数。
                if (merchantMap.size > sortedMerchants.size) append("涉及 ${merchantMap.size} 个商户。")
            }
        }

        // 少量账单：维持原有列举逻辑
        val seen = linkedSetOf<String>()
        var unknown = false
        for (i in 0 until rows.length()) {
            val merchant = rows.getJSONObject(i).optString("merchant").trim()
            if (merchant.isEmpty() || merchant in GENERIC_MERCHANTS) unknown = true else seen += merchant
        }
        return buildList {
            if (seen.isNotEmpty()) add("查到的商户：${seen.joinToString("、")}。")
            if (unknown) add("部分账单未记录具体商户。")
            add("账单未记录具体商品或菜品。")
        }.joinToString("\n")
    }

    /** 分转元，仅用于明细归纳回显。 */
    private fun centsToText(cents: Long): String = "%d.%02d".format(cents / 100, cents % 100)

    /**
     * 内容类问法：问「吃了什么、是不是吃了火锅」而不是金额、笔数、排行或对比。
     * 只要出现吃买喝类动词且没有统计口径词就判为内容类，避免把「吃饭花了多少」误判。
     */
    private fun isContentQuestion(question: String): Boolean {
        val contentVerb = listOf("吃", "买", "喝", "逛", "玩").any { question.contains(it) }
        val asksAmount = listOf("多少", "几笔", "几项", "几次", "排行", "最多", "占比", "对比", "比上", "合计", "总额", "花多", "花了", "支出", "开销", "贵了")
            .any { question.contains(it) }
        return contentVerb && !asksAmount
    }

    /** 独立新问题不回放旧筛选；只有明确的追问代词才需要历史线索。 */
    private fun replay(
        history: List<Pair<String, String>>,
        question: String,
        followUp: Boolean,
        redaction: AssistantRedaction,
    ): String {
        if (history.isEmpty() || !followUp) return redaction.mask(question)
        // 只带最近一轮查询：更早的主题和当前追问无关，不能顺手发给模型。
        val recent = history.takeLast(MAX_HISTORY_TURNS)
        return buildString {
            appendLine("最近对话（仅供理解追问，不包含任何金额数据）：")
            for ((q, status) in recent) appendLine("- 用户：${redaction.mask(redaction.maskHistory(q))}（结果：$status）")
            appendLine()
            append("本轮问题：${redaction.mask(question)}")
        }
    }

    /**
     * 只有指代前缀或「呢/嘛」这类省略语气才算追问。
     * 「吗/吧/啊」多用于完整问句（「这个月花多了吗」），单独出现不足以判定追问；
     * 句末问号先剥掉再判断，避免「上个月呢？」因问号丢掉真正的追问。
     */
    private fun isFollowUp(question: String): Boolean {
        val text = question.trim().trimEnd('？', '?', '。', '.', '！', '!', '~', '～', ' ')
        val particle = text.trimEnd('呢', '嘛').length < text.length
        return particle || FOLLOW_PREFIXES.any(text::startsWith)
    }

    /** 问题里出现已确认的分类名，说明它在指定新的查询范围，旧筛选不能再沿用。 */
    private fun introducesTopic(question: String): Boolean = topicNames.any(question::contains)

    /** 分类名含内置与自定义；自定义二级“一级/二级”也按末级名匹配用户口语。 */
    private val topicNames: List<String> by lazy {
        val builtIn = (CategoryCatalog.expense + CategoryCatalog.income)
            .flatMap { group -> listOf(group.name) + group.children }
        val custom = knownCategories.flatMap { listOf(it, it.substringAfterLast('/')) }
        (builtIn + custom).filter { it.length >= 2 }.distinct()
    }

    /** 问题自己说了时间（上月、本周、10 月、最近三天、近三个月），就不再借上一轮的日期。 */
    private fun namesTime(question: String): Boolean =
        TIME_WORDS.any(question::contains) ||
            Regex("\\d{1,2}\\s*月|\\d{1,2}-\\d{1,2}|近\\s*[0-9一二三四五六七八九十]\\s*个?\\s*月")
                .containsMatchIn(question)

    /** 自带时间与统计谓词的完整问句（「这个月花多了吗」）按新问题处理，不继承旧筛选。 */
    private fun isSelfContained(question: String): Boolean =
        namesTime(question) && SELF_CONTAINED_WORDS.any(question::contains)

    /** 本轮问题自己提到了口径（含明确排除）；没提才沿用上一轮的指标。 */
    private fun mentionsMetric(question: String): Boolean = metricDecision(question).explicit

    /** 独立问题只借上一轮的时间范围；分类、商户、金额门槛等旧筛选不能影响新查询。 */
    private fun structuralOnly(value: JSONObject?): JSONObject? = value?.let { source ->
        JSONObject().apply {
            for (key in TIME_KEYS) if (source.has(key)) put(key, source.get(key))
        }
    }

    /** 结余需要同时统计收支，只清除方向，仍保留用户确认的商户、账户等筛选。 */
    private fun withoutDirection(value: JSONObject?): JSONObject? = value?.let {
        JSONObject(it.toString()).apply {
            remove("direction")
            optJSONObject("filters")?.remove("direction")
        }
    }

    /**
     * 口径决策集中在一处：明确 / 沿用 / 排除都从这里出，避免各分支各判一套。
     * [explicit] 为 true 表示本轮问题自己指定了口径（包括「两者都不要」），不能再继承上一轮。
     */
    private data class MetricDecision(val metric: String, val explicit: Boolean)

    private fun metricDecision(question: String): MetricDecision {
        val denied = deniedMetricWords(question)
        val denyBalance = BALANCE_WORD in denied
        if (question.contains(BALANCE_WORD) && !denyBalance) return MetricDecision("balance", true)
        val denyAmount = ONLY_COUNT.any(question::contains) || AMOUNT_WORDS.any(denied::contains)
        val denyCount = ONLY_AMOUNT.any(question::contains) || COUNT_WORDS.any(denied::contains)
        val count = !denyCount && COUNT_WORDS.any(question::contains)
        // 收入/支出只是方向，「多少笔」中的多少也不是金额请求。
        val amountQuestion = Regex("(?:一共|总共|合计|总计|共)?有?(?:多少笔|几笔|笔数|几次)").replace(question, "")
        val amount = !denyAmount && AMOUNT_WORDS.any(amountQuestion::contains)
        return when {
            amount && count -> MetricDecision("both", true)
            count -> MetricDecision("count", true)
            amount -> MetricDecision("amount", true)
            // 排除指标后若没有明确要查的另一项，只发状态，也不借用旧口径。
            denyAmount || denyCount || denyBalance -> MetricDecision("none", true)
            // 没提口径：默认金额，但标记为非明确，追问可以继承上一轮。
            else -> MetricDecision("amount", false)
        }
    }

    private fun deniedMetricWords(question: String): Set<String> = buildSet {
        for (sentence in question.split(SENTENCE_END)) {
            val clauses = sentence.split(CLAUSE_SEPARATOR)
            for ((index, clause) in clauses.withIndex()) {
                for (denial in METRIC_DENIAL.findAll(clause)) {
                    val after = clause.substring(denial.range.last + 1).trimStart()
                    val targets = leadingDenialTargets(after.replaceFirst(DENIAL_ACTION, ""))
                    // 已有宾语时只排除相连的指标，不回指上一分句。
                    if (targets.isNotEmpty()) {
                        addAll(targets)
                        continue
                    }
                    // 只有省略宾语的否定才回指前文；「不看交通」是筛选条件。
                    if (!DENIAL_END.matches(after)) continue
                    val before = clause.substring(0, denial.range.first).trim()
                    val subject = before.ifBlank { clauses.getOrNull(index - 1).orEmpty().trim() }
                    addAll(postposedDenialTargets(subject))
                }
            }
        }
    }

    private fun leadingDenialTargets(text: String): List<String> {
        val words = METRIC_WORD.findAll(text).iterator()
        if (!words.hasNext()) return emptyList()
        val first = words.next()
        if (first.range.first != 0) return emptyList()

        // 「不要金额和结余」覆盖两个宾语，遇到非并列连接就结束。
        val targets = mutableListOf(first.value)
        var end = first.range.last + 1
        for (word in words) {
            if (!METRIC_JOINER.matches(text.substring(end, word.range.first))) break
            targets += word.value
            end = word.range.last + 1
        }
        return targets
    }

    private fun postposedDenialTargets(subject: String): List<String> {
        val group = COLLECTIVE_END.find(subject)
        val text = if (group == null) subject else subject.substring(0, group.range.first)
        val words = METRIC_WORD.findAll(text).toList()
        val last = words.lastOrNull() ?: return emptyList()
        if (last.range.last != text.lastIndex) return emptyList()
        if (group == null) return listOf(last.value)

        // 「全都」只覆盖紧邻且确实并列的指标，不能拉上更早提过的统计。
        val targets = mutableListOf(last.value)
        var start = last.range.first
        for (word in words.dropLast(1).asReversed()) {
            if (!METRIC_JOINER.matches(text.substring(word.range.last + 1, start))) break
            targets += word.value
            start = word.range.first
        }
        return targets
    }

    private companion object {
        val STATUS_POLITE_SUFFIX = Regex("[，,。！？?]\\s*(?:谢谢(?:你)?|多谢|感谢(?:你)?)[。！!]?$")
        // 「确认退款是否已入账」是在核对状态，即使句首含有确认，也应继续只读查询。
        val READ_STATUS_REQUEST = Regex(
            "确认[^，。？！]{0,40}(?:是否[^，。？！]*|了吗|了没|了没有|有没有[^，。？！]*|的(?:入账|退款|报销|确认)状态|(?:待确认|待入账|已入账)还是(?:待确认|待入账|已入账))[？?。]?$",
        )
        val WRITE_SUCCESS = Regex(
            "(?:已(?:经)?(?:为你|帮你)?(?:被)?(?:从(?:账本|记录)(?:中|里))?(?:成功)?|成功)(?:删除|删掉|新增|添加|新建|记了一笔|记账|改成|修改|调整|调高|调低|设置)(?![失败未])" +
                "|已(?:经)?(?:为你|帮你)?确认(?:了|成功|这笔|那笔|账单)|(?:删除|新增|修改|调整|调高|调低|记账|更改|确认)成功" +
                "|(?:账单|预算|分类)[^。！？\\n]{0,20}(?:已(?:被)?更改|已(?:被)?更新)",
        )
        val HYPOTHETICAL_REQUEST = Regex("(?:如果|假如|假设)[^。！？]{1,60}(?:多少|如何|会怎样)")
        // 代办动作可能跟在对象后。仅匹配直接跟动作的「请帮我」，保留「帮我查」类问法。
        val WRITE_REQUEST = Regex(
            "(?:^|(?:请|麻烦)?(?:帮我|替我|给我))(?:(?:请|麻烦|能不能|能否|可以|帮我|替我|给我|把|将)\\s*)*" +
                "(?:新增|添加|新建|记一笔|记账|删除|删掉|确认(?:这|那|第|账单|退款|掉|全部|所有)|改分类|改成|调整|调高|调低|设置|修改)(?!(?:方法|步骤|按钮))" +
                "|^(?:请|帮我|替我|把|将)[^，。？！]{0,40}(?:改成|删掉|确认掉|调高|调低)",
        )
        val REFUND_TOTAL_REQUEST = Regex(
            "退款(?:的)?(?:总[金数]?额|金额(?:合计|汇总|总计)|(?:一共|总共|合计|累计|总计|加起来)(?:退了?)?(?:多少|几元))" +
                "|(?:一共|总共|合计|累计|总计)(?:退款|退了?)(?:金额|多少|几元)|(?:汇总|合计|总计)退款金额" +
                // 时间范围加「退了多少钱」是在问合计；「这笔退了多少钱」仍走明细。
                "|(?:今天|昨天|[本上这]个?月|[本上这]周|今年|去年|[本上这]个?季度|这段时间)\\s*退了?(?:多少钱|多少元|几元)",
        )
        const val APP_NAME = "huayoupu_ledger"
        const val AGENT_NAME = "ledger_assistant"
        const val USER_ID = "local"
        // 本地结果不回传，轮次上限只用于防止模型重复查询。
        const val TIMEOUT_MS = 90_000L
        const val MAX_LLM_CALLS = 16
        const val MAX_TOOL_CALLS = 12
        // 追问只回放最近一轮查询，更早的话题不携带。
        const val MAX_HISTORY_TURNS = 1
        const val MAX_CARDS = 2
        val FOLLOW_PREFIXES = listOf(
            "那", "那么", "还是", "继续", "刚才", "上面", "前面", "它", "同样", "再看", "改看", "换成",
        )
        // 这几种口径可以随 carry 继承；none 表示本轮明确两种指标都不要。
        val METRIC_VALUES = setOf("amount", "count", "balance", "both", "none")
        val AMOUNT_WORDS = listOf("金额", "钱", "花费", "合计", "总计", "总额", "多少钱", "多少元", "花了多少", "花费多少", "支出多少", "收入多少")
        val COUNT_WORDS = listOf("几笔", "多少笔", "笔数", "次数", "几次", "多少次")
        const val BALANCE_WORD = "结余"
        val METRIC_WORD = Regex((AMOUNT_WORDS + COUNT_WORDS + BALANCE_WORD)
            .sortedByDescending(String::length).joinToString("|", transform = Regex::escape))
        val SENTENCE_END = Regex("[。.!！?？;；\\r\\n]")
        val CLAUSE_SEPARATOR = Regex("[，,]")
        val DENIAL_ACTION = Regex("^(?:(?:再|统计|算|看|提|说|讲|给|按|查)\\s*)+")
        val DENIAL_END = Regex("^(?:再|说|讲|提|算|看|给我|给|统计|查|了|啦|吧|就好|即可|\\s)*$")
        val COLLECTIVE_END = Regex("(?:全都|统统|全部|都|均|全)$")
        val METRIC_JOINER = Regex("\\s*(?:和|与|及|跟|以及|、)\\s*")
        // 只收「自带统计动作」的词：多少、合计、几笔这类可以省略主题，不能当完整问句。
        val SELF_CONTAINED_WORDS = listOf(
            "花多", "花得", "花费多", "花费了", "花了多少", "花费多少", "支出多少", "收入多少", "花了",
            "少花", "贵了", "便宜", "开销", "结余", "对比", "比上", "比去", "排行", "最多", "占比",
            "总共", "一共", "吃多", "买多", "喝多", "玩多", "逛多",
        )
        val ONLY_COUNT = listOf("只看笔数", "只要笔数", "只算笔数", "只统计笔数", "只数笔数", "只按笔数")
        val ONLY_AMOUNT = listOf("只看金额", "只要金额", "只算金额", "只统计金额", "只按金额")
        // 两种语序共用词表和「别」的词边界，避免「别再/别给」后置时漏判或把「类别」误当否定。
        val METRIC_DENIAL = Regex(
            "(?:不要|不看|不用|不算|不需要|不必|免了|去掉|排除|(?<![类分区域级个性特识告])别(?:提|说|讲|算|看|给我?|再|统计|按))",
        )
        val TIME_KEYS = listOf("from", "through", "period", "days", "months")
        val TIME_WORDS = listOf(
            "今天", "昨天", "前天", "本周", "这周", "上周", "本月", "这个月", "上月", "上个月",
            "本季度", "这季度", "上季度", "今年", "去年", "最近", "近几", "近一", "近半",
        )
        val CARD_MARKER = Regex("\\[\\[cards:([^\\]\\r\\n]*)]]")
        val GENERIC_MERCHANTS = setOf("支付宝支出", "微信支付", "导入账单", "给商家看订单")
    }
}
