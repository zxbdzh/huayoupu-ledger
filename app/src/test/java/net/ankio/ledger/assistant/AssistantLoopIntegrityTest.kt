package net.ankio.ledger.assistant

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class AssistantLoopIntegrityTest {
    private fun call(arguments: Any?, id: String = "call_1") = JSONObject().put("id", id)
        .put("type", "function").put("function", JSONObject().put("name", "ledger_summary").put("arguments", arguments))

    private fun message(vararg calls: JSONObject) = JSONObject().put("tool_calls", JSONArray(calls.toList()))
    private fun choice(field: String, content: JSONObject, finish: String? = null) = JSONObject().put("choices",
        JSONArray().put(JSONObject().put(field, content).put("finish_reason", finish)))

    private inner class Scenario {
        val executed = mutableListOf<Map<String, Any?>>()
        var fallbacks = 0
        var firstStream: Flow<JSONObject> = emptyFlow()
        var firstComplete: JSONObject = choice("message", JSONObject().put("content", "完成"))
        val transport = object : AssistantTransport {
            override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> =
                if (body.getJSONArray("messages").length() == 2) firstStream else flow {
                    emit(choice("delta", JSONObject().put("content", "完成"), "stop"))
                }

            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                fallbacks++
                return firstComplete
            }
        }

        fun run() = runBlocking {
            AssistantRedaction().use { redaction ->
                val tool = LoopTool("ledger_summary") { args -> executed += args; mapOf("status" to "ok") }
                AssistantLoop(transport, "https://example.test", "test", "test", listOf(tool),
                    AssistantTools.declarations(), redaction, 4, "amount").run("查账", "本月支出")
            }
        }
    }

    @Test fun partialStreamNeverDispatchesOrReplaysEvenWhenArgumentsLookComplete() {
        for (ioFailure in listOf(false, true)) {
            val scenario = Scenario()
            scenario.firstStream = flow {
                emit(choice("delta", message(call("{}"))))
                if (ioFailure) throw IOException("fake interruption")
            }
            val outcome = scenario.run()
            assertTrue("executed=${scenario.executed}", scenario.executed.isEmpty())
            assertEquals(0, scenario.fallbacks)
            assertNotNull(outcome.error)
        }
    }

    @Test fun partialTextIsNotAFinalAnswer() {
        val scenario = Scenario()
        scenario.firstStream = flow { emit(choice("delta", JSONObject().put("content", "合计"))) }
        val outcome = scenario.run()
        assertNotNull(outcome.error)
        assertEquals("", outcome.text)
        assertEquals(0, scenario.fallbacks)
    }

    @Test fun truncatedOrFilteredFinishRejectsEvenValidCalls() {
        for (reason in listOf("length", "content_filter")) {
            val scenario = Scenario()
            scenario.firstStream = flow { emit(choice("delta", message(call("{}")), reason)) }
            assertNotNull(scenario.run().error)
            assertTrue(scenario.executed.isEmpty())
            assertEquals(0, scenario.fallbacks)
        }
    }

    @Test fun validatesTheEntireBatchBeforeRunningAnyTool() {
        val badArgs = listOf(null, JSONObject.NULL, "", "{", "[]", "{} trailing", "{unquoted:1}",
            "{\"period\":last_month}", "{\"period\":'last_month'}", "{\"period\":\"last\nmonth\"}", "{\"days\":01}",
            "{\"typo\":true}", "{\"days\":\"2\"}", "{\"direction\":42}", "{\"direction\":\"sideways\"}", "{\"tags\":[1]}")
        for (stream in listOf(true, false)) for (bad in badArgs) {
            val scenario = Scenario()
            val batch = message(call("{}"), call(bad, "call_2"))
            if (stream) scenario.firstStream = flow { emit(choice("delta", batch, "tool_calls")) }
            else scenario.firstComplete = choice("message", batch, "tool_calls")
            val outcome = scenario.run()
            assertTrue("stream=$stream bad=$bad executed=${scenario.executed}", scenario.executed.isEmpty())
            assertNotNull(outcome.error)
            assertEquals(if (stream) 0 else 1, scenario.fallbacks)
        }
    }

    @Test fun validFragmentsAndAnExplicitEmptyObjectExecuteExactlyOnce() {
        val scenario = Scenario()
        scenario.firstStream = flow {
            emit(choice("delta", message(call("{\"period\":"))))
            val fragment = JSONObject().put("index", 0).put("function", JSONObject().put("arguments", "\"last_month\"}"))
            emit(choice("delta", message(fragment), "tool_calls"))
        }
        assertNull(scenario.run().error)
        assertEquals(listOf(mapOf("period" to "last_month")), scenario.executed)
        assertEquals(0, scenario.fallbacks)

        val fallback = Scenario()
        fallback.firstComplete = choice("message", message(call("{}")))
        assertNull(fallback.run().error)
        assertEquals(listOf(emptyMap<String, Any?>()), fallback.executed)
        assertEquals(1, fallback.fallbacks)
    }

    /** 走真实 HTTP 读取循环，确保网络 EOF 和服务端明确的结束符在传输层也可区分。 */
    @Test fun httpRecognizesDoneAndFinishReasonButRejectsEofOrCorruptFrames() = runBlocking {
        val frame = "data: ${choice("delta", message(call("{}")))}\n\n"
        val usage = "data: {\"choices\":[],\"usage\":{}}\n\n"
        val finish = "data: ${choice("delta", JSONObject(), "tool_calls")}\n\n"
        val done = "data: [DONE]\n\n"
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val cases = linkedMapOf("done" to (frame + usage + done), "finish" to (frame + finish),
            "eof" to frame, "corrupt" to (frame + "data: {bad\n\n" + done))
        server.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path.removePrefix("/")
                requests += path
                val payload = cases.getValue(path).toByteArray()
                it.responseHeaders.add("Content-Type", "text/event-stream")
                it.sendResponseHeaders(200, payload.size.toLong())
                it.responseBody.write(payload)
            }
        }
        server.start()
        try {
            val transport = HttpAssistantTransport(2_000)
            for (path in cases.keys) {
                val result = runCatching { transport.readReply("http://127.0.0.1:${server.address.port}/$path", "test",
                    true, AssistantTools.declarations(), { JSONObject().put("stream", it) }) }
                if (path == "done" || path == "finish") assertEquals("ledger_summary", result.getOrThrow().calls.single().name)
                else assertTrue("$path: $result", result.exceptionOrNull() is AssistantReplyException)
            }
            assertEquals(cases.keys.toList(), requests.toList())
        } finally {
            server.stop(0)
        }
    }

    @Test fun nonStreamLengthAndBusinessErrorsAreNotSuccessfulReplies() {
        val scenario = Scenario()
        scenario.firstComplete = choice("message", message(call("{}")), "length")
        assertNotNull(scenario.run().error)
        assertTrue(scenario.executed.isEmpty())
        val serviceError = Scenario()
        serviceError.firstStream = flow { emit(JSONObject().put("error", "原始上游正文")) }
        assertEquals("模型服务返回错误", serviceError.run().error)
        assertEquals(0, serviceError.fallbacks)
    }

    @Test fun cancellationDoesNotSendAFallback() {
        val scenario = Scenario()
        scenario.firstStream = flow { throw CancellationException() }
        assertThrows(CancellationException::class.java) { scenario.run() }
        assertEquals(0, scenario.fallbacks)
    }
}
