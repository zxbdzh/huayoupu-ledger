package net.ankio.ledger.assistant

import net.ankio.ledger.data.CategoryCatalog
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/** 一轮运行的结果；卡片已在运行过程中通过回调交给本地页面。 */
data class AssistantResult(
    val status: String,
    val explanation: String = "",
    val error: String = "",
    /** 诊断码：异常简单类名，仅失败时展示，方便远程定位问题。 */
    val detail: String = "",
    /** 本轮实际调用过的工具轨迹（名称、耗时、状态），只用于界面展示。 */
    val tools: org.json.JSONArray = org.json.JSONArray(),
)

/**
 * 每问独立运行；读账时保留本机证据，生活对话只使用本次授权的原话。
 */
class AssistantRuntime(
    private val queryService: AssistantQueryService,
    private val transport: AssistantTransport,
    /** 本机分类名（含自定义），用于识别问题是否带来了新主题。 */
    knownCategories: Set<String> = emptySet(),
    private val categoryNames: () -> Set<String> = { knownCategories },
) {
    suspend fun run(
        baseUrl: String,
        apiKey: String,
        model: String,
        question: String,
        history: List<Pair<String, String>> = emptyList(),
        /** 已摘要的更早轮次要点；没有摘要时为空。 */
        historySummary: String? = null,
        previous: JSONObject? = null,
        /** 用户在澄清卡上点选的候选条件。 */
        selection: JSONObject? = null,
        onCard: (JSONObject) -> Unit,
        /** 本轮最后一次查询的继承条件，由调用方随轮次保存。 */
        onCarry: (JSONObject) -> Unit = {},
        /** 条件有多个匹配时回传候选。 */
        onChoice: (JSONObject) -> Unit = {},
        answerStyle: () -> String = { "" },
        onMerchantGroups: (List<String>, JSONObject) -> Unit = { _, _ -> },
        /** 本轮工具轨迹，仅供界面展示，不含参数与结果内容。 */
        onTrace: (org.json.JSONArray) -> Unit = {},
        /** 流式增量正文，仅用于界面边生成边显示。 */
        onDelta: (String) -> Unit = {},
        /** 仅由本机输入栏在本轮原话授权有效时传入，卡片点击和历史回放始终不传。 */
        rawQuestion: String? = null,
        /** 用户本次勾选允许发送的账单字段；只在这一问原样出站，不进入历史或下一问。 */
        evidence: String? = null,
    ): AssistantResult {
        val intent = question.trim()
        // 文字处理不授权查账，先于历史继承处理；回复也明确说明本次没有查询。
        if (TEXT_TASK.containsMatchIn(intent)) {
            return AssistantResult("ok", "我目前可以查询和解释本机账单，暂不处理词句释义、翻译或改写。这次没有查询账单。要查账时，请直接告诉我时间和范围。")
        }
        if (CAPABILITY_QUESTION.matches(intent.trimEnd('？', '?', '。', '！', '!'))) {
            val introduction = if ("是谁" in intent || "叫什么" in intent) "我是${AssistantPrompt.NAME}，花有谱的记账搭子。" else CAPABILITY_ANSWER
            return AssistantResult("ok", introduction)
        }
        // 只忽略句尾礼貌语，避免带额外操作的请求也被当成状态核对。
        val statusIntent = STATUS_POLITE_SUFFIX.replace(intent, "").trimEnd()
        if (requestsWrite(intent, statusIntent)) return writeRefusal()
        // 退款和报销的金额都由本机算：模型拿不到这些数，也不能拿普通支出顶替。
        if (REFUND_TOTAL_REQUEST.containsMatchIn(intent)) {
            val chosen = selection?.optString("refundKind").orEmpty()
            if (chosen !in REFUND_CHOICES) {
                onChoice(JSONObject().put("field", "refundKind")
                    .put("candidates", org.json.JSONArray(REFUND_CHOICES)))
                return AssistantResult(
                    "needs_clarification",
                    "退款有两种算法：看钱是哪天记进来的，或者看原来那笔消费是哪天的。",
                )
            }
            val period = REFUND_PERIODS.entries.firstOrNull { intent.contains(it.key) }?.value ?: "this_month"
            return AssistantResult("ok", refundAnswer(queryService.refundSummary(JSONObject().put("period", period)), chosen))
        }
        if (REIMBURSEMENT_OUTSTANDING.containsMatchIn(intent)) {
            return AssistantResult("ok", reimbursementAnswer(queryService.reimbursementOutstanding()))
        }
        // 选择与依据均由 Controller 从当前会话最后一轮取回，不交给模型推断授权。
        if (selection?.optString("advice") in ADVICE_CHOICES) selection?.optJSONObject("adviceEvidence")?.let { evidence ->
            return AssistantResult("ok", adviceAnswer(evidence, selection.optString("advice") == "想听建议"))
        }
        if (selection?.optString("estimate") in AssistantQueryService.ESTIMATE_CHOICES) {
            if (selection?.optString("estimate") == AssistantQueryService.ESTIMATE_CHOICES.last()) {
                return AssistantResult("ok", "好的，这次不估算，也不会用更宽范围的金额代替。")
            }
            val args = selection?.optJSONObject("estimateArgs") ?: return AssistantResult("needs_clarification", "这个估算选择已失效，请重新提问。")
            val tool = selection.optString("estimateTool")
            val result = queryService.execute(tool, args, selection = selection)
            if (result.optString("status") != "ok") return AssistantResult(result.optString("status"), result.optString("message"))
            val card = result.getJSONObject("card")
            onCard(card)
            onCarry(JSONObject(card.getJSONObject("detail").getJSONObject("carry").toString()))
            return AssistantResult("ok", "按可识别记录估算：${statisticsAnswer(card, metricDecision(question).metric)}可能遗漏未明确标记的记录，不代表全部。")
        }
        // 省略式原因追问只改月份；本机沿用实际查过的范围，避免模型漏查或带回旧筛选。
        if (MONTH_CHANGE_REASON.matches(intent)) return compareLastQueryThisMonth(question, previous, selection, onCard, onCarry, onChoice)
        val comparison = selection?.optString("comparison")?.takeIf { it in COMPARISON_CHOICES }
        if (comparison == COMPARISON_CHOICES[1] && metricDecision(question).metric == "count") {
            return AssistantResult("unsupported", "前三个月同期月均暂不支持笔数对比，可以改问和上月同期比。")
        }
        if (comparison == null && VAGUE_COMPARISON.containsMatchIn(intent) && !EXPLICIT_BASELINE.containsMatchIn(intent)) {
            onChoice(JSONObject().put("field", "comparison").put("candidates", org.json.JSONArray(COMPARISON_CHOICES)))
            return AssistantResult("needs_clarification", "想拿哪段时间来比较？可以跟上月同期比，也可以跟前三个月同期的平均水平比。")
        }
        if (THANKS.matches(intent)) return AssistantResult("ok", "不客气。")
        // 明细样本不能解释整段涨跌：给可点基准，点选后按完整期间核对。
        if (previous?.optString("referenceKind") == "list" && UNCLEAR_REASON.containsMatchIn(intent) &&
            !EXPLICIT_BASELINE.containsMatchIn(intent) && selection?.has("comparison") != true &&
            selection?.has("reason") != true) {
            val baselines = reasonBaselines(previous)
            if (baselines.isNotEmpty()) {
                onChoice(JSONObject().put("field", "reason")
                    .put("candidates", org.json.JSONArray(baselines.map { it.first })))
                return AssistantResult(
                    "needs_clarification",
                    "刚才列的是几笔明细，看不出整段涨跌。",
                )
            }
        }
        // optString 缺字段时返回空串，必须先排除，否则任何澄清选择都会被当成选了基准。
        selection?.optString("reason")?.takeIf { it.isNotBlank() }?.let { kind ->
            if (previous != null) return compareWholePeriod(kind, previous, question, onCard, onCarry, onChoice)
        }
        val explicitRead = rawQuestion == null || selection != null || wantsLedgerRead(intent, previous)
        if (!explicitRead && rawQuestion != null) return conversation(baseUrl, apiKey, model, rawQuestion)
        val redaction = AssistantRedaction()
        return try {
            val toolsUsed = AtomicInteger(0)
            val cards = linkedMapOf<String, JSONObject>()
            val failures = mutableListOf<QueryFailure>()
            var localAnswer = ""
            var detailAnswer: String? = null
            var modelCanAnswer = false
            var comparisonCard: JSONObject? = null
            var answerCarry: JSONObject? = null
            var answeredBudget = false
            // 预算结论要给多目标回答复用：逐月结果优先时也不能把预算缺口丢掉。
            var budgetText: String? = null
            var unsupportedTool = false
            var pendingChoice: JSONObject? = null
            var needsUserChoice = false
            // 内容类问题仍由本机回答；即使模型误用了统计工具，也不把统计当成商品或菜品明细。
            val suppressCards = isContentQuestion(question)
            val asksByMonth = MONTHLY_REQUEST.containsMatchIn(intent)
            val monthStarts = if (asksByMonth) MONTH_TO_DATE.findAll(intent).toList() else emptyList()
            if (asksByMonth && (monthStarts.size > 1 || AMBIGUOUS_MONTH_TO_DATE.containsMatchIn(intent)) &&
                !COMPARISON_REQUEST.containsMatchIn(intent)) {
                return AssistantResult("needs_clarification", "这次要从哪个月份开始逐月统计？")
            }
            val monthStart = monthStarts.singleOrNull()
            val monthlyRange = monthStart?.destructured?.let { (year, month) ->
                queryService.monthToDate(year.toIntOrNull(), month.toInt())
                    ?: return AssistantResult("invalid_filter", "起始月份不正确或晚于今天，请核对年份和月份。")
            // 没有「X月起到现在」时仍支持「这半年」「最近三个月」这类时长说法，否则逐月目标会丢给模型自由发挥。
            } ?: if (asksByMonth && !COMPARISON_REQUEST.containsMatchIn(intent)) monthlySpanRange(intent) else null
            val clearAccount = ALL_ACCOUNTS.matches(intent.trimEnd('。', '？', '?', '！', '!'))
            val followUp = clearAccount || isFollowUp(question)
            // 自带新主题或自带时间与统计谓词的完整问句都按新查询处理，旧分类、商户和金额门槛一律不带。
            val newTopic = followUp && !clearAccount && (introducesTopic(question) || isSelfContained(question))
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
            val monthlyDirection = if (monthlyRange != null && metric != "balance") {
                val expense = MONTHLY_EXPENSE.containsMatchIn(intent)
                val income = "收入" in intent
                when {
                    expense && !income -> "expense"
                    income && !expense -> "income"
                    else -> null
                }
            } else null
            val monthlyCategory = if (monthlyRange != null) {
                // 仅固定「每月 / 逐月 + 分类 + 统计指标」的明确单分类问法，避免把排除词当成分类。
                MONTHLY_CATEGORY.findAll(intent).toList().singleOrNull()?.groupValues?.get(1)
                    ?.takeIf { it in topicNames }
            } else null
            val queryPrevious = when {
                !followUp -> null
                metric == "balance" -> withoutDirection(
                    if (newTopic && namesTime(question)) null else if (newTopic) structuralOnly(previous) else previous,
                )
                newTopic && namesTime(question) -> null
                newTopic -> structuralOnly(previous)
                else -> previous
            }
            val querySelection = (if (metric == "balance") withoutDirection(selection) else selection)?.let {
                JSONObject(it.toString())
            } ?: JSONObject()
            // 「全部账户」是用户明确撤销一个筛选，不是换主题；也不能被模型重复的旧账户盖回。
            if (clearAccount) {
                val filters = querySelection.optJSONObject("filters") ?: JSONObject().also { querySelection.put("filters", it) }
                filters.put("account", "")
            }
            // 只有真正的省略追问才需要旧问句的语境；完整问题加语气词不必回放历史。
            val needsContext = followUp && !newTopic
            // 只用能确定的原问范围修复坏日期；不能把没有依据的重试区间当成原问区间。
            val originalRange = monthlyRange ?: naturalRecoveryRange(intent)
            val originalCategory = topicNames.singleOrNull { it in intent }
            val tools = AssistantTools.all(
                queryService, queryPrevious,
                onCard = { card -> if (!suppressCards) cards[card.getString("kind")] = card },
                selection = querySelection,
                onChoice = { choice ->
                    // 比较口径已经选定后再消歧账户/商户，不能把前一步选择丢掉而反复追问。
                    if (comparison != null) choice.put("comparison", comparison)
                    pendingChoice = choice
                    needsUserChoice = choice.optBoolean("needsConfirmation")
                    onChoice(choice)
                },
                // 纯明细问题不需要统计摘要，即使模型切换成统计工具，也不能发送金额。
                requiredMetric = if (suppressCards) "none" else metric,
                allowResult = { args, result ->
                    val status = result.getString("status")
                    val estimate = status == "needs_clarification" && result.optString("field") == "estimate"
                    if (status == "ok" || estimate) {
                        val invalid = failures.filter { it.status == "invalid_filter" }
                        val card = result.optJSONObject("card")
                        // 估算尚无金额卡，使用查询端解析的本机范围，在显示确认按钮前核对。
                        val actual = if (estimate) result.getJSONObject("estimateScope") else card!!.getJSONObject("detail")
                        // 无法确定原范围时保留错误；对比结果的基期也属于查询范围。
                        val withinScope = invalid.all { failure ->
                            failure.scope?.let { before ->
                                isWithinScope(actual, before) &&
                                    (!estimate || before.optString("unresolvedCategory").let { unresolved ->
                                        unresolved.isEmpty() || actual.optString("keyword") == unresolved
                                    }) &&
                                    (!estimate || result.optString("estimateTool") != "ledger_compare" ||
                                        result.optJSONObject("estimateBaseScope")?.let { isWithinScope(it, before) } == true) &&
                                    (estimate || comparison != null || COMPARISON_REQUEST.containsMatchIn(intent) ||
                                        comparisonDetails(card!!).all { isWithinScope(it, before) })
                            } == true
                        }
                        if (withinScope) failures.removeAll(invalid.toSet())
                        withinScope
                    } else {
                        val scope = if (status == "invalid_filter") {
                            queryService.recoveryScope(args, queryPrevious, querySelection, originalRange, originalCategory, intent)
                        } else null
                        failures += QueryFailure(status, result.optString("message"), scope)
                        true
                    }
                },
                onResult = { name, result, hasSummary ->
                    if (result.getString("status") == "ok") {
                        val card = result.getJSONObject("card")
                        // 与正文兜底使用同一次查询，不能借前一个工具的摘要回答本机专属结果。
                        if (comparisonCard == null || name == "ledger_compare") {
                            modelCanAnswer = hasSummary
                            answeredBudget = name == "ledger_budget"
                            // 下一问沿用本轮实际采用的结果，后续辅助查询不能覆盖比较卡的范围。
                            if (!suppressCards || name == "ledger_list") {
                                val carryMetric = card.optString("metric")
                                    .takeIf { card.optString("kind") == "compare" && it in setOf("amount", "count") } ?: metric
                                answerCarry = JSONObject(card.getJSONObject("detail").getJSONObject("carry").toString())
                                    .put("metric", carryMetric)
                            }
                        }
                        when (name) {
                            "ledger_list" -> if (comparisonCard == null) {
                                localAnswer = ledgerListAnswer(card)
                                detailAnswer = localAnswer
                            }
                            "ledger_budget" -> if (comparisonCard == null) {
                                localAnswer = budgetAnswer(card)
                                budgetText = localAnswer
                            }
                            "ledger_compare" -> {
                                comparisonCard = card
                                localAnswer = if (metric in setOf("none", "balance")) {
                                    "本机周期比较按收入或支出计算，不能作为${if (metric == "balance") "结余" else "本轮所需"}依据。"
                                } else if (card.optString("kind") == "report" && metric == "count") {
                                    "${card.getString("from")} 至 ${card.getString("through")}，本期共 ${card.getLong("count")} 笔；同期月均报告按金额计算，不能作为笔数对比。"
                                } else comparisonAnswer(card, question)
                            }
                            "ledger_summary", "ledger_breakdown", "ledger_trend" -> if (comparisonCard == null) {
                                localAnswer = statisticsAnswer(card, metric)
                            }
                        }
                    }
                },
            ).map { tool ->
                LoopTool(tool.declaration().name) { args ->
                        if (toolsUsed.incrementAndGet() > MAX_TOOL_CALLS) return@LoopTool mapOf("status" to "unavailable")
                        // 等待用户消歧或确认时，后续并行调用也不能放出金额或覆盖提议。
                        if (pendingChoice != null) return@LoopTool AssistantOutbound.toolPayload(
                            tool.name, "needs_clarification", null, needsConfirmation = needsUserChoice,
                        )
                        // 只还原交给本机查询的副本，ADK 历史仍保留模型返回的占位符。
                        val localArgs = redaction.restoreArguments(args)
                        if (localArgs == null) {
                            failures += QueryFailure("invalid_filter", "无法识别查询中的遮盖内容，请重新输入筛选条件")
                            return@LoopTool AssistantOutbound.toolPayload(tool.name, "invalid_filter", null)
                        }
                        val queryArgs = JSONObject(localArgs.toString()).apply {
                            // 只换账户时，工具仍可选择展示方式，但不能改动已确认的查询范围。
                            if (clearAccount && queryPrevious != null) {
                                keys().asSequence().toList().filterNot { it in QUERY_PRESENTATION_KEYS }.forEach(::remove)
                            }
                            if (metric == "balance") remove("direction")
                            if (tool.name == "ledger_trend" && monthlyRange != null) {
                                // 工具仍负责选分类等筛选；月份和结束日以原问为准，不能被 this_month 缩短。
                                TIME_KEYS.forEach(::remove)
                                put("from", monthlyRange.first.toString())
                                put("through", monthlyRange.second.toString())
                                put("groupBy", "month")
                                monthlyDirection?.let { put("direction", it) }
                                monthlyCategory?.let { put("category", it) }
                            }
                            // 用户明确说了口径、口径来自上一轮继承、或模型漏传/传了非法值时，
                            // 用本机判定的指标兜底；只有「本轮没指定、也没继承」时才信模型。
                            // 只有 baseline 且没有自定义基期才是金额月报；否则仍是普通对比，必须按本轮指标。
                            if (tool.name == "ledger_compare" && comparison != null) {
                                // 候选只确定周期与基准，原问题中的账户、分类等仍按正常工具参数解析。
                                listOf("from", "through", "days", "months", "baseFrom", "baseThrough", "baseline").forEach(::remove)
                                put("period", "this_month")
                                if (comparison == COMPARISON_CHOICES[1]) put("baseline", "recent_three_months")
                            }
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
                        return@LoopTool tool.run(queryArgs.keys().asSequence().associateWith { queryArgs.get(it) })
                }
            }
            val intentForMerchantHabit = MERCHANT_HABIT_QUESTION.containsMatchIn(intent)
            // 只有已查到可用于答复的统计时，才把固定的风格选项交给模型。
            val canUseStyle = LEDGER_QUESTION.containsMatchIn(question) || intentForMerchantHabit ||
                (needsContext && previous != null && namesTime(question))
            val instruction = AssistantPrompt.INSTRUCTION + if (intentForMerchantHabit) {
                "\n本轮用户询问常去商户，使用 ledger_breakdown 按 merchant 分组，正文末尾用 [[cards:breakdown]]。"
            } else ""
            val declarations = AssistantTools.declarations()
            val system = instruction +
                "\n本机今天：${queryService.currentDate()}。相对日期用工具周期参数，明确日期以用户原问为准。"
            val loop = AssistantLoop(
                transport, baseUrl, apiKey, model, tools, declarations, redaction, MAX_LLM_CALLS, metric,
                onDelta = onDelta, rawQuestion = rawQuestion, evidenceText = evidence,
                answerStyle = { if (canUseStyle) answerStyle() else "" },
                completionFeedback = {
                    // 用户问题里的子目标逐项核对：模型准备结束时仍缺项，只补一次具体反馈，工具仍由模型自己选。
                    val goals = buildList {
                        if (monthlyRange != null) add("逐月金额" to { cards["trend"] != null })
                        if ("预算" in question || "限额" in question) add("预算限额" to { answeredBudget })
                        if (COMPARISON_REQUEST.containsMatchIn(question)) {
                            add("两期对比" to { cards["compare"] != null || comparisonCard != null })
                        }
                        if (RANKING_REQUEST.containsMatchIn(question)) add("分类或商户排行" to { cards["breakdown"] != null })
                    }
                    val missing = goals.filter { !it.second() }.map { it.first }
                    if (missing.isNotEmpty() && failures.none { it.status == "invalid_filter" } &&
                        (toolsUsed.get() in 1 until MAX_TOOL_CALLS || rawQuestion != null && toolsUsed.get() == 0)) {
                        "这次还缺：${missing.joinToString("、")}。请分别用合适的工具查完再回答，不能用已查到的结果代替；确实查不到时说明原因。" +
                            if (failures.isNotEmpty()) "不支持的范围可以说明，但不能代替缺的项。" else ""
                    } else null
                },
            )
            val prompt = replay(history, if (rawQuestion == null) question else "", needsContext, redaction, historySummary) +
                if (comparison != null) "\n本轮已选比较口径：$comparison；使用 ledger_compare，保留原问题已指定的筛选。"
                else if (monthlyRange != null) "\n本轮要求逐月查询，请使用 ledger_trend 并保留原问题中的筛选条件。"
                else ""
            val outcome = withTimeout(TIMEOUT_MS) { loop.run(system, prompt) }
            onTrace(outcome.tools)
                if (unsupportedTool || outcome.unsupportedTool) return writeRefusal()
                val error = outcome.error
                if (needsUserChoice && pendingChoice != null) {
                    if (failures.any { it.status !in setOf("needs_clarification", "invalid_filter") }) {
                        val failure = failures.first { it.status !in setOf("needs_clarification", "invalid_filter") }
                        pendingChoice = null
                        return AssistantResult(status = failure.status, explanation = "确认前查询未能完成，未进行估算；请重新提问。")
                    }
                    // 固定分类/日期等错误已作有限修正，但仍未确认估算时必须保留用户选择。
                    return AssistantResult("needs_clarification", pendingChoice?.optString("message").orEmpty())
                }
                // 逐月场景由下方按原问范围回答或兜底补齐，模型侧的范围失败不抢先终止；只有必须让用户消歧的提议才优先返回。
                val monthlyFallback = monthlyRange != null
                val failure = failures.firstOrNull { it.status == "needs_clarification" }
                    ?: failures.firstOrNull { !monthlyFallback }
                if (failure != null) return AssistantResult(status = failure.status, explanation = failure.message)
                if (error != null) {
                    cards.values.toList().takeLast(MAX_CARDS).forEach(onCard)
                    return AssistantResult("failed", error = error, detail = "EventError")
                }
                // 逐月正文与证据采用同一查询结果，不能因模型漏列月份或卡片标记而丢失。
                // 多目标（逐月 + 预算对比）以逐月为准，缺口在正文里说明，不因问句含比较词就丢掉逐月结果。
                if (monthlyRange != null && !suppressCards && comparison == null &&
                    !ADVICE_REQUEST.containsMatchIn(question) &&
                    !REASON_QUESTION.containsMatchIn(question)) {
                    val trend = cards["trend"] ?: run {
                        // 模型偶尔漏掉逐月工具；逐月是本机可核实的固定能力，由应用按原问范围补齐，避免同一问法时好时坏。
                        val args = JSONObject().put("from", monthlyRange.first.toString())
                            .put("through", monthlyRange.second.toString()).put("groupBy", "month")
                        monthlyDirection?.let { args.put("direction", it) }
                        monthlyCategory?.let { args.put("category", it) }
                        val fallback = queryService.execute("ledger_trend", args)
                        // 本机确实没有匹配账单时如实说明，不笼统要求重试。
                        if (fallback.optString("status") == "no_match") {
                            return AssistantResult(
                                "no_match",
                                fallback.optString("message").ifBlank { "这段时间没有符合条件的账单" },
                            )
                        }
                        fallback.takeIf { it.optString("status") == "ok" }?.optJSONObject("card")
                    } ?: return if (toolsUsed.get() > MAX_TOOL_CALLS) {
                        AssistantResult("failed", error = "查询步骤太多，换个更具体的问法试试")
                    } else AssistantResult("needs_clarification", "这次没能核实各月金额，请重试逐月查询。")
                    onCard(trend)
                    val carry = trend.getJSONObject("detail").getJSONObject("carry")
                    onCarry(JSONObject(carry.toString()).put("metric", metric))
                    // 逐月数据与预算结论一起回答，不能只报其中一项。
                    val asksBudget = "预算" in question || "限额" in question
                    val gap = if (!asksBudget) null else
                        failures.firstOrNull { it.status == "unsupported" }?.message
                            // 预算已查过就沿用本机结论（含「尚未设置限额」）；没查才提示缺口。
                            ?: budgetText
                            ?: "这次没有查到可核实的预算限额，暂不能做预算对比。"
                    return AssistantResult("ok", monthlyAnswer(trend, metric, monthlyRange.second) +
                        if (gap != null) "\n$gap。" else "")
                }
                val budgetComparison = answeredBudget && ("预算" in question || "限额" in question)
                if (comparisonCard == null && (comparison != null ||
                    (!budgetComparison && COMPARISON_REQUEST.containsMatchIn(question)))) {
                    return AssistantResult("needs_clarification", "这次没查到两段时间的结果，暂时比不了。")
                }
                val text = outcome.text.trim()
                val explanation = redaction.restore(CARD_MARKER.replace(text, "")).trim()
                if (localAnswer.isNotBlank()) {
                    if (suppressCards) {
                        if (detailAnswer != null) answerCarry?.let(onCarry)
                        return AssistantResult("ok", detailAnswer ?: "请按商户或分类重新询问账单明细。")
                    }
                    val evidence = comparisonCard
                    // 原因和个性化建议有单独的本机处理路径，不能用自由正文绕过。
                    val useModelAnswer = modelCanAnswer && explanation.isNotBlank() &&
                        !REASON_QUESTION.containsMatchIn(question) && !ADVICE_REQUEST.containsMatchIn(question) &&
                        !(metric == "count" && evidence?.optString("kind") == "report")
                    if (useModelAnswer && WRITE_SUCCESS.containsMatchIn(explanation)) return writeRefusal()
                    if (evidence != null) {
                        onCard(evidence)
                        if (metric !in setOf("none", "balance") && !(metric == "count" && evidence.optString("kind") == "report")) {
                            offerAdvice(evidence, onChoice)
                        }
                    } else {
                        val marker = text.lineSequence().lastOrNull()?.trim().orEmpty()
                        val selected = CARD_MARKER.matchEntire(marker)?.groupValues?.get(1)?.split(',')?.map(String::trim).orEmpty()
                        // 用户明确要排行时，后续的「第一类」必须有实际展示过的排序依据。
                        val selectedCards = if (RANKING_REQUEST.containsMatchIn(intent) && cards["breakdown"] != null) {
                            listOf(cards.getValue("breakdown"))
                        } else if ("none" in selected) emptyList() else selected.distinct().mapNotNull(cards::get).take(MAX_CARDS)
                        selectedCards.forEach(onCard)
                        if (intentForMerchantHabit) {
                            selectedCards.firstOrNull { it.optString("groupBy") == "merchant" }?.let { card ->
                                val rows = card.optJSONArray("rows") ?: return@let
                                val detail = card.optJSONObject("detail") ?: return@let
                                // 提议依据沿用用户实际看到的日期和筛选，不能借其他账单凑到访日。
                                onMerchantGroups((0 until rows.length()).mapNotNull { i ->
                                    rows.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() && it !in GENERIC_MERCHANTS }
                                }, detail)
                            }
                        }
                    }
                    val answer = if (useModelAnswer && !MODEL_MOTIVE_OR_ADVICE.containsMatchIn(explanation)) {
                        explanation
                    } else localAnswer
                    answerCarry?.let(onCarry)
                    return AssistantResult(status = "ok", explanation = answer)
                }
                if (toolsUsed.get() > MAX_TOOL_CALLS) return AssistantResult(status = "failed", error = "查询步骤太多，换个更具体的问法试试")
                if (suppressCards && toolsUsed.get() > 0) return AssistantResult(status = "ok", explanation = "请按商户或分类重新询问账单明细。")
                // 模型没有写权限。即使没有发起工具调用，也不能展示它声称完成了修改的文字。
                if (WRITE_SUCCESS.containsMatchIn(explanation)) return writeRefusal()
                if (explanation.isBlank()) return AssistantResult(status = "failed", error = "模型没有给出文字回答，请重试")
                // 没有成功的本机查询就没有可核实事实；未知措辞也不借模型正文绕过建议同意。
                if (ADVICE_REQUEST.containsMatchIn(question)) {
                    return AssistantResult("needs_clarification", "你想先看看哪一类开销？可以从最近一个月的账单聊起。")
                }
                if (LEDGER_QUESTION.containsMatchIn(question)) {
                    return AssistantResult("needs_clarification", "这次没查到结果。你想看哪段时间、哪一类账单？")
                }
                AssistantResult("ok", CAPABILITY_ANSWER)
        } finally {
            redaction.close()
        }
    }

    /** 闲聊不注册查账工具，也不把账本卡片或上轮数值加进上下文。 */
    private suspend fun conversation(baseUrl: String, key: String, model: String, text: String): AssistantResult =
        AssistantRedaction().use { redaction ->
            val loop = AssistantLoop(transport, baseUrl, key, model, emptyList(), emptyList(), redaction, 1, "none", rawQuestion = text)
            val reply = withTimeout(TIMEOUT_MS) { loop.run(
                "你叫${AssistantPrompt.NAME}，是花有谱的记账搭子。用日常中文回应对方刚提到的事情。比如用户说搬家开销有点乱，可以接「搬家时零碎开销容易混在一起，想先理哪一块？」这只是口吻示例。" +
                    "对方在倾诉时可以只接一句，不必总用问题收尾。别替对方判断心情、评价消费或硬转到查账。" +
                    "这轮没有读账，只根据对方主动说出的情况接话，不声称看过账单、查到金额或完成操作。", "",
            ) }
            when {
                reply.error != null -> AssistantResult("failed", error = reply.error)
                reply.unsupportedTool || reply.text.isBlank() || WRITE_SUCCESS.containsMatchIn(reply.text) ||
                    LEDGER_CLAIM.containsMatchIn(reply.text) -> AssistantResult("ok", "可以一起梳理。你想先聊聊最近的情况，还是看看哪段时间的开销？")
                else -> AssistantResult("ok", reply.text.trim())
            }
        }

    private fun wantsLedgerRead(text: String, previous: JSONObject?): Boolean {
        if (isFollowUp(text) && previous != null && !SOCIAL_TURN.containsMatchIn(text) &&
            (namesTime(text) || LEDGER_QUESTION.containsMatchIn(text) || CASH_SUBJECT.containsMatchIn(text) ||
                text.startsWith("刚才") || text.startsWith("上一"))) return true
        val ledgerSubject = LEDGER_QUESTION.containsMatchIn(text) || CASH_SUBJECT.containsMatchIn(text)
        return READ_INTENT.containsMatchIn(text) || isContentQuestion(text) && CONTENT_QUERY.containsMatchIn(text) ||
            ledgerSubject && (QUERY_VERB.containsMatchIn(text) || METRIC_QUERY.containsMatchIn(text) ||
            namesTime(text) && !SOCIAL_TURN.containsMatchIn(text))
    }

    private data class QueryFailure(val status: String, val message: String, val scope: JSONObject? = null)

    /** 「这半年」「最近三个月」「今年」这类没有起始月份的逐月说法；返回月初到今天，识别不了就返回 null。 */
    private fun monthlySpanRange(question: String): Pair<LocalDate, LocalDate>? {
        val end = queryService.currentDate()
        val months = when {
            Regex("(?:这|近|最近|过去)\\s*半\\s*年").containsMatchIn(question) -> 6
            Regex("今\\s*年|本年度").containsMatchIn(question) -> end.monthValue
            else -> Regex("(?:这|近|最近|过去)\\s*(\\d{1,2}|[一二三四五六七八九十]{1,3})\\s*个?\\s*月")
                .find(question)?.groupValues?.get(1)?.let(::chineseNumber)
        } ?: return null
        if (months !in 1..36) return null
        return end.minusMonths((months - 1).toLong()).withDayOfMonth(1) to end
    }

    /** 只覆盖逐月说法里常见的 1 到 36，其余保持原行为。 */
    private fun chineseNumber(text: String): Int? = text.toIntOrNull() ?: run {
        val digits = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
            '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        when {
            text == "十" -> 10
            text.startsWith("十") -> 10 + (digits[text.getOrNull(1)] ?: return null)
            text.endsWith("十") -> (digits[text.first()] ?: return null) * 10
            '十' in text -> {
                val parts = text.split('十')
                (digits[parts[0].firstOrNull()] ?: 1) * 10 + (digits[parts.getOrNull(1)?.firstOrNull()] ?: 0)
            }
            text.length == 1 -> digits[text[0]]
            else -> null
        }
    }

    private fun naturalRecoveryRange(question: String): Pair<LocalDate, LocalDate>? {
        val (word, period) = RECOVERY_PERIODS.entries.firstOrNull { question.startsWith(it.key) } ?: return null
        if (namesTime(question.removePrefix(word)) || COMPARISON_REQUEST.containsMatchIn(question)) return null
        return queryService.resolvePeriod(JSONObject().put("period", period))
    }

    private fun comparisonDetails(card: JSONObject): List<JSONObject> {
        card.optJSONObject("baseDetail")?.let { return listOf(it) }
        val periods = card.optJSONArray("basePeriods") ?: return emptyList()
        return (0 until periods.length()).map { periods.getJSONObject(it).getJSONObject("detail") }
    }

    /** 使用本机实际筛选；每项都须保留或收窄，不能以其他条件变严抵消某项被删除。 */
    private fun isWithinScope(actual: JSONObject, before: JSONObject): Boolean {
        // 日期已被解析为 ISO 日期，字典顺序与日期顺序一致。
        if (actual.getString("from") < before.getString("from") ||
            actual.getString("through") > before.getString("through")) return false
        if (actual.getString("state") != before.getString("state")) return false
        for (key in listOf("direction", "merchant", "keyword", "accountUid", "reimbursement", "refund")) {
            if (!before.isNull(key) && before.getString(key).isNotEmpty() && actual.optString(key) != before.getString(key)) return false
        }
        if (!before.isNull("category")) {
            val category = before.getString("category")
            val candidate = actual.optString("category")
            if (candidate != category && !candidate.startsWith("$category/")) return false
        }
        if (!before.isNull("amountMin") && (actual.isNull("amountMin") || actual.getLong("amountMin") < before.getLong("amountMin"))) return false
        if (!before.isNull("amountMax") && (actual.isNull("amountMax") || actual.getLong("amountMax") > before.getLong("amountMax"))) return false
        fun values(scope: JSONObject, key: String) = scope.getJSONArray(key).let { array ->
            (0 until array.length()).map(array::getString).toSet()
        }
        return values(actual, "tags").containsAll(values(before, "tags")) &&
            values(actual, "exclude").containsAll(values(before, "exclude"))
    }

    /** 「为什么多了」的候选基准：只在能算准时给出，标签直接说清跟哪段比。 */
    private fun reasonBaselines(previous: JSONObject): List<Pair<String, String>> {
        val from = runCatching { LocalDate.parse(previous.optString("from")) }.getOrNull() ?: return emptyList()
        val through = runCatching { LocalDate.parse(previous.optString("through")) }.getOrNull() ?: return emptyList()
        if (through < from) return emptyList()
        val today = queryService.currentDate()
        return buildList {
            // 月均报告只适用于「本月至今」，其他范围不给这个选项，免得点了才报错。
            if (from == today.withDayOfMonth(1) && through == today) {
                add("跟前三个月同期月均比" to REASON_THREE_MONTHS)
            }
            add((if (isWholeMonth(from, through)) "跟上一个月比" else "跟上个同样长的时段比") to REASON_PREVIOUS)
        }
    }

    private fun isWholeMonth(from: LocalDate, through: LocalDate): Boolean =
        from.dayOfMonth == 1 && through == from.withDayOfMonth(from.lengthOfMonth())

    /** 上一期：整月取上一个完整月，其余取紧邻的等长区间。 */
    private fun precedingPeriod(from: LocalDate, through: LocalDate): Pair<LocalDate, LocalDate> =
        if (isWholeMonth(from, through)) {
            from.minusMonths(1) to from.minusDays(1)
        } else {
            from.minusDays(java.time.temporal.ChronoUnit.DAYS.between(from, through) + 1) to from.minusDays(1)
        }

    /** 用户点选基准后，按上一轮已确认的完整范围重算，不沿用刚才那几笔明细样本。 */
    private fun compareWholePeriod(
        kind: String,
        previous: JSONObject,
        question: String,
        onCard: (JSONObject) -> Unit,
        onCarry: (JSONObject) -> Unit,
        onChoice: (JSONObject) -> Unit,
    ): AssistantResult {
        val from = runCatching { LocalDate.parse(previous.optString("from")) }.getOrNull()
            ?: return AssistantResult("needs_clarification", "上一轮的统计范围不清楚，请重新说一次想比较的时段。")
        val through = runCatching { LocalDate.parse(previous.optString("through")) }.getOrNull()
            ?: return AssistantResult("needs_clarification", "上一轮的统计范围不清楚，请重新说一次想比较的时段。")
        val metric = if (previous.optString("metric") == "count") "count" else "amount"
        val args = JSONObject(previous.toString()).apply {
            // 只保留用户确认过的筛选；排序、条数和旧基期不能带进这次对比。
            listOf("reset", "baseline", "baseFrom", "baseThrough", "sort", "limit", "referenceKind").forEach(::remove)
            put("from", from.toString()).put("through", through.toString()).put("metric", metric)
            if (kind == REASON_THREE_MONTHS) {
                put("baseline", "recent_three_months")
            } else {
                precedingPeriod(from, through).let {
                    put("baseFrom", it.first.toString()).put("baseThrough", it.second.toString())
                }
            }
        }
        val result = queryService.execute("ledger_compare", args)
        val status = result.optString("status")
        if (status != "ok") {
            if (status == "needs_clarification") onChoice(result)
            return AssistantResult(status, result.optString("message").ifBlank { "这段时间没有可比较的账单。" })
        }
        val card = result.getJSONObject("card")
        onCarry(JSONObject(card.getJSONObject("detail").getJSONObject("carry").toString()).put("metric", metric))
        onCard(card)
        offerAdvice(card, onChoice)
        return AssistantResult("ok", comparisonAnswer(card, question) + changeComposition(card))
    }

    /** 差额来自「多记了几次」还是「每次更贵」：两个数都取自同一张对比卡。 */
    private fun changeComposition(card: JSONObject): String {
        if (card.optString("metric") == "count") return ""
        val currentCount = card.optInt("currentCount")
        val baseCount = card.optInt("baseCount")
        val current = card.optLong("current")
        val base = card.optLong("base")
        if (currentCount <= 0 || baseCount <= 0 || base <= 0) return ""
        val currentAverage = current / currentCount
        val baseAverage = base / baseCount
        val countText = if (currentCount == baseCount) "笔数没变，还是 $currentCount 笔"
            else "笔数从 $baseCount 笔变成 $currentCount 笔"
        val averageText = if (currentAverage == baseAverage) "平均每笔一样，都是 ${centsToText(currentAverage)} 元"
            else "平均每笔从 ${centsToText(baseAverage)} 元变成 ${centsToText(currentAverage)} 元"
        return "$countText，$averageText。"
    }

    /** 退款按哪种时间算：数字只在本机，措辞要把口径说清。 */
    private fun refundAnswer(summary: JSONObject, kind: String): String {
        val range = spokenRange(summary.getString("from"), summary.getString("through"))
        return if (kind == REFUND_CHOICES[0]) {
            val count = summary.getInt("recordedCount")
            if (count == 0) "$range 没有新记录的退款。"
            else "$range 新记录了 $count 次退款，共 ${centsToText(summary.getLong("recordedCents"))} 元。"
        } else {
            val count = summary.getInt("consumedCount")
            if (count == 0) "$range 消费的账单还没有退款记录。"
            else "$range 消费的账单里，$count 笔有退款，累计退了 ${centsToText(summary.getLong("consumedCents"))} 元。"
        }
    }

    /** 待回款只算有申请依据的部分；只标记需报销的支出单列，不能并进金额。 */
    private fun reimbursementAnswer(summary: JSONObject): String {
        val claimCount = summary.getInt("claimCount")
        val head = if (claimCount == 0) {
            "还没有已提交的报销申请。"
        } else {
            val claim = centsToText(summary.getLong("claimCents"))
            val received = centsToText(summary.getLong("receivedCents"))
            val outstanding = centsToText(summary.getLong("outstandingCents"))
            "已提交的报销里，申请 $claim 元，已回 $received 元，还有 $outstanding 元没回款。"
        }
        val marked = summary.getInt("markedOnlyCount")
        return head + if (marked == 0) "" else "另有 $marked 笔只标了需报销、还没提交申请，进度未知。"
    }

    private fun compareLastQueryThisMonth(
        question: String,
        previous: JSONObject?,
        selection: JSONObject?,
        onCard: (JSONObject) -> Unit,
        onCarry: (JSONObject) -> Unit,
        onChoice: (JSONObject) -> Unit,
    ): AssistantResult {
        if (previous == null || previous.optString("queryKind") == "budget") {
            return AssistantResult("needs_clarification", "你想比较这个月哪一类账单？可以告诉我分类或账户。")
        }
        val inheritedMetric = previous.optString("metric")
        if (inheritedMetric in setOf("none", "balance")) {
            return AssistantResult("needs_clarification", "你想比较金额还是笔数？请注明是收入还是支出。")
        }
        val metric = if (inheritedMetric == "count") "count" else "amount"
        val args = JSONObject().put("period", "this_month").put("metric", metric)
        val result = queryService.execute("ledger_compare", args, previous, selection)
        val status = result.getString("status")
        if (status != "ok") {
            if (status == "needs_clarification") onChoice(result)
            return AssistantResult(status, result.optString("message"))
        }
        val card = result.getJSONObject("card")
        onCarry(JSONObject(card.getJSONObject("detail").getJSONObject("carry").toString()).put("metric", metric))
        onCard(card)
        offerAdvice(card, onChoice)
        return AssistantResult("ok", comparisonAnswer(card, question))
    }

    /** 统计正文只排版本机结果，不拼接模型补写的金额、原因或建议。 */
    private fun statisticsAnswer(card: JSONObject, metric: String): String {
        val range = spokenRange(card.getString("from"), card.getString("through"))
        val direction = card.getJSONObject("detail").optString("direction")
        fun amount(value: Long) = "${centsToText(value)} 元"
        fun item(name: String, value: Long, count: Long): String = when (metric) {
            "count" -> "$name $count 笔"
            "both" -> "$name${amount(value)}，$count 笔"
            "none" -> "${name}已核对"
            else -> "$name${amount(value)}"
        }
        val fact = when (card.getString("kind")) {
            "summary" -> {
                val totals = card.getJSONObject("totals")
                if (metric == "balance") "结余${amount(totals.getLong("balance"))}" else buildList {
                    if (direction != "EXPENSE") add(item("收入", totals.getLong("income"), totals.getLong("incomeCount")))
                    if (direction != "INCOME") add(item("支出", totals.getLong("expense"), totals.getLong("expenseCount")))
                }.joinToString("；")
            }
            "breakdown" -> if (metric == "balance") "分类排行不能表示结余，请改查收支汇总" else card.getJSONArray("rows").let { rows ->
                (0 until rows.length()).joinToString("；") { i ->
                    val row = rows.getJSONObject(i)
                    item(row.getString("name"), row.getLong("amount"), row.getLong("count"))
                }
            }
            "trend" -> card.getJSONArray("series").let { rows ->
                (0 until rows.length()).joinToString("；") { i ->
                    val row = rows.getJSONObject(i)
                    if (metric == "balance") "${row.getString("label")}结余${amount(row.getLong("income") - row.getLong("expense"))}"
                    else buildList {
                        if (direction != "EXPENSE") add(item("${row.getString("label")}收入", row.getLong("income"), row.getLong("incomeCount")))
                        if (direction != "INCOME") add(item("${row.getString("label")}支出", row.getLong("expense"), row.getLong("expenseCount")))
                    }.joinToString("，")
                }
            }
            else -> "已核对本机账单"
        }
        val scope = accountAndCategory(card)?.let { "，看的是$it" }.orEmpty()
        return "$fact。$range$scope。"
    }

    private fun monthlyAnswer(card: JSONObject, metric: String, today: LocalDate): String {
        val end = LocalDate.parse(card.getString("through"))
        val unfinished = if (end == today && today.dayOfMonth < today.lengthOfMonth()) {
            "本月尚未结束，仅统计到今天。"
        } else ""
        val answer = statisticsAnswer(card, metric)
        return "$answer${unfinished}金额为 0 且无账单的月份，表示本机无符合条件的账单；未记入账本的收支无法核实。"
    }

    private fun accountAndCategory(card: JSONObject): String? {
        val carry = card.optJSONObject("detail")?.optJSONObject("carry") ?: return null
        val account = carry.optString("account").takeIf(String::isNotBlank)
        val category = carry.optString("category").substringAfterLast('/').takeIf(String::isNotBlank)
        return listOfNotNull(account, category).joinToString("里的").takeIf(String::isNotBlank)
    }

    /** 正文先说差额，完整日期由比较卡和账单明细保留。 */
    private fun comparisonAnswer(card: JSONObject, question: String): String {
        val count = card.optString("metric") == "count"
        val income = card.optString("direction") == "INCOME"
        val subject = if (income) "收入" else "支出"
        fun value(key: String) = if (count) "${card.getLong(key)} 笔" else "${centsToText(card.getLong(key))} 元"
        val currentRange = spokenRange(card.getString("from"), card.getString("through"))
        val scope = accountAndCategory(card)?.let { "${it}这部分" }.orEmpty()
        val current = when {
            count -> "$currentRange，${scope}有 ${value("current")}${subject}账单"
            income -> "$currentRange，${scope}进账 ${value("current")}"
            else -> "$currentRange，${scope}花了 ${value("current")}"
        }
        if (!card.has("base")) return "$current。之前的账单还不够，暂时比不了。"

        val baseRange = if (card.optString("kind") == "report") "前三个月同期平均"
            else spokenRange(card.getString("baseFrom"), card.getString("baseThrough"))
        val delta = card.getLong("delta")
        val ratio = if (card.isNull("ratio")) 0.0 else card.optDouble("ratio")
        val difference = when {
            count && delta == 0L -> "两段时间的${subject}笔数一样"
            count -> "${subject}${if (delta > 0) "多" else "少"}了 ${kotlin.math.abs(delta)} 笔"
            // 月均差额可能不到一分钱，取整后也不能说成持平。
            delta == 0L && kotlin.math.abs(ratio) > 0.005 ->
                "${if (ratio > 0) "多" else "少"}${if (income) "进账" else "花"}了不到 0.01 元"
            delta == 0L -> "两段时间的${subject}金额一样"
            else -> "${if (delta > 0) "多" else "少"}${if (income) "进账" else "花"}了 ${centsToText(kotlin.math.abs(delta))} 元"
        }
        val answer = "$difference。$current，${baseRange}是 ${value("base")}。"
        return if (REASON_QUESTION.containsMatchIn(question)) "${answer}光凭账单看不出为什么。" else answer
    }

    private fun spokenRange(from: String, through: String): String {
        val start = LocalDate.parse(from)
        val end = LocalDate.parse(through)
        fun day(date: LocalDate) = "${date.monthValue}月${date.dayOfMonth}日"
        if (start == end) return "${start.year}年${day(start)}"
        if (start.year != end.year) return "${start.year}年${day(start)}到${end.year}年${day(end)}"
        if (start.month == end.month && start.dayOfMonth == 1 && end.dayOfMonth == end.lengthOfMonth()) {
            return "${start.year}年${start.monthValue}月"
        }
        return "${start.year}年${day(start)}到${day(end)}"
    }

    private fun offerAdvice(card: JSONObject, onChoice: (JSONObject) -> Unit) {
        if (card.optString("direction") == "INCOME" || card.optString("metric") == "count" ||
            !card.has("base") || card.optLong("delta") <= 0) return
        // 提议连同本轮证据保存，只能由本会话最后一轮的明确选择激活。
        onChoice(JSONObject().put("field", "advice").put("candidates", org.json.JSONArray(ADVICE_CHOICES))
            .put("evidence", JSONObject(card.toString())))
    }

    private fun adviceAnswer(card: JSONObject, accepted: Boolean): String {
        if (!accepted) return "好，那就先看到这儿。"
        val category = card.optJSONArray("rows")?.optJSONObject(0)?.optString("name")?.takeIf(String::isNotBlank)
        val increase = centsToText(card.getLong("delta"))
        val where = category?.let { "「$it」的开销涨得最多，可以从这类账单看起。" }.orEmpty()
        return "${where}多花的这 $increase 元，先看看有没有哪几笔是一次性的。要是下个月还会花，再想想要不要调整。"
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
    private fun centsToText(cents: Long): String {
        val signed = if (cents < 0) "−" else ""
        val absolute = kotlin.math.abs(cents)
        return "$signed%d.%02d".format(absolute / 100, absolute % 100)
    }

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
        summary: String? = null,
    ): String {
        // 历史已按预算裁剪；更早的轮次只以要点形式出现。
        if ((history.isEmpty() && summary == null) || !followUp) return redaction.mask(question)
        val recent = history
        return buildString {
            if (summary != null) appendLine("更早对话要点：${redaction.mask(redaction.maskHistory(summary))}")
            if (recent.isNotEmpty()) appendLine("最近对话（仅供理解追问，不包含任何金额数据）：")
            for ((q, status) in recent) appendLine("- 用户：${redaction.mask(redaction.maskHistory(q))}（结果：$status）")
            appendLine()
            if (question.isNotEmpty()) append("本轮问题：${redaction.mask(question)}")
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
        val custom = categoryNames().flatMap { listOf(it, it.substringAfterLast('/')) }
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

    internal fun mayResolveReference(question: String): Boolean {
        val text = question.trim()
        return !THANKS.matches(text) && !SOCIAL_TURN.containsMatchIn(text) && !TEXT_TASK.containsMatchIn(text) &&
            !CAPABILITY_QUESTION.matches(text.trimEnd('？', '?', '。', '！', '!')) &&
            !requestsWrite(text, STATUS_POLITE_SUFFIX.replace(text, "").trimEnd())
    }

    private companion object {
        private fun requestsWrite(text: String, statusText: String): Boolean =
            WRITE_REQUEST.containsMatchIn(text) && !READ_STATUS_REQUEST.containsMatchIn(statusText) &&
                !HYPOTHETICAL_REQUEST.containsMatchIn(text)

        private val UNCLEAR_REASON = Regex("(?:为什么|为啥|怎么会).{0,6}(?:多了|少了|涨了|降了|变多|变少)")
        private val THANKS = Regex("(?:谢谢(?:你|啦|了)?|多谢|感谢(?:你)?|辛苦了)[。！!～~]*")
        private val READ_INTENT = Regex("查[账帐]|明细|流水|排行|走势|几笔|报销进度|是否到账|常去.{0,5}(?:商户|店)|花得?最多|花(?:了|费)?多少|还剩多少|花在(?:哪|哪里)|(?:哪类|哪一类|哪家店).{0,8}(?:多|贵|高)")
        private val CASH_SUBJECT = Regex("花费|花销|开销|开支|花钱|花得|花的|账本|账户|商户|消费|餐饮|咖啡|打车|外卖")
        private val QUERY_VERB = Regex("查一下|查查|帮我(?:查|看|核对)|看一下|看看|核对|分析|梳理")
        private val METRIC_QUERY = Regex("多少|最多|最大|合计|差额|哪家|哪类|哪些|上升|下降|对比|比上|省了|剩下")
        private val CONTENT_QUERY = Regex("什么|哪些|哪家|几次|是不是")
        private val SOCIAL_TURN = Regex("感觉|担心|焦虑|压力|想聊|有点乱|心情|辛苦|搬家")
        val LEDGER_CLAIM = Regex("(?:你的账本显示|根据你的账单|查到你|已查到|你[^。！？\\n]{0,16}(?:花了|支出|收入|余额|用了)[^。！？\\n]{0,6}[0-9])")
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
        val COMPARISON_REQUEST = Regex("对比|比较|比上|比\\s*\\d+月|(?:多|少)花.*(?:上月|上个月)|(?:支出|收入).*(?:多了多少|少了多少)")
        // 排行类问法；只覆盖明确的分组诉求，避免把「分类」二字本身当成排行。
        val RANKING_REQUEST = Regex("哪类|哪一类|哪些商户|排行|排名|花在|主要花|占比")
        const val CAPABILITY_ANSWER = "我可以帮你查账。比如，你想看看这个月在吃饭或打车上花了多少吗？"
        val CAPABILITY_QUESTION = Regex("(?:那(?:么)?[，, ]*)?(?:你(?:都|还)?[能会]做(?:什么|啥)|你(?:有什么|有哪些)功能|你是谁|你叫什么(?:名字)?)[呢嘛吗]?")
        // shortcut: 只识别明确的文字处理请求，避免把商户名里的「翻译」当成指令。
        val TEXT_TASK = Regex(
            "^(?:(?:请|帮我|替我|麻烦你|能否|可以)\\s*)*(?:翻译|翻成|改写|润色)" +
                "|[」』”’\"]\\s*(?:翻译|翻成|译成|改写|润色)" +
                "|(?:这句话|这句|这段话|这个问题)?\\s*(?:是什么意思|什么意思|怎么理解|如何理解)[？?。！!]*$" +
                "|^(?:(?:请|帮我)\\s*)?(?:把|将).+(?:翻译成|翻成|译成)(?:英文|英语|中文|日语|韩语|法语|德语|俄语|西班牙语)",
        )
        val MERCHANT_HABIT_QUESTION = Regex("(?:最?常去|最?常消费(?:的)?|最常光顾)(?:的|哪(?:些|几)?家?)?(?:商户|商家|店)")
        val LEDGER_QUESTION = Regex("花了多少|花得多|花多|支出|收入|金额|笔数|几笔|结余|查账|账单|预算|报销|退款|走势|排行|合计|余额")
        // shortcut: 只拦明显的归因或劝告；需要保证不输出任何推测时，应改用本机正文。
        val MODEL_MOTIVE_OR_ADVICE = Regex("因为|由于|归因于|冲动消费|情绪性消费|建议|不妨|最好|应该|应当|别再|可以考虑")
        val ADVICE_REQUEST = Regex("建议|怎么省|如何省|该不该|怎么办")
        val REASON_QUESTION = Regex("为什么|为啥|什么原因|怎么会|是不是因为|是因为")
        val MONTH_CHANGE_REASON = Regex("(?:为什么|为啥|怎么会)\\s*(?:这个月|本月)\\s*(?:多|少)了[吗呢嘛]?[？?。！!]*")
        val COMPARISON_CHOICES = listOf("本月至今与上月同期", "本月至今与前三个月同期月均")
        // 「为什么多了」的两种基准；值只在本机使用，不进入出站内容。
        const val REASON_PREVIOUS = "previous"
        const val REASON_THREE_MONTHS = "three_months"
        // 退款两种口径与常见周期说法；两者都只在本机解析，不交给模型。
        val REFUND_CHOICES = listOf("这段时间新记的退款", "这段时间消费后来退的")
        private val REFUND_PERIODS = linkedMapOf(
            "今天" to "today", "昨天" to "yesterday", "这周" to "this_week", "本周" to "this_week",
            "上周" to "last_week", "这个月" to "this_month", "本月" to "this_month", "上个月" to "last_month",
            "上月" to "last_month", "这季度" to "this_quarter", "本季度" to "this_quarter",
            "上季度" to "last_quarter", "今年" to "this_year", "去年" to "last_year",
        )
        private val REIMBURSEMENT_OUTSTANDING = Regex(
            "(?:报销|回款).{0,8}(?:没报|未报|没到账|未到账|没下来|待回款|还差)" +
                "|(?:还有|还剩|剩下).{0,6}(?:多少|几笔).{0,8}(?:没报|未报|没到账|未到账|待回款)" +
                "|待回款(?:多少|金额)",
        )
        val ADVICE_CHOICES = listOf("想听建议", "只看事实")
        val VAGUE_COMPARISON = Regex("(?:最近|近期|这阵子|这段时间).*?(?:花得?多(?!少)|花多(?!少)|花费多(?!少)|支出多(?!少)|开销大)")
        val EXPLICIT_BASELINE = Regex("(?:和|与|比|对比).*(?:上月|上个月|前三个月|去年|预算|限额)")
        val ALL_ACCOUNTS = Regex("(?:(?:那就|那)?(?:改看|改查|换成|看|查)?\\s*(?:全部|所有)账户|(?:不限制|不限)账户)[吧呢]?")
        val QUERY_PRESENTATION_KEYS = setOf("groupBy", "limit", "sort", "metric")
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
        val MONTH_TO_DATE = Regex("(?<![\\d年月日])(?:(\\d{4})\\s*年\\s*)?(\\d{1,2})\\s*月\\s*(?:起\\s*)?(?:(?:到|至)\\s*(?:现在|今天|今日|这个?月|本月|如今|当前)|至今)")
        val AMBIGUOUS_MONTH_TO_DATE = Regex("\\d{1,2}\\s*月\\s*(?:或(?:者)?|还是)\\s*${MONTH_TO_DATE.pattern}")
        val MONTHLY_REQUEST = Regex("每\\s*个?\\s*月|逐月|按月|分月")
        val MONTHLY_EXPENSE = Regex("花费|开销|支出|花了多少")
        val MONTHLY_CATEGORY = Regex("(?:${MONTHLY_REQUEST.pattern})\\s*([\\p{IsHan}A-Za-z0-9/]{2,24}?)(?:的)?\\s*(?:花费|开销|支出|收入|花了|有多少笔|多少笔)")
        val TIME_KEYS = listOf("from", "through", "period", "days", "months")
        val RECOVERY_PERIODS = mapOf(
            "今天" to "today", "昨天" to "yesterday", "本周" to "this_week", "这周" to "this_week",
            "上周" to "last_week", "本月" to "this_month", "这个月" to "this_month",
            "上月" to "last_month", "上个月" to "last_month", "本季度" to "this_quarter",
            "这季度" to "this_quarter", "上季度" to "last_quarter", "今年" to "this_year", "去年" to "last_year",
        )
        val TIME_WORDS = listOf(
            "今天", "昨天", "前天", "本周", "这周", "上周", "本月", "这个月", "上月", "上个月",
            "本季度", "这季度", "上季度", "今年", "去年", "最近", "近几", "近一", "近半",
        )
        val CARD_MARKER = Regex("\\[\\[cards:([^\\]\\r\\n]*)]]")
        val GENERIC_MERCHANTS = setOf("支付宝支出", "微信支付", "导入账单", "给商家看订单")
    }
}
