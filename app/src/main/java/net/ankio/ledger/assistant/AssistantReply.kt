package net.ankio.ledger.assistant

import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Type
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.firstOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal class AssistantReplyException(message: String) : Exception(message)
private const val INTERRUPTED = "模型回复中断，请重试"
private const val BAD_CALL = "模型返回的工具参数无效，请重试"

// 仅由传输层遇到 SSE 的 [DONE] 行时发送；上游 JSON 分片不能伪装成这个对象。
internal val streamDone = JSONObject()

internal data class AssistantReply(val text: String, val calls: List<FunctionCall>) {
    fun message() = JSONObject().put("role", "assistant").put("content", text).put("tool_calls", JSONArray().apply {
        for (call in calls) put(JSONObject().put("id", call.id).put("type", "function")
            .put("function", JSONObject().put("name", call.name).put("arguments", JSONObject(call.args).toString())))
    })
}

private fun checkFinish(choice: JSONObject?): String? {
    if (choice == null || choice.isNull("finish_reason")) return null
    val reason = choice.optString("finish_reason")
    if (reason !in setOf("stop", "tool_calls")) throw AssistantReplyException(INTERRUPTED)
    return reason
}

/** 只在明确结束后交付整批调用。空流可回退，已经开始的响应不能自动重放。 */
internal suspend fun AssistantTransport.readReply(
    url: String, apiKey: String, stream: Boolean, declarations: List<FunctionDeclaration>,
    body: (Boolean) -> JSONObject, onDelta: (String) -> Unit = {},
): AssistantReply {
    if (stream) {
        val text = StringBuilder()
        val drafts = sortedMapOf<Int, CallDraft>()
        var sawFrame = false
        val request = body(true)
        val terminal = try {
            stream(url, apiKey, request).firstOrNull { frame ->
                if (frame === streamDone) return@firstOrNull true
                sawFrame = true
                if (frame.has("error")) throw AssistantServiceException()
                val choice = frame.optJSONArray("choices")?.optJSONObject(0) ?: return@firstOrNull false
                val finish = checkFinish(choice)
                val delta = choice.optJSONObject("delta")
                (delta?.opt("content") as? String)?.takeIf(String::isNotEmpty)?.let {
                    text.append(it)
                    onDelta(text.toString())
                }
                delta?.toolCalls()?.let { parts ->
                    for (i in 0 until parts.length()) {
                        val piece = parts.optJSONObject(i) ?: throw AssistantReplyException(BAD_CALL)
                        val index = if (!piece.has("index")) i else piece.opt("index") as? Int
                        if (index == null || index < 0) throw AssistantReplyException(BAD_CALL)
                        drafts.getOrPut(index) { CallDraft() }.append(piece)
                    }
                }
                if (finish == "tool_calls" && drafts.isEmpty()) throw AssistantReplyException(BAD_CALL)
                finish != null
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            if (sawFrame) throw AssistantReplyException(INTERRUPTED)
            null
        } catch (error: AssistantHttpException) {
            // 服务可能只支持普通请求；仅在一帧都未收到时沿用原有回退。
            if (sawFrame) throw error
            null
        }
        if (sawFrame && terminal == null) throw AssistantReplyException(INTERRUPTED)
        if (text.isNotEmpty() || drafts.isNotEmpty()) {
            return AssistantReply(text.toString(), drafts.values.map { it.toCall(declarations) })
        }
    }
    val raw = complete(url, apiKey, body(false))
    if (raw.has("error")) throw AssistantServiceException()
    val choice = raw.optJSONArray("choices")?.optJSONObject(0) ?: throw AssistantReplyException(INTERRUPTED)
    val finish = checkFinish(choice)
    val message = choice.optJSONObject("message") ?: throw AssistantReplyException(INTERRUPTED)
    val calls = message.toolCalls() ?: JSONArray()
    if (finish == "tool_calls" && calls.length() == 0) throw AssistantReplyException(BAD_CALL)
    return AssistantReply(message.opt("content") as? String ?: "", (0 until calls.length()).map { index ->
        val call = calls.optJSONObject(index) ?: throw AssistantReplyException(BAD_CALL)
        CallDraft().apply { append(call) }.toCall(declarations)
    })
}

private fun JSONObject.toolCalls(): JSONArray? = if (isNull("tool_calls")) null else
    optJSONArray("tool_calls") ?: throw AssistantReplyException(BAD_CALL)

private class CallDraft {
    private var id: String? = null
    private var name = ""
    private val arguments = StringBuilder()

    fun append(piece: JSONObject) {
        (piece.opt("id") as? String)?.takeIf(String::isNotBlank)?.let {
            if (id != null && id != it) throw AssistantReplyException(BAD_CALL)
            id = it
        }
        if (!piece.isNull("type") && piece.optString("type") != "function") throw AssistantReplyException(BAD_CALL)
        if (piece.isNull("function")) return
        val function = piece.optJSONObject("function") ?: throw AssistantReplyException(BAD_CALL)
        (function.opt("name") as? String)?.takeIf(String::isNotBlank)?.let {
            if (name.isNotEmpty() && name != it) throw AssistantReplyException(BAD_CALL)
            name = it
        }
        if (!function.has("arguments")) return
        val fragment = function.opt("arguments") as? String ?: throw AssistantReplyException(BAD_CALL)
        // 少数服务商重发完整参数对象；保留原有累计分片兼容，最终仍需严格校验。
        if (fragment.startsWith('{') && arguments.isNotEmpty() && parseAssistantObject(arguments.toString()) != null) {
            arguments.clear()
        }
        arguments.append(fragment)
    }

    fun toCall(declarations: List<FunctionDeclaration>): FunctionCall {
        if (name.isBlank()) throw AssistantReplyException(BAD_CALL)
        val args = parseAssistantObject(arguments.toString()) ?: throw AssistantReplyException(BAD_CALL)
        val declaration = declarations.firstOrNull { it.name == name }
        if (declaration != null) validateArgumentTypes(args, declaration)
        return FunctionCall(name = name, id = id ?: name, args = args.keys().asSequence().associateWith { args.get(it) })
    }
}

// Android 的 JSONObject 接受部分非标准写法和尾随文本，先严格校验整个文档。
private val wireJson = GsonBuilder().setStrictness(Strictness.STRICT).create()
internal fun parseAssistantObject(text: String): JSONObject? = try {
    wireJson.fromJson(text, JsonObject::class.java)?.let { JSONObject(text) }
} catch (_: JsonParseException) {
    null
} catch (_: org.json.JSONException) {
    null
}

private fun validateArgumentTypes(args: JSONObject, declaration: FunctionDeclaration) {
    val schema = declaration.parameters
    if (schema?.required.orEmpty().any { !args.has(it) }) throw AssistantReplyException(BAD_CALL)
    for (key in args.keys()) {
        val field = schema?.properties?.get(key) ?: throw AssistantReplyException(BAD_CALL)
        val value = args.get(key)
        // 这三个展示参数有既有纠错流程；分组和排序可重试，统计口径由本机原问校正。
        val handledByQuery = key == "groupBy" || key == "sort" || key == "metric"
        val valid = when (field.type) {
            Type.STRING -> value is String && (field.enum.isNullOrEmpty() || value in field.enum.orEmpty() ||
                handledByQuery || key == "direction" && value.lowercase() in setOf("expense", "income", "both", ""))
            Type.BOOLEAN -> value is Boolean
            Type.INTEGER -> value is Int || value is Long
            Type.ARRAY -> value is JSONArray && (0 until value.length()).all { value.opt(it) is String } ||
                key == "exclude" && value is String // 已支持的单个排除词简写
            else -> false
        }
        if (!valid) throw AssistantReplyException(BAD_CALL)
    }
}
