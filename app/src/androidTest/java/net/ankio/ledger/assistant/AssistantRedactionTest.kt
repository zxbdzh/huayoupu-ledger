package net.ankio.ledger.assistant

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantRedactionTest {
    @Test
    fun masksKnownNumbersAndRestoresOnlyCurrentRound() = AssistantRedaction().use { first ->
        // 分段构造合成号码，测试格式而不是借用真实身份数据。
        val sensitive = listOf(
            "张三", "000-1234-5678", "000000" + "20000101" + "000X",
            "0000-1234-5678-9000", "虚构市云杉路12号",
            "000.1234.5678", "0000．1234．5678．9000", "000。1234。5678",
        )
        val source = (sensitive + listOf("2026-11-30", "1234.50", "¥1,234.50", "虚构市云杉路12号，版本 1.2.3")).joinToString("；")
        val masked = first.mask(source)
        sensitive.forEach { assertFalse(masked.contains(it)) }
        assertTrue(masked.contains("2026-11-30"))
        assertTrue(masked.contains("1234.50"))
        assertTrue(masked.contains("¥1,234.50"))
        assertFalse(masked.contains("虚构市云杉路12号"))
        assertTrue(masked.contains("1.2.3"))
        assertEquals(source, first.restore(masked))
        AssistantRedaction().use { other ->
            assertTrue(other.restore(masked).contains("未识别的遮盖内容"))
            val incomplete = other.restoreArguments(mapOf("keyword" to masked))
            assertNull(incomplete)
        }
    }

    @Test
    fun masksCompactHistoricalDateAndChineseAmountSuffix() = AssistantRedaction().use { redaction ->
        val masked = redaction.maskHistory("查10-12的交通，超过500元")
        assertFalse(masked.contains("10-12"))
        assertFalse(masked.contains("500元"))
        assertEquals("查10-12的交通，超过500元", redaction.restore(masked))
    }

    @Test
    fun protectsStructuredMessagesAndJsonParameterValues() = AssistantRedaction().use { redaction ->
        val name = "张三"
        val phone = "000" + "12345678"
        val function = JSONObject().put("name", "ledger_summary").put("arguments", JSONObject()
            .put("account", "张三").put("from", "2026-11-01").put("amountMax", 9999)
            .put("amountMin", phone.toLong()).toString())
        val call = JSONObject().put("id", "syntheticPrivateName").put("type", "function").put("function", function)
        val body = JSONObject().put("messages", JSONArray()
            .put(JSONObject().put("role", "user").put("content", "账户 $name，上月餐饮"))
            .put(JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray().put(call)))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "syntheticPrivateName")
                .put("content", JSONObject().put("status", "invalid_filter").put("message", "$phone 未找到").toString())))
        val messages = redaction.protect(body).getJSONArray("messages")
        assertFalse(messages.toString().contains("privateName"))
        assertFalse(messages.toString().contains(phone))
        val sentCall = messages.getJSONObject(1).getJSONArray("tool_calls").getJSONObject(0)
        assertEquals(sentCall.getString("id"), messages.getJSONObject(2).getString("tool_call_id"))
        val sent = JSONObject(sentCall.getJSONObject("function").getString("arguments"))
        assertTrue(sent.getString("account").startsWith("[[private_"))
        assertFalse(sent.has("amountMin"))
        assertEquals(9999, sent.getInt("amountMax"))
        val restored = redaction.restoreArguments(sent.keys().asSequence().associateWith { sent.get(it) })!!
        assertEquals(name, restored.getString("account"))
        assertEquals("2026-11-01", restored.getString("from"))
    }

    @Test
    fun rejectsUnknownJsonKeysAndPreservesParallelCallIds() = AssistantRedaction().use { redaction ->
        val name = "张三"
        val unknownKey = JSONObject().put("account", name).put("unknown_filter", name).toString()
        val bad = JSONObject().put("messages", JSONArray()
            .put(JSONObject().put("role", "user").put("content", "请查上月餐饮"))
            .put(JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray().put(
                JSONObject().put("id", "call_1").put("type", "function")
                    .put("function", JSONObject().put("name", "ledger_summary").put("arguments", unknownKey))
            ))))
        // 未知字段可能夹带私密内容：回放时直接丢弃，既不写回模型请求也不中断整轮。
        val projectedBad = redaction.protect(bad).getJSONArray("messages")
        val replayArgs = projectedBad.getJSONObject(1).getJSONArray("tool_calls")
            .getJSONObject(0).getJSONObject("function").getString("arguments")
        assertFalse(replayArgs.contains("unknown_filter"))
        assertFalse(replayArgs.contains(name))

        val assistant = JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray().put(
            JSONObject().put("id", "call_same").put("type", "function")
                .put("function", JSONObject().put("name", "ledger_summary").put("arguments", "{}"))
        ))
        val tool = JSONObject().put("role", "tool").put("tool_call_id", "call_same")
            .put("content", "{\"status\":\"ok\"}")
        val grouped = JSONObject().put("messages", JSONArray()
            .put(JSONObject().put("role", "user").put("content", "上月餐饮"))
            .put(assistant).put(JSONObject(assistant.toString()))
            .put(tool).put(JSONObject(tool.toString())))
        val projected = redaction.protect(grouped).getJSONArray("messages")
        assertEquals(listOf("call_0", "call_1"), (1..2).map {
            projected.getJSONObject(it).getJSONArray("tool_calls").getJSONObject(0).getString("id")
        })
        assertEquals("call_0", projected.getJSONObject(3).getString("tool_call_id"))
        assertEquals("call_1", projected.getJSONObject(4).getString("tool_call_id"))
    }

    @Test
    fun directNonStreamingRequestMasksInputAndDoesNotForwardServiceError() = runBlocking {
        AssistantRedaction().use { redaction ->
            val name = "张三"
            val phone = "０００" + "　１２３４–５６７８"
            val transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    assertFalse(body.getBoolean("stream"))
                    val content = body.getJSONArray("messages").getJSONObject(0).getString("content")
                    assertFalse(content.contains(name))
                    assertFalse(content.contains(phone))
                    assertTrue(content.startsWith("上月餐饮合计"))
                    assertTrue(content.contains("[[private_"))
                    return JSONObject().put("error", JSONObject().put("message", "回显：$name $phone"))
                }
            }
            val model = AssistantModel(transport, "https://example.test/v1", "test", "test", emptyList(), redaction)
            val request = LlmRequest(contents = listOf(Content(role = "user", parts = listOf(Part(text = "上月餐饮合计：$name；$phone")))))
            assertEquals("模型服务返回错误", model.generateContent(request, stream = false).single().errorMessage)
        }
    }

    @Test
    fun streamErrorDoesNotLeakServiceMessageAndEmptyStreamFallsBackOnce() = runBlocking {
        AssistantRedaction().use { redaction ->
            var calls = 0
            var streams = 0
            val person = "李四"
            val transport = object : AssistantTransport {
                override fun stream(url: String, apiKey: String, body: JSONObject) = kotlinx.coroutines.flow.flow {
                    streams++
                    assertFalse(body.toString().contains(person))
                    assertTrue(body.toString().contains("[[private_"))
                    if (streams == 1) emit(JSONObject().put("error", JSONObject().put("message", "上游回显 $person")))
                }
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    calls++
                    assertFalse(body.toString().contains("李四"))
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
                        JSONObject().put("role", "assistant").put("content", "重试成功"))))
                }
            }
            val model = AssistantModel(transport, "https://example.test/v1", "test", "test", emptyList(), redaction)
            fun request() = LlmRequest(contents = listOf(Content(role = "user", parts = listOf(Part(text = "查询 $person")))))
            val failed = model.generateContent(request(), stream = true).single()
            assertEquals("模型服务返回错误", failed.errorMessage)
            val fallback = model.generateContent(request(), stream = true).single()
            assertEquals("重试成功", fallback.content!!.parts.single().text)
            assertEquals(2, streams)
            assertEquals(1, calls)
        }
    }

    @Test
    fun unknownAndForgedPlaceholdersNeverBecomeLocalValues() = AssistantRedaction().use { redaction ->
        redaction.mask("李四")
        assertEquals("[未识别的遮盖内容]", redaction.mask("[[private_fake_1]]"))
        assertEquals("[未识别的遮盖内容]", redaction.restore("[[private_previous_generation_0]]"))
        assertNull(redaction.restoreArguments(mapOf("account" to "[[private_fake_1]]")))
    }
    /** 只读查询只在服务端 5xx 与连接中断时重试；认证、限流和协议错误不重试。 */
    @Test
    fun retryOnlyCoversServerAndConnectionFailures() {
        assertTrue(retryableFailure(AssistantHttpException(502)))
        assertTrue(retryableFailure(java.net.SocketTimeoutException("timeout")))
        assertFalse(retryableFailure(AssistantHttpException(401)))
        assertFalse(retryableFailure(AssistantHttpException(429)))
        assertFalse(retryableFailure(AssistantProtocolException("bad")))
    }
}
