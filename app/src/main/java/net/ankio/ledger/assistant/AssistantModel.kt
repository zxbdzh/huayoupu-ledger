package net.ankio.ledger.assistant

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/** 所有网络请求统一在传输边界遮盖；模型回复仍以占位符留在 ADK 历史。 */
class AssistantModel(
    private val transport: AssistantTransport,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val declarations: List<FunctionDeclaration>,
    private val redaction: AssistantRedaction = AssistantRedaction(),
    private val requiredMetric: String = "amount",
    private val answerStyle: () -> String = { "" },
    private val onUnsupportedTool: () -> Unit = {},
    /** 仅接收运行层生成的固定上下文，不拼入账单字段或原始错误。 */
    private val localContext: () -> String = { "" },
    private val completionFeedback: () -> String? = { null },
) : Model {
    private var completionRetried = false
    override val name: String get() = model
    private val allowedTools = declarations.mapTo(mutableSetOf()) { it.name }

    private fun acceptsTool(name: String): Boolean = (name in allowedTools).also { allowed ->
        if (!allowed) onUnsupportedTool()
    }

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        var goalFeedback: String? = null
        fun requestBody(useStream: Boolean): JSONObject {
            val outbound = AssistantOutbound.request(model, request, declarations, useStream, requiredMetric)
            val system = outbound.getJSONArray("messages").optJSONObject(0)?.takeIf { it.optString("role") == "system" }
            // 每次发送（含空流回退）都读取当前设置。system 不经脱敏，故只附加固定文案。
            val style = when (answerStyle()) {
                "brief" -> "\n回答偏好：先给结论，正文尽量简短。"
                "detailed" -> "\n回答偏好：说明结论、期间和已知依据。"
                else -> ""
            }
            if (style.isNotEmpty()) system?.put("content", system.getString("content") + style)
            val context = localContext() + goalFeedback.orEmpty()
            if (context.isNotBlank()) system?.put("content", system.getString("content") + "\n" + context)
            return redaction.protect(outbound).also(AssistantOutbound::validate)
        }
        suspend fun generateResponse(): LlmResponse = if (!stream) {
            AssistantOutbound.response(transport.complete(url, apiKey, requestBody(false)), ::acceptsTool)
        } else {
            val text = StringBuilder()
            val calls = mutableMapOf<Int, AssistantOutbound.FunctionCallDraft>()
            try {
                transport.stream(url, apiKey, requestBody(true)).collect { chunk ->
                    if (chunk.has("error")) throw AssistantServiceException()
                    text.append(AssistantOutbound.textDelta(chunk))
                    AssistantOutbound.accumulate(chunk, calls)
                }
                val finalCalls = calls.toSortedMap().values.map { it.toCall() }
                if (text.isBlank() && finalCalls.isEmpty()) {
                    AssistantOutbound.response(transport.complete(url, apiKey, requestBody(false)), ::acceptsTool)
                } else if (finalCalls.any { !acceptsTool(it.name) }) {
                    // 同一响应夹带未声明工具时，连附带文字也丢弃，避免把模型声称的代办成功展示出来。
                    AssistantOutbound.response("未执行任何修改。", emptyList())
                } else {
                    AssistantOutbound.response(text.toString(), finalCalls)
                }
            } catch (_: AssistantServiceException) {
                // 上游业务失败不是空流，不能重发；返回受控事件让运行层保住本机卡片。
                AssistantOutbound.serviceError()
            }
        }
        var response = generateResponse()
        // 只在模型准备结束且缺证据时补一次反馈；工具仍由下一次模型响应选择，总查询预算不变。
        if (!completionRetried && response.errorMessage == null &&
            response.content?.parts?.any { it.functionCall != null } != true) {
            completionFeedback()?.let { feedback ->
                completionRetried = true
                goalFeedback = "\n$feedback"
                response = generateResponse()
            }
        }
        emit(response)
    }
}

/** 只读查账工具：本机保留完整结果，ADK 只拿到受控状态与统计汇总。 */
class LedgerTool(
    private val declaration: FunctionDeclaration,
    private val service: AssistantQueryService,
    /** 上一轮已确认的条件，仅用于本地合并，不会进入出站内容。 */
    private val previous: JSONObject?,
    /** 用户在澄清卡上点选的候选条件，优先级高于模型给出的模糊词。 */
    private val selection: JSONObject? = null,
    private val onCard: (JSONObject) -> Unit,
    /** 条件有多个匹配时回传候选，由页面渲染澄清卡。 */
    private val onChoice: (JSONObject) -> Unit = {},
    private val allowResult: (JSONObject, JSONObject) -> Boolean,
    private val onResult: (String, JSONObject, Boolean) -> Unit,
    private val requiredMetric: String,
) : FunctionTool(name = declaration.name, description = declaration.description ?: "") {

    override fun declaration(): FunctionDeclaration = declaration

    /** ADK 入口只做转发；执行逻辑与框架无关，自研 loop 可直接调用 [run]。 */
    override suspend fun execute(ctx: ToolContext, args: Map<String, Any?>): Any = run(args)

    suspend fun run(args: Map<String, Any?>): Any {
        val localArgs = JSONObject(args)
        val result = service.execute(declaration.name, localArgs, previous, selection)
        // 越界的重试不能生成本地卡片，也不能把更宽范围的统计交给模型。
        if (!allowResult(localArgs, result)) return AssistantOutbound.toolPayload(declaration.name, "invalid_filter", null)
        // 只有统计、排行和对比出卡片；明细和内容类问题用文字回答，避免问「吃了什么」也弹统计卡。
        if (declaration.name != "ledger_list") result.optJSONObject("card")?.let(onCard)
        // 歧义候选由本机结果回传，由页面渲染澄清卡。
        if (result.optString("status") == "needs_clarification") {
            onChoice(JSONObject(result.toString()).apply { remove("card"); remove("query") })
        }
        val card = result.optJSONObject("card")
        // 方向只取本机最终生效的筛选条件，再交给出站白名单投影。
        val projectedCard = if (declaration.name == "ledger_summary" && card != null) {
            JSONObject(card.toString()).put("direction", card.optJSONObject("detail")?.optString("direction"))
        } else card
        val payload = AssistantOutbound.toolPayload(
            declaration.name, result.getString("status"), projectedCard, result.optString("message"), requiredMetric,
            (result.opt("feedbackCode") as? Number)?.toInt(), result.optBoolean("needsConfirmation"),
        )
        // 本机查到结果不代表模型看到了统计值，正文来源要以实际放行的摘要为准。
        onResult(declaration.name, result, "summary" in payload)
        return payload
    }
}

/** 只声明固定的查询工具；模型没有可调用的业务写入入口。 */
object AssistantTools {
    private fun string(description: String) = Schema(type = Type.STRING, description = description)
    private fun integer(description: String) = Schema(type = Type.INTEGER, description = description)
    private fun array(itemDescription: String) = Schema(type = Type.ARRAY, items = string(itemDescription))

    private val period = string("统计周期：today、yesterday、this_week、last_week、this_month、last_month、this_quarter、last_quarter、this_year、last_year；「最近 N 天」用 days，「近 N 个月」用 months")
    private val from = string("起始日期 yyyy-MM-dd；省略年份可说「5月1日」时传 MM-dd。与 through 同时给出时优先于 period")
    private val through = string("结束日期 yyyy-MM-dd（可传 MM-dd），包含当天")
    private val days = integer("最近天数（含今天），用于「最近 7 天」这类说法，1 到 366")
    private val months = integer("最近月数（含本月），用于「近半年」这类说法，1 到 36")
    private val exclude = array("排除词：在商户、分类或备注中出现即排除。例如「不算退款」传 退款，「除了交通」传 交通")
    private val direction = Schema(type = Type.STRING, description = "收支方向：expense 或 income，省略表示两者", enum = listOf("expense", "income"))
    private val category = string("分类名称，必须是一级分类或完整的「一级/二级」；「外卖」「夜宵」这类账本没有对应分类的口语词不要放这里，改用 keyword")
    private val merchant = string("商户名称，必须是账本中真实存在的名称")
    private val account = string("账户名称")
    private val amountMin = integer("金额下限，单位分")
    private val amountMax = integer("金额上限，单位分")
    private val tags = array("账单标签，可多个")
    private val reimbursement = Schema(type = Type.STRING, description = "报销属性：required 或 notRequired", enum = listOf("required", "notRequired"))
    private val reset = Schema(type = Type.BOOLEAN, description = "用户换了全新话题、与上一轮无关时传 true，清空上一轮条件")

    private fun schema(extra: Map<String, Schema> = emptyMap()): Schema = Schema(
        type = Type.OBJECT,
        properties = linkedMapOf(
            "period" to period, "from" to from, "through" to through,
            "days" to days, "months" to months,
            "direction" to direction, "category" to category, "merchant" to merchant,
            "keyword" to string("在商户、分类或备注中搜索的关键词；「外卖」「夜宵」等没有对应分类的词用它，不要传 category"),
            "account" to account,
            "amountMin" to amountMin, "amountMax" to amountMax, "tags" to tags, "reimbursement" to reimbursement,
            "exclude" to exclude,
            "refund" to Schema(type = Type.STRING, enum = listOf("any", "exclude"), description = "any 只查实际有退款记录的账单，exclude 排除退款账单"),
            "reset" to reset,
        ) + extra,
    )

    /** 工具声明不依赖账本，连接测试和工具能力探针可复用同一份。 */
    fun declarations(): List<FunctionDeclaration> = listOf(
        FunctionDeclaration(
            "ledger_summary", "汇总一个时间段的收入、支出、结余或笔数，返回总额。问「某段时间共花多少」用它；问每月分别多少用 ledger_trend，不能用总额代替。",
            schema(mapOf("metric" to Schema(type = Type.STRING, enum = listOf("amount", "count", "both"), description = "指标：金额、笔数或两者"))),
        ),
        FunctionDeclaration(
            "ledger_breakdown", "按分类或商户分组排行，返回各组金额与笔数。问「哪类花得多」「花在哪些商户」用它；问单个分类的总额用 ledger_summary。",
            schema(mapOf(
                "groupBy" to Schema(type = Type.STRING, enum = listOf("category", "merchant"), description = "分组维度"),
                "limit" to Schema(type = Type.INTEGER, description = "返回条数，1 到 10"),
            )),
        ),
        FunctionDeclaration(
            "ledger_compare", "对比两个周期的金额或笔数。问「比上月多花多少」「这个月花多了吗」用它；只问单个周期的金额用 ledger_summary。",
            schema(mapOf(
                "metric" to Schema(type = Type.STRING, enum = listOf("amount", "count"), description = "对比指标"),
                "baseline" to string("本月复盘用 recent_three_months，与前三个月同期月均对比；明确指定基期时省略"),
                "baseFrom" to string("对比起始日期 yyyy-MM-dd"),
                "baseThrough" to string("对比结束日期 yyyy-MM-dd"),
            )),
        ),
        FunctionDeclaration(
            "ledger_trend", "按月或按周给出一段时间的金额序列。用户说「每个月」「逐月」「这几个月分别」时必须用它，不能用 ledger_summary 的总额代替。",
            schema(mapOf(
                "groupBy" to Schema(type = Type.STRING, enum = listOf("week", "month"), description = "分组粒度：week 按周、month 按月"),
            )),
        ),
        FunctionDeclaration(
            "ledger_budget", "查询账本已设置的每月总支出限额、本月已用和剩余。只支持每月整月总限额，不接受分类、其他周期或任意日期范围；用户问分类预算或某段时间的预算时不要调用本工具，直接说明预算只支持每月总支出。",
            schema(),
        ),
        FunctionDeclaration(
            "ledger_list", "列出符合条件的账单明细。问「吃了什么」「买了什么」「最近几笔」用它，明细由手机作答；问金额合计用 ledger_summary。查询待确认账单时传 state=review。",
            schema(mapOf(
                "sort" to Schema(type = Type.STRING, enum = listOf("latest", "amount"), description = "排序方式"),
                "limit" to Schema(type = Type.INTEGER, description = "返回条数，1 到 20"),
                "state" to Schema(type = Type.STRING, enum = listOf("review"), description = "传 review 时只查待确认账单"),
            )),
        ),
    )

    fun all(
        service: AssistantQueryService,
        previous: JSONObject?,
        onCard: (JSONObject) -> Unit,
        selection: JSONObject? = null,
        onChoice: (JSONObject) -> Unit = {},
        allowResult: (JSONObject, JSONObject) -> Boolean,
        onResult: (String, JSONObject, Boolean) -> Unit,
        requiredMetric: String,
    ) = declarations().map { LedgerTool(it, service, previous, selection, onCard, onChoice, allowResult, onResult, requiredMetric) }
}

/** 模型根据允许发送的统计摘要写正文，明细和查询依据由本机生成。 */
object AssistantPrompt {
    const val INSTRUCTION = """
        你是花有谱记账应用的查账助手，只能调用只读工具，不能新增、修改或删除账单。
        先理解本轮目标和范围，自主选择一个或多个必要工具；工具描述是能力，不是固定问句路由。工具反馈不足时可换参数或工具，但不能扩大用户范围。
        feedbackCode 为本机固定反馈：1 分类不存在，保留原词改用 keyword 时先等手机确认估算；2 日期无效，核对日期格式、先后及周期；3 分组、条数或排序无效，按声明修正；4 金额条件无效；5 商户未匹配；6 账户未匹配；7 其他条件无效。不得从遮盖的错误文字猜测私密字段。
        keyword 的金额统计仅覆盖字面可识别的记录，手机会先询问用户是否估算；needs_clarification 表示必须等待用户，不能自称用户同意、改查全部父分类或靠其他工具绕过确认。ledger_list 是限量明细，不可把样本合计当总额。
        金额、笔数、结余用 ledger_summary，分类或商户排行用 ledger_breakdown，时期对比用 ledger_compare，走势用 ledger_trend。
        「这个月花多了吗」「本月支出分析」使用 ledger_compare，period=this_month、baseline=recent_three_months；明确要求和上月或指定日期比较时不要传 baseline。
        吃了什么、买了什么、最近几笔或逐笔明细用 ledger_list，明细由手机作答。问某个二级分类的金额时保留该分类（如「咖啡」传 餐饮/咖啡）；「外卖」「夜宵」这类账本没有对应分类的口语词要放进 keyword，不能传 category，否则会被当成不存在的分类。
        今天、上周等使用 period，最近 7 天用 days=7，近半年用 months=6，自定义日期使用 from/through，年份可省略。
        查询月支出限额、预算目标和执行情况用 ledger_budget，默认本月，有分类或其他周期时保留原条件。预算数字由手机回答。
        退款明细用 ledger_list、refund=any；退款金额汇总暂不支持，不能把实付统计或明细样本当作退款总额。待确认明细及笔数用 ledger_list、state=review，待确认退款同时传两项。
        问需要报销的账单用 ledger_list、reimbursement=required；报销清单仅含已入账的支出，不能判断是否已结清。
        「不算退款」用 refund=exclude；「除了交通」将排除词放入 exclude。追问只传用户新指定的条件，换新话题传 reset=true。
        只问花费金额时，向 ledger_summary 传 direction=expense、metric=amount；只问笔数时用 metric=count。不为解释补查逐笔或无关方向。
        问句中的 [[private_…]] 是手机生成的遮盖标记。它用于筛选时，把对应标记原样放入工具参数；回答需要引用时也原样保留，不猜测或拆分标记。
        一次可调用多个必要工具。查询成功后根据 summary 的真实数字直接用简短中文回答，不重复查同一结果。金额单位为分，回答换算为元；metric=count 时用笔数，ratio=0.25 表示 25%。compare 未指定方向时为支出；report 的 base 是前三个月同期月均，缺少 base 时历史不足，不能判断增减。
        有统计摘要就直接写完整回答，使用摘要中本机算好的差额和趋势，不自行补算或推测消费动机。只陈述统计事实，不向用户给出个人化消费建议，建议同意由手机单独处理。
        分组行没有名称，不要猜测商户或分类；名称以手机查询卡为准。没有统计值、逐笔明细、未匹配或需要澄清时，不编造答案，交给手机处理。
        工具返回 status=invalid_filter 时，按 feedbackCode 和工具参数声明修正一次，可换用合适工具；仍失败就说明无法核实。不能为查到数字而删掉用户范围，也不能把父分类金额顶替原问题。
        需要图表辅助说明时，在最终中文答案的最后一行写 [[cards:trend]] 这种展示标记。只选本轮返回的 summary.kind（summary、breakdown、compare、report、trend），可用逗号选最多两种。简单金额或笔数通常只用文字，写 [[cards:none]] 或省略标记。卡片由手机渲染，不输出图表代码或自编数据。
        无需查账时用简短中文回答，不输出工具调用格式的文本。
    """
}
