package net.ankio.ledger.assistant

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 出站范围的回归：原话授权、历史与工具隔离、单笔金额不可反推、撤权后不再重试。
 * 全部使用合成账本与假传输，不访问真实模型服务。
 */
class AssistantOutboundScopeTest {
    // 合成原话：含长号码，默认必须被遮盖，只有显式参数才按原样出站。
    private val raw = "上个月在朝阳区 6222021234567890 花了多少"

    private class FakeTransport(private val replies: List<JSONObject>) : AssistantTransport {
        val requests = CopyOnWriteArrayList<JSONObject>()
        private val calls = AtomicInteger()

        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            requests += JSONObject(body.toString())
            return replies[minOf(calls.getAndIncrement(), replies.lastIndex)]
        }
    }

    private fun toolCall(name: String = "ledger_summary") = JSONObject().put("choices", JSONArray().put(JSONObject()
        .put("message", JSONObject().put("content", "").put("tool_calls", JSONArray().put(JSONObject()
            .put("id", "call_1").put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", "{}")))))
        .put("finish_reason", "tool_calls")))

    private fun answer(text: String) = JSONObject().put("choices",
        JSONArray().put(JSONObject().put("message", JSONObject().put("content", text)).put("finish_reason", "stop")))

    private fun summaryCard(expenseCount: Int, incomeCount: Int = 0) = mapOf<String, Any>(
        "kind" to "summary", "from" to "2026-11-01", "through" to "2026-11-30",
        "direction" to "EXPENSE", "metric" to "both",
        "totals" to mapOf(
            "income" to 0L, "expense" to 12345L, "balance" to -12345L,
            "incomeCount" to incomeCount, "expenseCount" to expenseCount,
        ),
    )

    /**
     * 走一轮「模型调用工具 → 模型收尾」，返回真实出站请求。
     * 工具先按真实链路投影一次，loop 再回放一次，才能复现「第二次投影」。
     */
    private fun runQuestion(
        transport: AssistantTransport,
        rawQuestion: String?,
        card: Map<String, Any> = summaryCard(expenseCount = 2),
        metric: String = "amount",
    ): LoopOutcome = AssistantRedaction().use { redaction ->
        // 受控上下文沿用既有遮盖路径；原话只能通过显式参数出现。
        val prompt = redaction.mask(raw)
        val tool = LoopTool("ledger_summary") {
            AssistantOutbound.toolPayload("ledger_summary", "ok", JSONObject(card), requiredMetric = metric)
        }
        runBlocking {
            AssistantLoop(
                transport, "https://example.test/v1", "test", "test", listOf(tool),
                AssistantTools.declarations(), redaction, 4, metric, rawQuestion = rawQuestion,
            ).run("系统", prompt)
        }
    }

    private fun messagesOf(request: JSONObject): List<JSONObject> {
        val messages = request.getJSONArray("messages")
        return (0 until messages.length()).map(messages::getJSONObject)
    }

    private fun summaryOf(payload: Map<String, Any>): JSONObject =
        JSONObject(payload.getValue("summary") as Map<*, *>)

    @Test
    fun rawQuestionIsASeparateUserMessageAndNeverReplacesProtectedContext() {
        val transport = FakeTransport(listOf(toolCall(), answer("查到了")))
        val outcome = runQuestion(transport, raw)
        assertNull(outcome.error)
        assertEquals(2, transport.requests.size)
        for ((index, request) in transport.requests.withIndex()) {
            val messages = messagesOf(request)
            // 原话每轮只出现一次，且是固定位置的独立 user 消息，不并入上下文。
            assertEquals("request $index", 1, messages.count { it.optString("content") == raw })
            assertEquals("request $index", "user", messages[2].getString("role"))
            assertEquals("request $index", raw, messages[2].getString("content"))
            // 上下文提示仍然整体遮盖，模型不会因为附带了原话而看到未遮盖的历史。
            val context = messages[1]
            assertEquals("user", context.getString("role"))
            assertNotEquals(raw, context.getString("content"))
            assertTrue(context.getString("content"), context.getString("content").contains("[[private_"))
            // 工具回放只带受控统计字段，原话不会从工具结果绕回来。
            val tools = messages.filter { it.optString("role") == "tool" }
            assertEquals("request $index", if (index == 0) 0 else 1, tools.size)
            tools.forEach {
                assertFalse(it.getString("content").contains(raw))
                assertTrue(it.getString("content"), it.getString("content").contains("\"status\":\"ok\""))
            }
        }
    }

    @Test
    fun withoutExplicitConsentNothingIsSentVerbatim() {
        val transport = FakeTransport(listOf(toolCall(), answer("查到了")))
        runQuestion(transport, null)
        val bodies = transport.requests.joinToString("\n") { it.toString() }
        assertFalse(bodies, bodies.contains(raw))
        assertFalse(bodies, bodies.contains("6222021234567890"))
        assertTrue(bodies, bodies.contains("[[private_"))
        assertEquals(2, messagesOf(transport.requests[0]).size)
    }

    @Test
    fun blankRawQuestionIsIgnoredLikeNoConsent() {
        val transport = FakeTransport(listOf(answer("直接回答")))
        runQuestion(transport, "   ")
        assertEquals(2, messagesOf(transport.requests.single()).size)
        assertFalse(transport.requests.single().toString().contains(raw))
    }

    /** 本机已投影过的摘要回放时不能再按「缺少笔数」二次扣减，也不能把单笔金额带回来。 */
    @Test
    fun trustedReplayKeepsSafeSumsAndDropsSingleTransactionAmounts() {
        // 两笔的汇总：第一次投影放行金额，第二次回放必须原样保留。
        val two = FakeTransport(listOf(toolCall(), answer("查到了")))
        runQuestion(two, raw, summaryCard(expenseCount = 2))
        val twoTool = messagesOf(two.requests[1]).single { it.optString("role") == "tool" }
        assertEquals(12345L, JSONObject(twoTool.getString("content"))
            .getJSONObject("summary").getJSONObject("totals").getLong("expense"))
        assertTrue(AssistantOutbound.carriesNumbers(
            AssistantOutbound.toolPayload("ledger_summary", "ok", JSONObject(summaryCard(expenseCount = 2))),
        ))

        // 一笔的汇总：第一次投影就只剩 kind 与期间，回放同样不带金额，也不算「有摘要」。
        val one = FakeTransport(listOf(toolCall(), answer("查到了")))
        runQuestion(one, raw, summaryCard(expenseCount = 1))
        val oneSummary = JSONObject(messagesOf(one.requests[1]).single { it.optString("role") == "tool" }
            .getString("content")).getJSONObject("summary")
        assertEquals("summary", oneSummary.getString("kind"))
        assertEquals("2026-11-01", oneSummary.getString("from"))
        assertFalse(oneSummary.has("totals"))
        assertFalse(AssistantOutbound.carriesNumbers(
            AssistantOutbound.toolPayload("ledger_summary", "ok", JSONObject(summaryCard(expenseCount = 1))),
        ))
    }

    /** 一组只有一笔的汇总等于那笔账单本身，金额必须留在手机；笔数与期间照常发送。 */
    @Test
    fun singleTransactionSumsNeverLeaveTheDevice() {
        val one = JSONObject(summaryCard(expenseCount = 1))
        val amountOnly = summaryOf(AssistantOutbound.toolPayload("ledger_summary", "ok", one))
        assertEquals("summary", amountOnly.getString("kind"))
        assertEquals("EXPENSE", amountOnly.getString("direction"))
        assertFalse("金额应留在手机：$amountOnly", amountOnly.has("totals"))
        val countOnly = summaryOf(AssistantOutbound.toolPayload("ledger_summary", "ok", one, requiredMetric = "count"))
        assertEquals(setOf("expenseCount"), countOnly.getJSONObject("totals").keys().asSequence().toSet())
        val two = summaryOf(AssistantOutbound.toolPayload("ledger_summary", "ok", JSONObject(summaryCard(expenseCount = 2))))
        assertEquals(setOf("expense"), two.getJSONObject("totals").keys().asSequence().toSet())

        // 结余同样按期间笔数判断：收支合计只有一笔时结余就是那笔金额。
        fun balanceCard(incomeCount: Int, expenseCount: Int) = JSONObject(mapOf<String, Any>(
            "kind" to "summary", "from" to "2026-11-01", "through" to "2026-11-30", "metric" to "both",
            "totals" to mapOf(
                "income" to 9000L, "expense" to 12345L, "balance" to -3345L,
                "incomeCount" to incomeCount, "expenseCount" to expenseCount,
            ),
        ))
        val single = summaryOf(AssistantOutbound.toolPayload("ledger_summary", "ok", balanceCard(1, 0), requiredMetric = "balance"))
        assertFalse("结余应留在手机：$single", single.has("totals"))
        assertFalse(single.has("metric"))
        val multi = summaryOf(AssistantOutbound.toolPayload("ledger_summary", "ok", balanceCard(1, 2), requiredMetric = "balance"))
        assertEquals(setOf("balance"), multi.getJSONObject("totals").keys().asSequence().toSet())
    }

    @Test
    fun singleRowGroupsAndBucketsStayLocal() {
        fun row(count: Int) = JSONObject().put("name", "合成商户").put("amount", 3000L).put("count", count)
        fun breakdown(count: Int) = JSONObject().put("kind", "breakdown").put("groupBy", "merchant")
            .put("rows", JSONArray().put(row(count)))

        val single = summaryOf(AssistantOutbound.toolPayload("ledger_breakdown", "ok", breakdown(1)))
        assertEquals(0, single.getJSONArray("rows").length())
        assertEquals(1, single.getInt("rowTotal"))
        val multi = summaryOf(AssistantOutbound.toolPayload("ledger_breakdown", "ok", breakdown(2)))
        assertEquals(setOf("amount"), multi.getJSONArray("rows").getJSONObject(0).keys().asSequence().toSet())

        fun trend(incomeCount: Int, expenseCount: Int) = JSONObject().put("kind", "trend").put("groupBy", "month")
            .put("series", JSONArray().put(JSONObject()
                .put("from", "2026-11-01").put("through", "2026-11-30")
                .put("income", 9000L).put("expense", 3000L)
                .put("incomeCount", incomeCount).put("expenseCount", expenseCount)))

        // 本期只有一笔收入时，趋势里的收入金额同样不可出站。
        val mixed = summaryOf(AssistantOutbound.toolPayload("ledger_trend", "ok", trend(1, 2)))
        assertEquals(setOf("from", "through", "expense"), mixed.getJSONArray("series").getJSONObject(0).keys().asSequence().toSet())
        val both = summaryOf(AssistantOutbound.toolPayload("ledger_trend", "ok", trend(1, 2), requiredMetric = "both"))
        assertEquals(setOf("from", "through", "expense", "incomeCount", "expenseCount"),
            both.getJSONArray("series").getJSONObject(0).keys().asSequence().toSet())
        val balance = summaryOf(AssistantOutbound.toolPayload("ledger_trend", "ok", trend(0, 1), requiredMetric = "balance"))
        assertEquals(setOf("from", "through"), balance.getJSONArray("series").getJSONObject(0).keys().asSequence().toSet())
    }

    @Test
    fun compareAndReportBaselinesStayLocalWhenEitherSideHasOneRecord() {
        fun compare(currentCount: Int, baseCount: Int) = JSONObject()
            .put("kind", "compare").put("metric", "amount").put("direction", "EXPENSE")
            .put("from", "2026-11-01").put("through", "2026-11-30")
            .put("baseFrom", "2026-10-01").put("baseThrough", "2026-10-31")
            .put("current", 3000L).put("base", 2999L).put("delta", 1L).put("ratio", 0.0003)
            .put("currentCount", currentCount).put("baseCount", baseCount)

        val single = summaryOf(AssistantOutbound.toolPayload("ledger_compare", "ok", compare(1, 5)))
        assertFalse(single.has("current"))
        assertFalse(single.has("delta"))
        assertFalse(single.has("ratio"))
        assertEquals("2026-10-01", single.getString("baseFrom"))
        val multi = summaryOf(AssistantOutbound.toolPayload("ledger_compare", "ok", compare(2, 5)))
        assertEquals(3000L, multi.getLong("current"))

        fun report(count: Int, baseCount: Int) = JSONObject()
            .put("kind", "report").put("direction", "EXPENSE")
            .put("from", "2026-11-01").put("through", "2026-11-30").put("count", count)
            .put("current", 7000L).put("base", 6000L).put("delta", 1000L).put("ratio", 0.16)
            .put("basePeriods", JSONArray().put(JSONObject()
                .put("from", "2026-08-01").put("through", "2026-08-31")
                .put("amount", 6000L).put("count", baseCount)))
            .put("rows", JSONArray().put(JSONObject()
                .put("name", "餐饮").put("amount", 500L).put("count", 5).put("delta", 10L)))

        val singleReport = summaryOf(AssistantOutbound.toolPayload("ledger_compare", "ok", report(1, 5)))
        assertFalse(singleReport.has("current"))
        assertFalse(singleReport.has("base"))
        val singleBase = summaryOf(AssistantOutbound.toolPayload("ledger_compare", "ok", report(4, 1)))
        assertFalse(singleBase.has("current"))
        val multiReport = summaryOf(AssistantOutbound.toolPayload("ledger_compare", "ok", report(4, 5)))
        assertEquals(7000L, multiReport.getLong("current"))
        // 分组 delta 只有本期计数，无法证明该分类基期不是单笔，一律扣住。
        assertEquals(setOf("amount"),
            multiReport.getJSONArray("rows").getJSONObject(0).keys().asSequence().toSet())
    }

    /** 真实 HTTP 实现自带重试与流式回退：撤权后必须连第二连接都不建立。 */
    @Test
    fun revokedConsentStopsHttpRetriesBeforeAnySecondRequest() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                requests += it.requestURI.path
                it.sendResponseHeaders(500, -1)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1/chat/completions"
            // 第一次打开连接时放行并立即撤权；重试必须被拦住。
            var checks = 0
            val transport = HttpAssistantTransport(2_000).authorized { checks++ == 0 }
            val error = runCatching { transport.complete(url, "test", JSONObject()) }.exceptionOrNull()
            assertTrue("$error", error is AssistantAuthorizationException)
            assertEquals("发送授权已失效，请重新确认发送范围", error?.message)
            assertEquals(1, requests.size)

            // 流式失败回退普通请求时同样要重新验权。
            requests.clear()
            var streamChecks = 0
            val streaming = HttpAssistantTransport(2_000).authorized { streamChecks++ == 0 }
            val streamError = runCatching {
                streaming.readReply(url, "test", true, AssistantTools.declarations(), { JSONObject().put("stream", it) })
            }.exceptionOrNull()
            assertTrue("$streamError", streamError is AssistantAuthorizationException)
            assertEquals(1, requests.size)
            assertEquals(2, streamChecks)
        } finally {
            server.stop(0)
        }
    }

    @Test fun redirectDoesNotExtendConsentToAnotherEndpoint() = runBlocking {
        val paths = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> exchange.use {
            paths += it.requestURI.path
            if (it.requestURI.path == "/approved") {
                it.responseHeaders.set("Location", "/other")
                it.sendResponseHeaders(307, -1)
            } else it.sendResponseHeaders(200, -1)
        } }
        server.start()
        try {
            val transport = HttpAssistantTransport(2_000).authorized { true }
            val url = "http://127.0.0.1:${server.address.port}/approved"
            val failure = runCatching { transport.complete(url, "test", JSONObject().put("content", "合成问句")) }.exceptionOrNull()
            assertEquals(307, (failure as? AssistantHttpException)?.code)
            assertEquals(listOf("/approved"), paths.toList())
        } finally { server.stop(0) }
    }

    /** 注入的假传输与真实实现同样受控：撤权后连实现都不会被调用。 */
    @Test
    fun revokedConsentBlocksInjectedTransports() = runBlocking {
        val transport = FakeTransport(listOf(answer("查到了")))
        val guarded = transport.authorized { false }
        val completeError = runCatching { guarded.complete("https://example.test/v1", "test", JSONObject()) }.exceptionOrNull()
        assertTrue("$completeError", completeError is AssistantAuthorizationException)
        val streamError = runCatching {
            guarded.readReply("https://example.test/v1", "test", true, emptyList(), { JSONObject() })
        }.exceptionOrNull()
        assertTrue("$streamError", streamError is AssistantAuthorizationException)
        assertTrue(transport.requests.isEmpty())
    }

    /** 未撤权时检查不能改变原有行为：只做一次普通请求。 */
    @Test
    fun allowedConsentKeepsTheSingleRequestBehaviour() = runBlocking {
        val transport = FakeTransport(listOf(answer("查到了")))
        var checks = 0
        val reply = transport.authorized { checks++ >= 0 }.complete("https://example.test/v1", "test", JSONObject())
        assertEquals("查到了", reply.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))
        assertEquals(1, checks)
        assertEquals(1, transport.requests.size)
    }
}
