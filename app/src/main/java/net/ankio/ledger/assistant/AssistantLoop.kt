package net.ankio.ledger.assistant

import com.google.adk.kt.types.FunctionDeclaration
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** 一轮模型运行的收尾结果；文本与错误互斥。 */
internal class LoopOutcome(
    val text: String,
    val error: String?,
    val unsupportedTool: Boolean = false,
    val tools: JSONArray = JSONArray(),
)

/** 与具体 agent 框架无关的工具入口，执行逻辑由调用方注入。 */
internal class LoopTool(val name: String, private val block: suspend (Map<String, Any?>) -> Any) {
    suspend fun invoke(args: Map<String, Any?>): Any = block(args)
}

/** 流式累积的一条模型回复：文本、工具调用或业务错误。 */
private class LoopReply(val text: String, val calls: JSONArray?, val error: Boolean = false)

/**
 * 参考 Pi 的极简 agent loop：发请求 → 文本或工具调用 → 执行工具 → 有结果就再来一轮。
 * 不含会话树、上下文压缩和子代理；历史与系统提示由调用方决定。
 */
internal class AssistantLoop(
    private val transport: AssistantTransport,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val tools: List<LoopTool>,
    private val declarations: List<FunctionDeclaration>,
    private val redaction: AssistantRedaction,
    private val maxRounds: Int,
    private val requiredMetric: String,
    /** 模型准备收尾但缺证据时返回一句补充要求；只补问一次。 */
    private val completionFeedback: () -> String? = { null },
    /** 流式增量回调：每段正文到达时通知调用方，用于界面边生成边显示。 */
    private val onDelta: (String) -> Unit = {},
) {
    // baseUrl 是 /v1 前缀，真正的接口地址要补 /chat/completions，否则服务返回 404。
    private val endpoint = baseUrl.trimEnd('/') + "/chat/completions"

    suspend fun run(system: String, prompt: String): LoopOutcome {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", prompt))
        var rounds = 0
        var feedbackSent = false
        val trace = JSONArray()
        while (rounds < maxRounds) {
            rounds++
            // 用户撤销后不能再发下一轮请求；阻塞中的传输返回后在这里立刻退出。
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val reply = call(messages)
            if (reply.error) return LoopOutcome("", "模型服务返回错误", tools = trace)
            val content = reply.text
            val calls = reply.calls
            // 没有工具调用就是最终回答；缺证据时只补问一次，工具仍由模型自己选。
            if (calls == null || calls.length() == 0) {
                if (!feedbackSent) {
                    val feedback = completionFeedback()
                    if (feedback != null) {
                        feedbackSent = true
                        val first = messages.getJSONObject(0)
                        first.put("content", first.getString("content") + "\n" + feedback)
                        continue
                    }
                }
                return LoopOutcome(content, null, tools = trace)
            }
            // 模型试图调用未声明工具时，整条响应按写入拒绝处理，不把非法调用带进后续请求。
            val declared = declarations.map { it.name }.toSet()
            if ((0 until calls.length()).any { calls.getJSONObject(it).optJSONObject("function")?.optString("name") !in declared }) {
                return LoopOutcome("未执行任何修改。", null, unsupportedTool = true, tools = trace)
            }
            messages.put(JSONObject().put("role", "assistant").put("content", content).put("tool_calls", calls))
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                val function = call.optJSONObject("function") ?: continue
                val name = function.optString("name")
                val args = runCatching { JSONObject(function.optString("arguments")) }.getOrDefault(JSONObject())
                val tool = tools.firstOrNull { it.name == name }
                // 工具内部已做越界校验与投影；任何异常都按不可用回给模型，不中断整轮。
                val started = System.currentTimeMillis()
                val outcome = tool?.let {
                    runCatching { it.invoke(args.keys().asSequence().associateWith { key -> args.get(key) }) }.getOrNull()
                }
                val payload = outcome as? Map<*, *> ?: mapOf("status" to "unsupported")
                // 只记录工具名、耗时与状态，参数和结果内容一律不出手机。
                trace.put(JSONObject().put("name", name)
                    .put("ms", System.currentTimeMillis() - started)
                    .put("status", payload["status"] as? String ?: "unavailable"))
                // 与 ADK 路径一致：工具响应回放前再投影一次，明细与额外字段不会随历史出站。
                val replay = AssistantOutbound.toolPayload(
                    name, payload["status"] as? String,
                    (payload["summary"] as? Map<*, *>)?.let { JSONObject(it.toString()) },
                    payload["message"] as? String, requiredMetric,
                    (payload["feedbackCode"] as? Number)?.toInt(),
                    (payload["needsConfirmation"] as? Boolean) == true,
                )
                messages.put(
                    JSONObject().put("role", "tool").put("tool_call_id", call.optString("id"))
                        .put("content", JSONObject(replay).toString()),
                )
            }
        }
        return LoopOutcome("", "查询步骤太多，换个更具体的问法试试", tools = trace)
    }

    /** 优先走流式；服务不支持流式时回退一次非流式请求，与原有行为一致。 */
    private suspend fun call(messages: JSONArray): LoopReply {
        val text = StringBuilder()
        val calls = sortedMapOf<Int, JSONObject>()
        if (true) { /* DEBUG: 临时跳过流式 */ }
        var received = false
        var failed = false
        try {
            transport.stream(endpoint, apiKey, body(messages, stream = true)).collect { chunk ->
                if (chunk.has("error")) {
                    failed = true
                    return@collect
                }
                val delta = chunk.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: return@collect
                received = true
                delta.optString("content").takeIf { it.isNotEmpty() }?.let {
                    text.append(it)
                    onDelta(text.toString())
                }
                val partial = delta.optJSONArray("tool_calls") ?: return@collect
                for (i in 0 until partial.length()) {
                    val piece = partial.getJSONObject(i)
                    val index = piece.optInt("index", i)
                    val acc = calls.getOrPut(index) {
                        JSONObject().put("id", "").put("name", "").put("arguments", "")
                    }
                    piece.optString("id").takeIf { it.isNotEmpty() }?.let { acc.put("id", it) }
                    val function = piece.optJSONObject("function") ?: continue
                    function.optString("name").takeIf { it.isNotEmpty() }?.let { acc.put("name", it) }
                    function.optString("arguments").takeIf { it.isNotEmpty() }?.let {
                        acc.put("arguments", acc.getString("arguments") + it)
                    }
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // 用户撤销必须立刻传播，不能被当成「流失败」再回退请求。
            throw cancel
        } catch (error: Throwable) {
            // 流本身失败时按未收到处理，下面回退一次非流式请求。
        }
        if (failed) return LoopReply("", null, error = true)
        if (received) return LoopReply(text.toString(), assemble(calls))
        val response = transport.complete(endpoint, apiKey, body(messages, stream = false))
        val message = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: return LoopReply("", null, error = true)
        return LoopReply(message.optString("content").orEmpty(), message.optJSONArray("tool_calls"))
    }

    /** 把流式分片拼成 OpenAI 的工具调用数组；没有调用时返回 null。 */
    private fun assemble(calls: Map<Int, JSONObject>): JSONArray? {
        if (calls.isEmpty()) return null
        return JSONArray().apply {
            for (acc in calls.values) {
                val name = acc.optString("name")
                if (name.isEmpty()) continue
                put(JSONObject()
                    .put("id", acc.optString("id").ifEmpty { name })
                    .put("type", "function")
                    .put("function", JSONObject().put("name", name).put("arguments", acc.optString("arguments"))))
            }
        }
    }

    private fun body(messages: JSONArray, stream: Boolean): JSONObject {
        val body = JSONObject().put("model", model).put("temperature", 0).put("messages", messages)
        if (declarations.isNotEmpty()) {
            body.put("tools", JSONArray().apply {
                for (declaration in declarations) {
                    put(JSONObject().put("type", "function").put("function", AssistantOutbound.function(declaration)))
                }
            })
        }
        body.put("stream", stream)
        // 只有脱敏后的副本出站；原始 messages 留在本机供工具执行。
        val protected = redaction.protect(body)
        AssistantOutbound.validate(protected)
        return protected
    }
}
