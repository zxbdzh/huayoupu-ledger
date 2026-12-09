package net.ankio.ledger.assistant

import com.google.adk.kt.types.FunctionDeclaration
import org.json.JSONArray
import org.json.JSONObject

/** 一轮模型运行的收尾结果；文本与错误互斥。 */
internal class LoopOutcome(val text: String, val error: String?)

/** 与具体 agent 框架无关的工具入口，执行逻辑由调用方注入。 */
internal class LoopTool(val name: String, private val block: suspend (Map<String, Any?>) -> Any) {
    suspend fun invoke(args: Map<String, Any?>): Any = block(args)
}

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
) {
    suspend fun run(system: String, prompt: String): LoopOutcome {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", prompt))
        var rounds = 0
        var feedbackSent = false
        while (rounds < maxRounds) {
            rounds++
            val response = request(messages)
            val message = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: return LoopOutcome("", "模型没有返回结果")
            val content = message.optString("content").orEmpty()
            val calls = message.optJSONArray("tool_calls")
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
                return LoopOutcome(content, null)
            }
            val declared = declarations.map { it.name }.toSet()
            if ((0 until calls.length()).any { calls.getJSONObject(it).optJSONObject("function")?.optString("name") !in declared }) {
                // 模型试图调用未声明工具时，整条响应按写入拒绝处理，不把非法调用带进后续请求。
                return LoopOutcome("未执行任何修改。", null)
            }
            messages.put(JSONObject().put("role", "assistant").put("content", content).put("tool_calls", calls))
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                val function = call.optJSONObject("function") ?: continue
                val name = function.optString("name")
                val args = runCatching { JSONObject(function.optString("arguments")) }.getOrDefault(JSONObject())
                val tool = tools.firstOrNull { it.name == name }
                // 工具内部已做越界校验与投影；任何异常都按不可用回给模型，不中断整轮。
                val outcome = tool?.let { t ->
                    runCatching { t.invoke(args.keys().asSequence().associateWith { key -> args.get(key) }) }.getOrNull()
                }
                val payload = outcome as? Map<*, *> ?: mapOf("status" to "unsupported")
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
        return LoopOutcome("", "查询步骤太多，换个更具体的问法试试")
    }

    private suspend fun request(messages: JSONArray): JSONObject {
        val body = JSONObject().put("model", model).put("temperature", 0).put("messages", messages)
        if (declarations.isNotEmpty()) {
            body.put("tools", JSONArray().apply {
                for (declaration in declarations) {
                    put(JSONObject().put("type", "function").put("function", AssistantOutbound.function(declaration)))
                }
            })
        }
        body.put("stream", false)
        // 只有脱敏后的副本出站；原始 messages 留在本机供工具执行。
        val protected = redaction.protect(body)
        AssistantOutbound.validate(protected)
        return transport.complete(baseUrl, apiKey, protected)
    }
}
