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

/** 历史与系统提示由调用方决定，只有完整的模型响应才能驱动下一次本地查询。 */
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
    /**
     * 用户本轮明确同意按原样发送的输入。原话只作为单独一条 user 消息追加在受控上下文之后：
     * 不并入 prompt、不写进历史或工具结果，也不靠比较文本猜测来源。
     */
    private val rawQuestion: String? = null,
    /** 用户本次勾选允许发送的账单字段；同样只在这一问里原样出现。 */
    private val evidenceText: String? = null,
    private val answerStyle: () -> String = { "" },
) {
    private val endpoint = baseUrl.trimEnd('/') + "/chat/completions"

    suspend fun run(system: String, prompt: String): LoopOutcome {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
        // 只有原话的一轮不再补一条空 user 消息，避免服务端把空内容当成坏请求。
        if (prompt.isNotBlank()) messages.put(JSONObject().put("role", "user").put("content", prompt))
        // 原话和本次勾选的证据都按位置标记：只跳过这两条，上下文、工具结果与模型回放照常受保护。
        val rawIndexes = listOfNotNull(rawQuestion, evidenceText)
            .filter(String::isNotBlank)
            .map { text ->
                messages.put(JSONObject().put("role", "user").put("content", text))
                messages.length() - 1
            }
            .toSet()
        var rounds = 0
        var feedbackSent = false
        val trace = JSONArray()
        while (rounds < maxRounds) {
            rounds++
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val reply = try {
                transport.readReply(endpoint, apiKey, true, declarations, { stream -> body(messages, stream, rawIndexes) }, onDelta)
            } catch (error: AssistantReplyException) {
                return LoopOutcome("", error.message, tools = trace)
            } catch (_: AssistantServiceException) {
                return LoopOutcome("", "模型服务返回错误", tools = trace)
            }
            if (reply.calls.isEmpty()) {
                if (!feedbackSent) {
                    val feedback = completionFeedback()
                    if (feedback != null) {
                        feedbackSent = true
                        val first = messages.getJSONObject(0)
                        first.put("content", first.getString("content") + "\n" + feedback)
                        continue
                    }
                }
                return LoopOutcome(reply.text, null, tools = trace)
            }
            // 一批里只要有未声明工具，整批都不能分发或展示随附的成功话术。
            if (reply.calls.any { call -> declarations.none { it.name == call.name } }) {
                return LoopOutcome("未执行任何修改。", null, unsupportedTool = true, tools = trace)
            }
            messages.put(reply.message())
            for (call in reply.calls) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val name = call.name
                val tool = tools.firstOrNull { it.name == name }
                val started = System.currentTimeMillis()
                val outcome = tool?.let { runCatching { it.invoke(call.args.orEmpty()) }.getOrNull() }
                val payload = outcome as? Map<*, *> ?: mapOf("status" to "unsupported")
                trace.put(JSONObject().put("name", name)
                    .put("ms", System.currentTimeMillis() - started)
                    .put("status", payload["status"] as? String ?: "unavailable"))
                // 本机工具输出先按允许字段投影，再按原调用标识回放。
                // 投影返回的是 Map，必须按 Map 重建 JSON；Map.toString() 不是 JSON，解析会抛异常。
                // 这里拿到的是本机工具已经投影过的摘要，金额已按真实计数扣过，不能再二次扣减。
                val replay = AssistantOutbound.toolPayload(
                    name, payload["status"] as? String,
                    (payload["summary"] as? Map<*, *>)?.let { JSONObject(it) },
                    payload["message"] as? String, requiredMetric,
                    (payload["feedbackCode"] as? Number)?.toInt(),
                    (payload["needsConfirmation"] as? Boolean) == true,
                    localProjection = true,
                )
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.id)
                    .put("content", JSONObject(replay).toString()))
            }
        }
        return LoopOutcome("", "查询步骤太多，换个更具体的问法试试", tools = trace)
    }

    private fun body(messages: JSONArray, stream: Boolean, rawIndexes: Set<Int>): JSONObject {
        val body = JSONObject().put("model", model).put("temperature", 0).put("messages", messages)
        if (declarations.isNotEmpty()) {
            body.put("tools", JSONArray().apply {
                for (declaration in declarations) {
                    put(JSONObject().put("type", "function").put("function", AssistantOutbound.function(declaration)))
                }
            })
        }
        body.put("stream", stream)
        val protected = redaction.protect(body, rawIndexes)
        // 回答风格只在查询工具确实带回结果后发送，重试时重新读取开关。
        if ((0 until messages.length()).any { messages.getJSONObject(it).optString("role") == "tool" }) {
            val style = when (answerStyle()) {
                "brief" -> "回答偏好：先给结论，正文尽量简短。"
                "detailed" -> "回答偏好：说明结论、期间和已知依据。"
                else -> ""
            }
            if (style.isNotEmpty()) protected.getJSONArray("messages").getJSONObject(0).apply {
                put("content", getString("content") + "\n" + style)
            }
        }
        AssistantOutbound.validate(protected)
        return protected
    }
}
