package net.ankio.ledger.assistant

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * 出站序列化的唯一入口。所有请求都从 ADK 的 [LlmRequest] 按白名单字段重新构造，
 * 不直接序列化框架对象，避免把本地卡片、候选或数据库记录带出去。
 */
object AssistantOutbound {
    private val MESSAGE_KEYS = setOf("role", "content", "tool_calls", "tool_call_id")

    private val toolStatuses = setOf("ok", "no_match", "needs_clarification", "invalid_filter", "unsupported", "unavailable")
    fun request(
        model: String,
        request: LlmRequest,
        declarations: List<com.google.adk.kt.types.FunctionDeclaration>,
        stream: Boolean = false,
        requiredMetric: String = "amount",
    ): JSONObject {
        val body = JSONObject().put("model", model).put("temperature", 0)
        val messages = JSONArray()
        // ADK 把人设放在 config.systemInstruction，不在 contents 里；漏掉它会丢掉全部规则，
        // 模型就会反复要工具、臆造工具名。这里必须先补一条 system 消息。
        request.config.systemInstruction?.let { instruction ->
            val text = instruction.parts.mapNotNull { it.text?.takeIf(String::isNotBlank) }.joinToString("\n")
            if (text.isNotBlank()) messages.put(JSONObject().put("role", "system").put("content", text))
        }
        for (content in request.contents) {
            // 并行工具调用会被 ADK 合并进同一条消息；必须逐个回成 tool 消息，
            // 否则有一个 tool_call 没有对应结果，真实模型会认为没查到而反复重试。
            val results = content.parts.mapNotNull { it.functionResponse }
            if (results.isEmpty()) messages.put(message(content)) else results.forEach { messages.put(toolMessage(it, requiredMetric)) }
        }
        body.put("messages", messages)
        val tools = JSONArray()
        for (declaration in declarations) {
            tools.put(JSONObject().put("type", "function").put("function", function(declaration)))
        }
        if (tools.length() > 0) body.put("tools", tools)
        body.put("stream", stream)
        return body
    }

    private fun message(content: Content): JSONObject {
        val role = when (content.role) {
            "model" -> "assistant"
            "function", "tool" -> "tool"
            else -> "user"
        }
        val texts = content.parts.mapNotNull { it.text?.takeIf(String::isNotBlank) }
        val calls = content.parts.mapNotNull { it.functionCall }
        return when {
            calls.isNotEmpty() -> JSONObject()
                .put("role", "assistant")
                .put("content", texts.joinToString("\n"))
                .put("tool_calls", JSONArray().apply {
                    for (call in calls) put(JSONObject()
                        .put("id", call.id ?: call.name)
                        .put("type", "function")
                        .put("function", JSONObject().put("name", call.name).put("arguments", JSONObject(call.args).toString())))
                })
            else -> JSONObject().put("role", role).put("content", texts.joinToString("\n"))
        }
    }

    /** 每条工具结果重新投影：过滤额外字段，并在统计方向已知时只保留对应金额或笔数。 */
    private fun toolMessage(result: com.google.adk.kt.types.FunctionResponse, requiredMetric: String): JSONObject {
        val summary = (result.response["summary"] as? Map<*, *>)?.let(::JSONObject)
        val card = if (result.name == "ledger_summary" && summary != null) {
            JSONObject(summary.toString()).apply {
                // 汇总方向只从本机筛选条件取得，不能信任模型请求中的模糊方向。
                val detail = result.response["detail"] as? Map<*, *>
                if (detail?.get("direction") is String) put("direction", detail["direction"])
            }
        } else summary
        // 回放沿用本轮的本机口径，不信任工具响应或模型参数扩大发送范围。
        val payload = toolPayload(
            result.name, result.response["status"] as? String, card,
            result.response["message"] as? String, requiredMetric,
            (result.response["feedbackCode"] as? Number)?.toInt(),
            (result.response["needsConfirmation"] as? Boolean) == true,
        )
        val id = result.id ?: result.name
        return JSONObject().put("role", "tool").put("tool_call_id", id)
            .put("content", JSONObject(payload).toString())
    }

    /**
     * 仅允许各工具对应的统计字段。分组按原顺序匿名发送，名称及筛选条件留在手机。
     * 能直接反推出单笔金额的汇总（一组只有一笔）只发笔数与期间，金额由本机卡片作答。
     * [localProjection] 表示入参是本机工具已经投影过的统计摘要：金额在第一次投影时已按本机计数扣过，
     * 这里不能再按「缺少笔数」二次扣减，否则安全的两笔汇总会被连带剥掉。
     */
    internal fun toolPayload(
        tool: String,
        status: String?,
        card: JSONObject?,
        message: String? = null,
        requiredMetric: String = "amount",
        feedbackCode: Int? = null,
        needsConfirmation: Boolean = false,
        localProjection: Boolean = false,
    ): Map<String, Any> {
        val safeStatus = status?.takeIf { it in toolStatuses } ?: "unavailable"
        val payload = linkedMapOf<String, Any>("status" to safeStatus)
        if (safeStatus == "invalid_filter") {
            // 数字反馈码只承载错误类型，原始查询内容不会随消息回传。
            payload["feedbackCode"] = feedbackCode?.takeIf { it in 1..7 } ?: when {
                message?.contains("可用一级分类") == true -> 1
                message?.contains("日期") == true || message?.contains("周期") == true || message?.contains("天数") == true || message?.contains("月数") == true -> 2
                message?.contains("分组") == true || message?.contains("条数") == true || message?.contains("排序") == true -> 3
                message?.contains("金额") == true -> 4
                message?.contains("商户") == true -> 5
                message?.contains("账户") == true -> 6
                else -> 7
            }
        }
        if (needsConfirmation && safeStatus == "needs_clarification") {
            payload["message"] = "请等待用户确认，不要改用宽范围查询或其他工具绕过确认。"
        }
        if (safeStatus in setOf("invalid_filter", "no_match", "unavailable")) {
            payload["message"] = when (safeStatus) {
                "unavailable" -> "本地查询暂时不可用"
                "no_match" -> "没有找到符合条件的记录，请检查筛选条件"
                else -> when (payload["feedbackCode"]) {
                    1 -> "分类不存在，请重新查询。"
                    2 -> "日期无效，核对日期格式、先后及周期。"
                    3 -> "分组、条数或排序无效，请按工具声明修正。"
                    4 -> "金额条件无效，请核对金额范围。"
                    5 -> "商户未匹配，请检查商户条件。"
                    6 -> "账户未匹配，请检查账户条件。"
                    else -> "查询条件无效，请检查筛选条件。"
                }
            }
        }
        if (safeStatus != "ok" || card == null) return payload
        val kind = card.opt("kind") as? String ?: return payload
        val expected = when (tool) {
            "ledger_summary" -> setOf("summary")
            "ledger_breakdown" -> setOf("breakdown")
            "ledger_compare" -> setOf("compare", "report")
            "ledger_trend" -> setOf("trend")
            else -> return payload
        }
        if (kind !in expected) return payload
        // 用户明确两种指标都不要时，本轮不发送任何统计字段。
        if (requiredMetric == "none") return payload
        // 结余只由 summary/trend 承载；排行、对比、月报都是收支金额，不能拿来冒充结余。
        if (requiredMetric == "balance" && kind != "summary" && kind != "trend") return payload
        // 本机算出的对比口径与用户请求不一致时不放行，不能用金额结果顶替笔数。
        if (kind == "compare" && requiredMetric in setOf("amount", "count") &&
            card.optString("metric", "amount") != requiredMetric
        ) return payload
        if (kind == "summary") {
            val direction = card.optString("direction")
            if (requiredMetric == "balance") {
                // 结余必须来自未限制收支方向的本机统计，不能把上一轮支出结果冒充结余。
                if (direction in setOf("EXPENSE", "INCOME")) return payload
            } else if (direction !in setOf("EXPENSE", "INCOME")) return payload
        }
        val summary = buildMap<String, Any> {
            put("kind", kind)
            putAll(dates(card, "from", "through"))
            putEnum(card, "direction", "INCOME", "EXPENSE")
            when (kind) {
                "summary" -> {
                    val metric = requiredMetric.takeIf { it in setOf("amount", "count", "both", "balance") } ?: "amount"
                    val totals = card.optJSONObject("totals")
                    if (metric == "balance") {
                        // 期间只有一笔收支时，结余就是那笔账单金额；此时不带任何金额字段。
                        val records = (totals?.optInt("incomeCount") ?: 0) + (totals?.optInt("expenseCount") ?: 0)
                        if (localProjection || records > 1) {
                            put("metric", "balance")
                            putTotals(totals, "balance")
                        }
                    } else {
                        val direction = card.optString("direction")
                        if (direction !in setOf("EXPENSE", "INCOME")) return@buildMap
                        put("direction", direction)
                        put("metric", metric)
                        val amountKey = if (direction == "INCOME") "income" else "expense"
                        val countKey = if (direction == "INCOME") "incomeCount" else "expenseCount"
                        // 笔数始终安全；金额只在至少两笔时才不暴露单笔。
                        val amounts = if (totals == null) emptyList() else safeAmounts(totals, localProjection, amountKey to countKey)
                        val keys = when (metric) {
                            "count" -> listOf(countKey)
                            "both" -> amounts + listOf(countKey)
                            else -> amounts
                        }
                        putTotals(totals, *keys.toTypedArray())
                    }
                }
                "breakdown" -> {
                    putEnum(card, "groupBy", "merchant", "category")
                    // 排行最多投影 10 行；满额时标出来，模型才知道可能还有更多。
                    card.optJSONArray("rows")?.let {
                        val rowTotal = if (localProjection) card.optInt("rowTotal", it.length()) else it.length()
                        put("rowTotal", rowTotal)
                        if (rowTotal >= 10 || localProjection && card.optBoolean("truncated")) put("truncated", true)
                    }
                    put("rows", items(card, "rows", 10) { row ->
                        // 只有一笔的分组金额就是那笔账单，整行金额不发送；本机卡片仍完整展示。
                        val amounts = safeAmounts(row, localProjection, "amount" to "count")
                        when (requiredMetric) {
                            "count" -> numbers(row, "count")
                            "both" -> numbers(row, *(amounts + "count").toTypedArray())
                            else -> numbers(row, *amounts.toTypedArray())
                        }
                    })
                }
                "compare" -> {
                    // 任一期只有一笔时，本期、基期与差额都能反推出那笔金额，金额整组留在手机。
                    val counted = card.optString("metric") == "count"
                    if (counted || localProjection || (card.optInt("currentCount") > 1 && card.optInt("baseCount") > 1)) {
                        putAll(numbers(card, "current", "base", "delta", "ratio"))
                    }
                    putEnum(card, "trend", "higher", "lower", "flat")
                    putEnum(card, "metric", "amount", "count")
                    putAll(dates(card, "baseFrom", "baseThrough"))
                }
                "report" -> {
                    if (requiredMetric == "count") {
                        // 月报的基期和分类排行按金额计算，不能拿来解释本期总笔数。
                        put("metric", "count")
                        putAll(numbers(card, "count"))
                    } else {
                        // 本期或任一基期只有一笔记录时，金额与差额都能反推出那笔账单。
                        val basePeriods = card.optJSONArray("basePeriods")
                        val unsafeBase = basePeriods == null || basePeriods.length() == 0 ||
                            (0 until basePeriods.length()).any { (basePeriods.optJSONObject(it)?.optInt("count") ?: 0) <= 1 }
                        if (localProjection || card.optInt("count") > 1 && !unsafeBase) {
                            putAll(numbers(card, "current", "base", "delta", "ratio", "previousDelta"))
                        }
                        putEnum(card, "trend", "higher", "lower", "flat")
                        if (requiredMetric == "both") putAll(numbers(card, "count"))
                        put("basePeriods", items(card, "basePeriods", 3) { dates(it, "from", "through") })
                        // 分组 delta 只有本期计数，无法证明该分类基期不是单笔，一律扣住。
                        put("rows", items(card, "rows", 3) { row ->
                            val amounts = safeAmounts(row, localProjection, "amount" to "count")
                            if (requiredMetric == "both") numbers(row, *(amounts + "count").toTypedArray())
                            else numbers(row, *amounts.toTypedArray())
                        })
                    }
                }
                "trend" -> {
                    putEnum(card, "groupBy", "week", "month")
                    val balance = requiredMetric == "balance"
                    if (balance) put("metric", "balance")
                    put("series", items(card, "series", 200) { bucket ->
                        dates(bucket, "from", "through") + when {
                            // 只问结余时每期只给本机算好的净额；一期不足两笔时净额就是单笔金额。
                            balance -> {
                                if (!localProjection && bucket.optInt("incomeCount") + bucket.optInt("expenseCount") <= 1) {
                                    emptyMap()
                                } else {
                                    val existing = bucket.opt("balance")
                                    when {
                                        existing is Number -> mapOf("balance" to existing)
                                        localProjection -> emptyMap() // 首次投影扣下的净额不能在回放时补成零。
                                        else -> mapOf("balance" to (bucket.optLong("income", 0L) - bucket.optLong("expense", 0L)))
                                    }
                                }
                            }
                            else -> {
                                val amounts = safeAmounts(bucket, localProjection, "income" to "incomeCount", "expense" to "expenseCount")
                                // 笔数始终安全；只问金额的轮次不能借趋势多发送笔数。
                                val keys = when (requiredMetric) {
                                    "count" -> listOf("incomeCount", "expenseCount")
                                    "both" -> amounts + listOf("incomeCount", "expenseCount")
                                    else -> amounts
                                }
                                numbers(bucket, *keys.toTypedArray())
                            }
                        }
                    })
                }
            }
        }
        payload["summary"] = summary
        return payload
    }

    private fun MutableMap<String, Any>.putEnum(source: JSONObject, key: String, vararg allowed: String) {
        val value = source.opt(key)
        if (value is String && value in allowed) put(key, value)
    }

    private fun numbers(source: JSONObject, vararg keys: String): Map<String, Number> = buildMap {
        for (key in keys) {
            when (val value = source.opt(key)) {
                is Int, is Long -> put(key, value as Number)
                is Double -> if (value.isFinite()) put(key, value)
            }
        }
    }

    /**
     * 一组金额只有在至少包含两笔记录时才不暴露单笔：只有一笔的汇总等于那笔账单本身。
     * 按「金额字段 → 同组笔数字段」成对给出，返回可安全发送的金额字段。
     * [trusted] 为 true 时入参是本机已经投影过的结果（见 [toolPayload]），金额原样放行。
     */
    private fun safeAmounts(source: JSONObject, trusted: Boolean, vararg pairs: Pair<String, String>): List<String> =
        pairs.filter { (_, countKey) -> trusted || source.optInt(countKey) > 1 }.map { (amountKey, _) -> amountKey }

    /** 金额全部被扣下时不发送空对象，避免模型把缺少的字段当成 0 元。 */
    private fun MutableMap<String, Any>.putTotals(totals: JSONObject?, vararg keys: String) {
        val values = totals?.let { numbers(it, *keys) } ?: return
        if (values.isNotEmpty()) put("totals", values)
    }

    /**
     * 模型是否真的拿到了可引用的统计值。只剩 kind、期间时不能算「有摘要」，
     * 否则金额被单笔门扣下后模型仍会写出一份像模像样的数字正文。
     */
    internal fun carriesNumbers(payload: Map<String, Any>): Boolean {
        val summary = payload["summary"] as? Map<*, *> ?: return false
        fun containsNumber(value: Any?): Boolean = when (value) {
            is Number -> true
            is Map<*, *> -> value.values.any(::containsNumber)
            is Collection<*> -> value.any(::containsNumber)
            else -> false
        }
        return summary.any { (key, value) -> key in NUMBER_KEYS && containsNumber(value) }
    }

    private val NUMBER_KEYS = setOf("totals", "rows", "series", "current", "base", "count", "balance", "delta", "ratio")

    private fun dates(source: JSONObject, vararg keys: String): Map<String, String> = buildMap {
        for (key in keys) {
            val value = source.opt(key) as? String ?: continue
            if (value.length == 10 && runCatching { java.time.LocalDate.parse(value) }.isSuccess) put(key, value)
        }
    }

    private fun items(source: JSONObject, key: String, limit: Int, project: (JSONObject) -> Map<String, Any>): List<Map<String, Any>> {
        val rows = source.optJSONArray(key) ?: return emptyList()
        return (0 until minOf(rows.length(), limit)).mapNotNull { index ->
            rows.optJSONObject(index)?.let(project)?.takeIf { it.isNotEmpty() }
        }
    }

    fun function(declaration: com.google.adk.kt.types.FunctionDeclaration): JSONObject =
        JSONObject()
            .put("name", declaration.name)
            .put("description", declaration.description ?: "")
            .put("parameters", schema(declaration.parameters))

    fun schema(schema: Schema?): JSONObject {
        val out = JSONObject()
        if (schema == null) return out.put("type", "object").put("properties", JSONObject())
        out.put("type", schema.type?.name?.lowercase() ?: "object")
        schema.description?.let { out.put("description", it) }
        schema.properties?.takeIf { it.isNotEmpty() }?.let { properties ->
            out.put("properties", JSONObject().apply {
                properties.forEach { (key, value) -> put(key, schema(value)) }
            })
        }
        schema.items?.let { out.put("items", schema(it)) }
        schema.required?.takeIf { it.isNotEmpty() }?.let { out.put("required", JSONArray(it)) }
        schema.enum?.takeIf { it.isNotEmpty() }?.let { out.put("enum", JSONArray(it)) }
        return out
    }

    /** 校验出站 body：只允许白名单键，字符串不得为空对象占位符。 */
    fun validate(body: JSONObject) {
        require(body.keys().asSequence().all { it in setOf("model", "messages", "tools", "temperature", "stream") }) {
            "出站请求包含未允许的字段"
        }
        val messages = body.getJSONArray("messages")
        for (i in 0 until messages.length()) {
            val message = messages.getJSONObject(i)
            require(message.keys().asSequence().all { it in MESSAGE_KEYS }) { "出站消息包含未允许的字段" }
            require(!message.has("name")) { "出站消息不得携带名称" }
        }
    }

    /** 上游错误可能回显请求，不能进入 ADK 事件或日志。 */
    fun serviceError(): LlmResponse = LlmResponse.builder().errorMessage("模型服务返回错误").build()

    /** 流式结束后把累计文本和工具调用拼成一次完整响应，ADK 只看到普通的一次模型返回。 */
    fun response(text: String, calls: List<FunctionCall>): LlmResponse {
        val parts = mutableListOf<Part>()
        text.trim().takeIf { it.isNotEmpty() }?.let { parts += Part(text = it) }
        calls.forEach { parts += Part(functionCall = it) }
        return LlmResponse.builder().content(Content(role = "model", parts = parts)).build()
    }
}

/** 传输层可注入假实现，测试不需要真实网络。 */
interface AssistantTransport {
    suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject

    /** 空流表示不支持流式。已发出的回复须以成功 finish_reason 或 [streamDone] 明确结束。 */
    fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> = emptyFlow()

    /**
     * 附加一个「这次还能不能发」的检查。每个实际 HTTP 请求打开连接前都要重新问一次，
     * 撤权后抛 [AssistantAuthorizationException]，既不重试也不外发任何内容。
     */
    fun authorized(check: () -> Boolean): AssistantTransport = AuthorizedTransport(this, check)
}

/** 自定义实现的默认包装：每次 complete / stream 前检查一次，假传输因此和真实实现同样受控。 */
private class AuthorizedTransport(
    private val delegate: AssistantTransport,
    private val check: () -> Boolean,
) : AssistantTransport {
    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
        requireAuthorized(check)
        return delegate.complete(url, apiKey, body)
    }

    override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> = flow {
        requireAuthorized(check)
        delegate.stream(url, apiKey, body).collect { emit(it) }
    }
}

private fun requireAuthorized(check: () -> Boolean) {
    if (!check()) throw AssistantAuthorizationException()
}

/** 只读查询可以安全重试一次；认证和限流重试只会加重问题，协议错误重试也没意义。 */
internal fun retryableFailure(error: Throwable): Boolean = when (error) {
    is AssistantHttpException -> error.code in 500..599
    is java.io.IOException -> true
    else -> false
}

/** 零依赖 HTTP 实现；超时同时限制连接与读取，取消时中断协程。 */
class HttpAssistantTransport(private val timeoutMs: Int = 30_000) : AssistantTransport {
    /** 每次打开连接前重新验权；默认放行，只有 [authorized] 包装后才会拦截。 */
    private var guard: () -> Boolean = { true }

    /** 本实现自带重试、流式重连和流式回退，检查下沉到每次打开连接前，不再套一层装饰器。 */
    override fun authorized(check: () -> Boolean): AssistantTransport =
        HttpAssistantTransport(timeoutMs).also { it.guard = check }

    private companion object {
        // 只重试一次，间隔半秒；避免把上游抖动放大成请求风暴。
        const val RETRY_DELAY_MS = 500L
    }

    /** 打开连接前重新验权；撤权后连 socket 都不建立。 */
    private fun open(url: String, apiKey: String, accept: String? = null): HttpURLConnection {
        if (!guard()) throw AssistantAuthorizationException()
        val parsed = URL(url)
        require(parsed.protocol == "http" || parsed.protocol == "https") { "仅支持 HTTP 或 HTTPS 地址" }
        return (parsed.openConnection() as HttpURLConnection).apply {
            // 用户同意的是界面上展示的地址，服务端重定向不能自动带走问句或凭据。
            instanceFollowRedirects = false
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Authorization", "Bearer $apiKey")
            // 部分中转/CDN 会强制压缩，未解压的响应无法解析，这里明确要求原样传输。
            setRequestProperty("Accept-Encoding", "identity")
            if (accept != null) setRequestProperty("Accept", accept)
        }
    }

    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        try {
            completeOnce(url, apiKey, body)
        } catch (error: Throwable) {
            // 上游 5xx 或连接中断时重试一次；查询只读，重复请求不会改变账本。
            if (!retryableFailure(error)) throw error
            delay(RETRY_DELAY_MS)
            completeOnce(url, apiKey, body)
        }
    }

    private suspend fun completeOnce(url: String, apiKey: String, body: JSONObject): JSONObject {
        val connection = open(url, apiKey)
        return try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            coroutineContext.ensureActive()
            val code = connection.responseCode
            if (code !in 200..299) throw AssistantHttpException(code)
            val text = connection.inputStream.bufferedReader().use(BufferedReader::readText)
            coroutineContext.ensureActive()
            // 服务地址填错时常返回 HTML 错误页，这里给出可照做的提示而不是笼统的中断。
            parseAssistantObject(text) ?: throw AssistantProtocolException("模型服务返回的不是有效数据")
        } finally {
            connection.disconnect()
        }
    }

    /** 逐行解析 SSE（`data: {...}`）；服务不支持流式时返回空流，由模型层回落。 */
    override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> = flow {
        var emitted = false
        var attempt = 0
        while (true) {
            try {
                streamOnce(url, apiKey, body) { emitted = true }.collect { emit(it) }
                return@flow
            } catch (error: Throwable) {
                // 已经吐出分片就不能重连，否则会把半段回答重复拼一遍。
                if (emitted || attempt >= 1 || !retryableFailure(error)) throw error
                attempt++
                delay(RETRY_DELAY_MS)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun streamOnce(url: String, apiKey: String, body: JSONObject, onEmit: () -> Unit): Flow<JSONObject> = flow {
        val connection = open(url, apiKey, "text/event-stream")
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) throw AssistantHttpException(code)
            connection.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") {
                        emit(streamDone)
                        break
                    }
                    if (data.isEmpty()) continue
                    // SSE 注释行已跳过。损坏的数据帧可能含工具参数，不能丢掉后继续执行。
                    val frame = parseAssistantObject(data) ?: throw AssistantReplyException("模型回复中断，请重试")
                    onEmit()
                    emit(frame)
                }
            }
        } finally {
            connection.disconnect()
        }
    }.flowOn(Dispatchers.IO)
}

/** 保留状态码，界面据此区分认证失败、限流和超时。 */
class AssistantHttpException(val code: Int) : Exception("HTTP $code")

/** 服务在流里返回业务错误（如模型不可用），与 HTTP 状态码无关。 */
class AssistantServiceException : Exception("模型服务返回错误")

/** 返回内容不是可解析的 JSON，通常是服务地址填错或不是 OpenAI 兼容接口。 */
class AssistantProtocolException(message: String) : Exception(message)

/** 发送授权在两次请求之间被撤销；文案是固定中文，不含请求内容，可直接交给 Controller.failureText 展示。 */
class AssistantAuthorizationException : Exception("发送授权已失效，请重新确认发送范围")
