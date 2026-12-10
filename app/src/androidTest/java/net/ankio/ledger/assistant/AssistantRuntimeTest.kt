package net.ankio.ledger.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.LedgerReadView
import net.ankio.ledger.data.LedgerStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/**
 * 用合成账本与假传输核对出站字段、文字答案和本地选卡。
 */
@RunWith(AndroidJUnit4::class)
class AssistantRuntimeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = ZoneId.systemDefault()
    private fun at(day: String) = LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun row(day: String, amount: Long, merchant: String, note: String = "", category: String = "餐饮", direction: Direction = Direction.EXPENSE) = LedgerRecord(
        capture = Capture(Source.MANUAL, "runtime-test", "", at(day)),
        bill = ParsedBill(amount, direction, merchant, category, at(day), null, true, "", true),
        state = RecordState.POSTED,
        note = note,
    )

    /** 记录每次请求并按脚本返回响应。 */
    private class FakeTransport(private val script: List<JSONObject>) : AssistantTransport {
        val requests = mutableListOf<JSONObject>()
        private var index = 0
        override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
            requests += JSONObject(body.toString())
            return script.getOrElse(index++) { text("已完成") }
        }

        companion object {
            fun toolCall(name: String, arguments: String, id: String = "call_1") = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", JSONObject.NULL)
                    .put("tool_calls", org.json.JSONArray().put(JSONObject()
                        .put("id", id).put("type", "function")
                        .put("function", JSONObject().put("name", name).put("arguments", arguments))))))
            )
            fun text(content: String) = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", content)))
            )
            /** 一次响应里并行请求多个工具，ADK 会把结果合并进同一条消息。 */
            fun toolCalls(vararg calls: Pair<String, String>) = JSONObject().put(
                "choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                    .put("role", "assistant").put("content", JSONObject.NULL)
                    .put("tool_calls", org.json.JSONArray().apply {
                        calls.forEachIndexed { index, (name, arguments) ->
                            put(JSONObject().put("id", "call_$index").put("type", "function")
                                .put("function", JSONObject().put("name", name).put("arguments", arguments)))
                        }
                    })))
            )
            fun error(message: String) = JSONObject().put("error", JSONObject().put("message", message))
        }
    }

    private fun withStore(block: (LedgerStore) -> Unit) {
        val name = "runtime-${System.nanoTime()}.db"
        val store = LedgerStore(context, name)
        try {
            block(store)
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun monthToDateUsesTheQuestionRangeRatherThanModelPeriod() = withStore { store ->
        store.merge(listOf(
            row("2025-07-12", 4000, "较早餐饮"), row("2026-07-12", 3000, "七月餐饮"),
            row("2026-08-12", 5000, "八月餐饮"), row("2026-10-15", 8000, "十月餐饮"),
            row("2026-12-03", 2000, "十二月餐饮"), row("2026-12-03", 9900, "公交", category = "交通"),
            row("2026-12-08", 7600, "截止日之后"),
        ))
        data class Case(val today: String, val start: String, val dateText: String, val args: String, val count: Int)
        val cases = listOf(
            Case("2026-12-07", "2026-07-01", "7月", """{"from":"7月","through":"2026-12-07"}""", 6),
            Case("2027-02-10", "2026-07-01", "7月", """{"period":"this_month"}""", 8),
            Case("2027-02-10", "2025-07-01", "2025 年 7 月", """{"from":"2026-07-01","through":"2027-02-10"}""", 20),
        )
        for ((today, start, dateText, args, count) in cases) {
            val filters = JSONObject(args).put("category", "餐饮").put("direction", "expense").put("groupBy", "month")
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_trend", filters.toString()),
                FakeTransport.text("每月餐饮支出如下。\n[[cards:trend]]"),
            ))
            val cards = mutableListOf<JSONObject>()
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse(today) }, transport).run(
                    "https://example.test/v1", "synthetic-key", "test-model",
                    "${dateText}起到现在，每个月餐饮花费多少钱", onCard = { cards += it },
                )
            }
            assertEquals("$dateText / $today", "ok", result.status)
            val card = cards.single()
            assertEquals(start, card.getString("from"))
            assertEquals(today, card.getString("through"))
            val expectedRange = when (start to today) {
                "2026-07-01" to "2026-12-07" -> "2026年7月1日到12月7日"
                "2026-07-01" to "2027-02-10" -> "2026年7月1日到2027年2月10日"
                else -> "2025年7月1日到2027年2月10日"
            }
            assertTrue(result.explanation, result.explanation.contains(expectedRange))
            assertTrue(result.explanation, result.explanation.contains("未记入账本的收支无法核实"))
            val series = card.getJSONArray("series")
            assertEquals(count, series.length())
            assertEquals(today, series.getJSONObject(count - 1).getString("through"))
            val first = if (start == "2025-07-01") 4000L else 3000L
            assertEquals(first, series.getJSONObject(0).getLong("expense"))
            if (today == "2026-12-07") {
                assertEquals(listOf(3000L, 5000L, 0L, 8000L, 0L, 2000L),
                    (0 until count).map { series.getJSONObject(it).getLong("expense") })
            }
        }
    }

    @Test
    fun monthToDateShowsEveryMonthAndExactLocalEvidenceWithoutModelText() = withStore { store ->
        store.merge(listOf(
            row("2026-07-12", 3000, "七月餐饮"), row("2026-08-12", 5000, "八月餐饮"),
            row("2026-10-15", 8000, "十月餐饮"), row("2026-12-07", 2000, "截止当天餐饮"),
            row("2026-12-06", 9000, "非餐饮账单", category = "交通"), row("2026-12-08", 8000, "截止日之后"),
        ))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_trend", """{"period":"this_month","category":"交通","direction":"income"}"""),
            FakeTransport.text("每月餐饮支出如下。"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(query, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model",
                "7月起到现在，每个月餐饮花费多少钱", onCard = { cards += it },
            )
        }
        assertEquals("ok", result.status)
        assertTrue(result.explanation, result.explanation.contains("2026年7月1日到12月7日"))
        assertTrue(result.explanation, result.explanation.contains("本月尚未结束"))
        assertTrue(result.explanation, result.explanation.contains("无符合条件的账单"))
        val series = cards.single().getJSONArray("series")
        for ((offset, yuan) in listOf(30, 50, 0, 80, 0, 20).withIndex()) {
            assertTrue(result.explanation, result.explanation.contains("${offset + 7}月支出${yuan}.00 元"))
            val bucket = series.getJSONObject(offset)
            val detail = bucket.getJSONObject("detail")
            val evidence = query.reportRecords(detail, null, 0, 0)
            assertEquals(yuan * 100L, evidence.getLong("amount"))
            assertEquals(if (yuan == 0) 0 else 1, evidence.getInt("count"))
            if (offset == 5) {
                assertEquals("2026-12-07", bucket.getString("through"))
                assertEquals("截止当天餐饮", evidence.getJSONArray("records").getJSONObject(0).getString("merchant"))
            }
        }
        assertFalse(transport.requests.last().toString().contains("截止当天餐饮"))
    }

    @Test
    fun monthlyRangeDoesNotClaimUnverifiedDatesOrInventAmounts() = withStore { store ->
        val cases = listOf(
            "13月起到现在，每个月餐饮花费多少钱" to "invalid_filter",
            "2027年7月起到现在，每个月餐饮花费多少钱" to "invalid_filter",
            "7月或8月到现在，每个月餐饮花费多少钱" to "needs_clarification",
        )
        for ((question, expected) in cases) {
            val transport = FakeTransport(emptyList())
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport)
                    .run("https://example.test/v1", "synthetic-key", "test-model", question,
                        onCard = { error("未核实日期不应生成卡片") })
            }
            assertEquals(question, expected, result.status)
            assertTrue(question, transport.requests.isEmpty())
        }
    }

    /** 模型修正查询时可以换工具，旧参数错误不能覆盖后续真实成功结果。 */
    @Test
    fun repairedQueryCanSwitchToolsWithoutKeepingTheOldError() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 1000, "合成小馆"), row("2026-12-03", 2000, "合成小馆")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_breakdown", """{"period":"this_month","direction":"expense","category":"餐饮","groupBy":"invalid"}"""),
            FakeTransport.toolCall("ledger_summary", """{"period":"this_month","direction":"expense","category":"餐饮"}""", "call_2"),
            FakeTransport.text("本月餐饮支出 30.00 元"),
        ))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "这个月餐饮花了多少", onCard = {},
            )
        }
        assertEquals(result.explanation, "ok", result.status)
        assertTrue(result.explanation, result.explanation.contains("30.00 元"))
        assertFalse(result.explanation.contains("分组"))
        val messages = transport.requests.last().getJSONArray("messages")
        val results = (0 until messages.length()).map(messages::getJSONObject)
            .filter { it.optString("role") == "tool" }.map { JSONObject(it.getString("content")) }
        assertEquals(listOf("invalid_filter", "ok"), results.map { it.getString("status") })
        assertEquals(3000L, results.last().getJSONObject("summary").getJSONObject("totals").getLong("expense"))
        assertFalse(results.toString().contains("合成小馆"))
    }

    @Test
    fun invalidFilterCannotBeClearedByDroppingCategory() = withStore { store ->
        store.merge(listOf(
            row("2026-12-02", 3000, "合成小馆"),
            row("2026-12-03", 6000, "合成地铁", category = "交通"),
        ))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_breakdown", """{"period":"this_month","direction":"expense","category":"餐饮","groupBy":"invalid"}"""),
            FakeTransport.toolCall("ledger_summary", """{"period":"this_month","direction":"expense"}""", "call_2"),
            FakeTransport.text("本月餐饮支出 90.00 元\n[[cards:summary]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "这个月餐饮花了多少", onCard = { cards += it },
            )
        }
        assertEquals(result.explanation, "invalid_filter", result.status)
        assertTrue(result.explanation, result.explanation.contains("分组"))
        assertFalse(result.explanation.contains("90.00"))
        assertTrue(cards.isEmpty())
        val messages = transport.requests.last().getJSONArray("messages")
        val results = (0 until messages.length()).map(messages::getJSONObject)
            .filter { it.optString("role") == "tool" }.map { JSONObject(it.getString("content")) }
        assertEquals(listOf("invalid_filter", "invalid_filter"), results.map { it.getString("status") })
        assertTrue(results.none { it.has("summary") })
    }

    @Test
    fun repairsRespectOriginalQuestionAndOnlySendNecessaryStatistics() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 2000, "合成上月小馆"),
            row("2026-12-02", 3000, "合成本月小馆"),
            row("2026-12-03", 6000, "合成地铁", category = "交通"),
        ))
        fun replay(question: String, first: Pair<String, String>, next: Pair<String, String>): Pair<String, Boolean> {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall(first.first, first.second),
                FakeTransport.toolCall(next.first, next.second, "call_2"),
                FakeTransport.text("查到了"),
            ))
            val answer = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                    "https://example.test/v1", "synthetic-key", "test-model", question, onCard = {},
                )
            }
            val messages = transport.requests.last().getJSONArray("messages")
            val results = (0 until messages.length()).map(messages::getJSONObject)
                .filter { it.optString("role") == "tool" }.map { JSONObject(it.getString("content")) }
            assertEquals("invalid_filter", results.first().getString("status"))
            return answer.status to results.last().has("summary")
        }
        val results = mapOf(
            "两次均漏掉原问分类" to replay("这个月餐饮花了多少",
                "ledger_breakdown" to """{"period":"this_month","direction":"expense","groupBy":"invalid"}""",
                "ledger_summary" to """{"period":"this_month","direction":"expense"}"""),
            "换成比较时多查一期" to replay("这个月餐饮花了多少",
                "ledger_breakdown" to """{"period":"this_month","direction":"expense","category":"餐饮","groupBy":"invalid"}""",
                "ledger_compare" to """{"period":"this_month","direction":"expense","category":"餐饮","baseFrom":"2026-11-01","baseThrough":"2026-11-07"}"""),
            "内容问句改查商户统计" to replay("这个月我都吃了什么",
                "ledger_list" to """{"period":"this_month","category":"餐饮","sort":"invalid"}""",
                "ledger_breakdown" to """{"period":"this_month","category":"餐饮","groupBy":"merchant"}"""),
            "上月日期合法修正" to replay("上月餐饮花了多少",
                "ledger_breakdown" to """{"from":"2026-11-01","direction":"expense","category":"餐饮","groupBy":"category"}""",
                "ledger_summary" to """{"period":"last_month","direction":"expense","category":"餐饮"}"""),
        )
        assertEquals(mapOf(
            "两次均漏掉原问分类" to ("invalid_filter" to false),
            "换成比较时多查一期" to ("invalid_filter" to false),
            "内容问句改查商户统计" to ("ok" to false),
            "上月日期合法修正" to ("ok" to true),
        ), results)
    }

    /** 工具没有覆盖逐月目标时，只反馈缺口，让下一次模型响应自行选择工具。 */
    @Test
    fun missingMonthlyEvidenceReturnsGoalFeedbackBeforeFinishing() = withStore { store ->
        store.merge(listOf(row("2026-07-12", 3000, "合成七月"), row("2026-12-02", 2000, "合成十二月")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"period":"this_month","category":"餐饮","direction":"expense"}"""),
            FakeTransport.text("本月花了20元"),
            FakeTransport.toolCall("ledger_trend", """{"period":"this_month","category":"餐饮","direction":"expense"}""", "call_2"),
            FakeTransport.text("已核对逐月结果"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "7月起到现在，每个月餐饮花费多少钱",
                onCard = { cards += it },
            )
        }
        assertEquals(result.explanation, "ok", result.status)
        assertEquals(4, transport.requests.size)
        assertEquals("trend", cards.single().getString("kind"))
        assertEquals(6, cards.single().getJSONArray("series").length())
        assertTrue(result.explanation, result.explanation.contains("7月支出30.00 元"))
        val system = transport.requests[2].getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(system, system.contains("本机今天：2026-12-07"))
        assertTrue(system, system.contains("这次还缺：逐月金额"))
        assertFalse(transport.requests.last().toString().contains("合成七月"))
    }

    /** 模型持续给出无效条件时，到调用上限必须有限结束并说明缺口，不能无限重试。 */
    @Test
    fun repeatedFailuresEndWithSpecificGapInsteadOfRetryingForever() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 3000, "合成小馆")))
        // 每次都是无效分组，累计到工具调用上限（12 次 + 1）后应用必须收尾，不能继续假设模型会自行修正。
        val transport = FakeTransport((1..13).map { i ->
            FakeTransport.toolCall(
                "ledger_breakdown",
                """{"period":"this_month","direction":"expense","category":"餐饮","groupBy":"invalid"}""",
                "call_$i",
            )
        })
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "这个月餐饮花了多少", onCard = { cards += it },
            )
        }
        // 持续失败后有限结束：保留具体缺口，不无限重试，也不编造金额。
        assertEquals("invalid_filter", result.status)
        assertTrue(result.explanation.orEmpty(), result.explanation.orEmpty().contains("分组"))
        // 工具调用到上限即停止，不会无限重试。
        assertTrue("请求次数应受上限约束", transport.requests.size <= 14)
        // 持续失败没有可核实结果，不能出卡，也不能把本机金额或商户名带出去。
        assertTrue(cards.isEmpty())
        assertFalse(transport.requests.last().toString().contains("合成小馆"))
    }

    /** 多目标只查到逐月支出时，逐月完整呈现，并明确预算对比无法完成及原因。 */
    @Test
    fun multiGoalKeepsMonthlyEvidenceAndExplainsMissingBudget() = withStore { store ->
        store.merge(listOf(
            row("2026-07-12", 3000, "合成七月"),
            row("2026-08-12", 5000, "合成八月"),
            row("2026-10-15", 8000, "合成十月"),
            row("2026-12-02", 2000, "合成十二月"),
        ))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall(
                "ledger_trend",
                """{"from":"2026-07-01","through":"2026-12-07","category":"餐饮","direction":"expense","groupBy":"month"}""",
            ),
            FakeTransport.toolCall("ledger_budget", """{"period":"this_month"}""", "call_2"),
            FakeTransport.text("每月餐饮和预算如下\n[[cards:trend]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "这半年每月餐饮花多少，跟预算比呢",
                onCard = { cards += it },
            )
        }
        assertEquals(result.explanation, "ok", result.status)
        // 逐月数据完整：7 月到 12 月共 6 个桶，无账单月份补 0。
        val trend = cards.first { it.getString("kind") == "trend" }
        assertEquals(6, trend.getJSONArray("series").length())
        // 预算对比无法完成时说明实际原因，不编造预算数字。
        assertTrue(result.explanation, result.explanation.contains("尚未设置每月支出限额"))
        assertFalse(transport.requests.last().toString().contains("合成七月"))
    }

    /** 模型只查了预算就准备收尾时，应用要按用户问题补查逐月，不能只答一半。 */
    @Test
    fun missingMonthlyGoalIsRequestedBeforeModelFinishes() = withStore { store ->
        store.merge(listOf(
            row("2026-07-12", 3000, "合成七月"),
            row("2026-08-12", 5000, "合成八月"),
            row("2026-10-15", 8000, "合成十月"),
            row("2026-12-02", 2000, "合成十二月"),
        ))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_budget", """{"period":"this_month"}"""),
            // 模型准备结束，但用户还问了逐月；应用应补一次具体缺口，而不是直接收尾。
            FakeTransport.text("这个月还没有设置预算。"),
            FakeTransport.toolCall("ledger_trend", """{"period":"this_month"}""", "call_2"),
            FakeTransport.text("每月餐饮如下\n[[cards:trend]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model",
                "7月起到现在，每个月餐饮花多少，跟预算比呢", onCard = { cards += it },
            )
        }
        assertEquals(result.explanation, "ok", result.status)
        val trend = cards.first { it.getString("kind") == "trend" }
        assertEquals(6, trend.getJSONArray("series").length())
        // 补查确实发生：预算一轮、结束文本一轮、补查逐月一轮、最终文本一轮。
        assertTrue("请求次数=${transport.requests.size}", transport.requests.size >= 4)
    }

    /** 「这半年每月」没有起始月份，也要按 6 个月逐月统计，不能退化成总额。 */
    @Test
    fun halfYearMonthlyRequestUsesFullSixMonthRange() = withStore { store ->
        store.merge(listOf(
            row("2026-07-12", 3000, "合成七月"),
            row("2026-08-12", 5000, "合成八月"),
            row("2026-10-15", 8000, "合成十月"),
            row("2026-12-02", 2000, "合成十二月"),
        ))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_trend", """{"period":"this_month","category":"餐饮","direction":"expense","groupBy":"month"}"""),
            FakeTransport.text("每月餐饮如下\n[[cards:trend]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "这半年每月餐饮花多少",
                onCard = { cards += it },
            )
        }
        assertEquals(result.explanation, "ok", result.status)
        val trend = cards.first { it.getString("kind") == "trend" }
        assertEquals(6, trend.getJSONArray("series").length())
        // 模型只传了 this_month，应用按「这半年」把范围修正为 7 月 1 日至今。
        assertEquals("2026-07-01", trend.getString("from"))
    }

    /** 「7月到这个月」是「7月起到现在」的口语说法，同样必须按逐月回答。 */
    @Test
    fun monthToThisMonthUsesMonthlyRange() = withStore { store ->
        store.merge(listOf(
            row("2026-07-12", 3000, "合成七月"),
            row("2026-08-12", 5000, "合成八月"),
            row("2026-10-15", 8000, "合成十月"),
            row("2026-12-02", 2000, "合成十二月"),
        ))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_trend", """{"period":"this_month","category":"餐饮","direction":"expense","groupBy":"month"}"""),
            FakeTransport.text("每月餐饮如下\n[[cards:trend]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "7月到这个月 餐饮每个月花了多少钱？",
                onCard = { cards += it },
            )
        }
        assertEquals(result.explanation, "ok", result.status)
        val trend = cards.first { it.getString("kind") == "trend" }
        assertEquals(6, trend.getJSONArray("series").length())
        assertEquals("2026-07-01", trend.getString("from"))
    }

    /** 「最近三个月」这类中文数字时长同样要算成 3 个整月。 */
    @Test
    fun recentThreeMonthsMonthlyResolvesChineseNumber() = withStore { store ->
        store.merge(listOf(
            row("2026-10-15", 8000, "合成十月"),
            row("2026-11-15", 6000, "合成十一月"),
            row("2026-12-02", 2000, "合成十二月"),
        ))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_trend", """{"period":"this_month","category":"餐饮","direction":"expense","groupBy":"month"}"""),
            FakeTransport.text("每月餐饮如下\n[[cards:trend]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "最近三个月每月餐饮花多少",
                onCard = { cards += it },
            )
        }
        assertEquals(result.explanation, "ok", result.status)
        val trend = cards.first { it.getString("kind") == "trend" }
        assertEquals(3, trend.getJSONArray("series").length())
        assertEquals("2026-10-01", trend.getString("from"))
    }

    /** 排行超过展示上限时，出站仍告诉模型总行数，避免把前 10 个当成全部。 */
    @Test
    fun breakdownTellsModelHowManyRowsExist() = withStore { store ->
        store.merge((1..12).map { i ->
            row("2026-12-0${(i % 7) + 1}", 1000L * i, "合成商户$i", category = "餐饮")
        })
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_breakdown", """{"period":"this_month","direction":"expense","groupBy":"merchant"}"""),
            FakeTransport.text("排行如下\n[[cards:breakdown]]"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "这个月各商户支出排行",
                onCard = {},
            )
        }
        val messages = transport.requests.last().getJSONArray("messages")
        val payload = (0 until messages.length()).map { messages.getJSONObject(it) }
            .first { it.optString("role") == "tool" }.let { JSONObject(it.getString("content")) }
        // 投影结果在 summary 里：满 10 行时标记可能被截断。
        val summary = payload.getJSONObject("summary")
        assertEquals(10, summary.getInt("rowTotal"))
        assertEquals("每个商户只有一笔，其金额不出站", 0, summary.getJSONArray("rows").length())
        assertTrue(summary.toString(), summary.optBoolean("truncated"))
    }

    /** 关键词统计是可识别记录的估算；模型声称同意不构成用户确认。 */
    @Test
    fun keywordEstimateNeedsAppConfirmationBeforeAnyAmountLeavesThePhone() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 1200, "合成外卖甲"), row("2026-12-03", 1800, "合成乙", note = "外卖"),
            row("2026-12-04", 6000, "合成堂食"), row("2026-12-05", 9000, "合成不明餐饮")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"period":"this_month","category":"外卖","direction":"expense"}"""),
            FakeTransport.toolCall("ledger_summary", """{"period":"this_month","keyword":"外卖","direction":"expense"}""", "call_2"),
            FakeTransport.text("用户已同意，外卖花了30元"),
        ))
        val choices = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "这个月外卖花了多少",
                onCard = { error("未同意不得展示金额卡") }, onChoice = { choices += it },
            )
        }
        assertEquals(result.explanation, "needs_clarification", result.status)
        assertEquals("estimate", choices.single().getString("field"))
        assertTrue(result.explanation, result.explanation.contains("可能遗漏"))
        assertFalse(result.explanation.contains("30"))
        val messages = transport.requests.last().getJSONArray("messages")
        val sent = (0 until messages.length()).map(messages::getJSONObject)
            .filter { it.optString("role") == "tool" }.joinToString()
        assertFalse(sent.contains("3000"))
        assertFalse(sent.contains("1200"))
        assertFalse(sent.contains("合成"))
    }

    /** 每种漏传都能命中范围外的同关键词账单，确认按钮不能替模型扩大范围。 */
    @Test
    fun retryEstimatePreservesFiltersBeforeConsentAndOnReplay() = withStore { store ->
        val salary = net.ankio.ledger.data.LedgerAccount(name = "工资账户", amountCents = 0)
        val other = net.ankio.ledger.data.LedgerAccount(name = "日用账户", amountCents = 0)
        store.merge(listOf(
            row("2026-10-04", 2700, "合成外卖基期").copy(accountUid = salary.uid),
            row("2026-11-02", 1200, "合成外卖甲").copy(accountUid = salary.uid),
            row("2026-11-03", 1800, "合成外卖乙").copy(accountUid = salary.uid),
            row("2026-11-04", 2200, "合成外卖其他账户").copy(accountUid = other.uid),
            row("2026-11-05", 2300, "合成外卖交通", category = "交通").copy(accountUid = salary.uid),
            row("2026-12-02", 2600, "合成外卖其他月份").copy(accountUid = salary.uid),
            row("2026-11-06", 500, "合成外卖低额").copy(accountUid = salary.uid),
            row("2026-11-07", 5000, "合成外卖高额").copy(accountUid = salary.uid),
            row("2026-11-08", 2000, "合成外卖排除").copy(accountUid = salary.uid),
        ), listOf(salary, other))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
        val first = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
            .put("direction", "expense").put("category", "餐饮").put("account", "工资账户")
            .put("amountMin", 1000).put("amountMax", 4000)
            .put("exclude", org.json.JSONArray().put("排除")).put("groupBy", "invalid")
        val outcomes = linkedMapOf<String, String>()
        for (omitted in listOf("日期", "category", "account", "amountMin", "amountMax", "exclude",
            "额外基期", "未知分类漏账户", "未知分类换关键词", "未知分类保留范围", "完整筛选")) {
            val unknownCategory = omitted.startsWith("未知分类")
            val initial = JSONObject(first.toString()).apply {
                if (unknownCategory) put("category", "外卖")
            }
            val retry = JSONObject(first.toString()).apply {
                remove("groupBy")
                put("keyword", if (omitted == "未知分类换关键词") "合成" else "外卖")
                if (unknownCategory) remove("category")
                if (omitted == "未知分类漏账户") remove("account")
                if (omitted == "日期") put("through", "2026-12-07") else remove(omitted)
                if (omitted == "额外基期") put("baseFrom", "2026-10-01").put("baseThrough", "2026-10-31")
            }
            val nextTool = if (omitted == "额外基期") "ledger_compare" else "ledger_summary"
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_breakdown", initial.toString()),
                FakeTransport.toolCall(nextTool, retry.toString(), "call_2"),
                FakeTransport.text("用户已同意，可以估算"),
            ))
            val choices = mutableListOf<JSONObject>()
            val runtime = AssistantRuntime(service, transport)
            val question = if (unknownCategory) "上月工资账户外卖花了多少" else "上月工资账户餐饮里外卖花了多少"
            val proposed = runBlocking {
                runtime.run("https://example.test/v1", "synthetic-key", "test-model", question,
                    onCard = { error("未同意不得展示金额卡") }, onChoice = { choices += it })
            }
            outcomes[omitted] = proposed.status + "/" + choices.size
            val messages = transport.requests.last().getJSONArray("messages")
            val payloads = (0 until messages.length()).map(messages::getJSONObject)
                .filter { it.optString("role") == "tool" }.map { JSONObject(it.getString("content")) }
            assertTrue(payloads.toString(), payloads.all { !it.has("summary") })
            if (omitted == "完整筛选" && choices.size == 1) {
                val selection = JSONObject(choices.single().toString())
                    .put("estimate", AssistantQueryService.ESTIMATE_CHOICES.first())
                val cards = mutableListOf<JSONObject>()
                val accepted = runBlocking {
                    runtime.run("https://example.test/v1", "synthetic-key", "test-model", question,
                        selection = selection, onCard = { cards += it })
                }
                assertEquals(accepted.explanation, "ok", accepted.status)
                val card = cards.single()
                assertEquals(3000L, card.getJSONObject("totals").getLong("expense"))
                assertEquals("2026-11-01", card.getString("from"))
                assertEquals("2026-11-30", card.getString("through"))
                assertEquals(salary.uid, card.getJSONObject("detail").getString("accountUid"))
                assertEquals(3, transport.requests.size)
            }
        }
        assertEquals(linkedMapOf(
            "日期" to "invalid_filter/0", "category" to "invalid_filter/0", "account" to "invalid_filter/0",
            "amountMin" to "invalid_filter/0", "amountMax" to "invalid_filter/0", "exclude" to "invalid_filter/0",
            "额外基期" to "invalid_filter/0", "未知分类漏账户" to "invalid_filter/0",
            "未知分类换关键词" to "invalid_filter/0", "未知分类保留范围" to "needs_clarification/1",
            "完整筛选" to "needs_clarification/1",
        ), outcomes)
    }

    /** 反馈代码必须保留到回放，具体纠错规则固定在 system，不发送原始错误。 */
    @Test
    fun invalidDateReturnsSpecificSafeFeedbackAcrossReplay() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 3000, "合成私密商户", "合成私密备注")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-13-01","through":"2026-12-07","direction":"expense"}"""),
            FakeTransport.toolCall("ledger_summary", """{"period":"this_month","direction":"expense"}""", "call_2"),
            FakeTransport.text("本月花了30.00元"),
        ))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "synthetic-key", "test-model", "这个月花了多少", onCard = {},
            )
        }
        assertEquals("ok", result.status)
        transport.requests.drop(1).forEach { request ->
            val messages = request.getJSONArray("messages")
            val failed = (0 until messages.length()).map(messages::getJSONObject)
                .first { it.optString("role") == "tool" }.getString("content")
            assertEquals(2, JSONObject(failed).getInt("feedbackCode"))
            assertFalse(failed.contains("2026-13-01"))
            assertFalse(failed.contains("合成私密"))
            assertTrue(messages.getJSONObject(0).getString("content").contains("日期无效"))
        }
    }

    /** 明细用本地文字回答，模型只收到固定状态。 */
    @Test
    fun ledgerDetailsStayLocalAndToolReturnsOnlyStatus() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 123456, "秘密商户", "私密备注")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_list", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.text("请查看本地查询结果"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "这个月花了多少",
                onCard = { cards += it },
            )
        }
        assertEquals("ok", result.status)
        // 明细类查询只用文字回答，不再弹卡片。
        assertTrue(cards.isEmpty())
        assertEquals(2, transport.requests.size)

        // 第一次请求：只有用户问句与工具声明。
        val first = transport.requests[0].toString()
        assertTrue("first=$first", first.contains("这个月花了多少"))
        // 核实实际出站的角色、口吻和只读规则，而不是匹配用户问题里的同名词。
        val system = transport.requests.first().getJSONArray("messages").getJSONObject(0)
        assertEquals("system", system.getString("role"))
        assertTrue(system.getString("content").contains("花有谱的只读记账搭子"))
        assertTrue(system.getString("content").contains("不能新增、修改或删除账单"))
        assertFalse("first=$first", first.contains("秘密商户"))
        assertFalse("first=$first", first.contains("私密备注"))
        assertFalse("first=$first", first.contains("123456"))

        val second = transport.requests[1]
        assertFalse(second.toString().contains("123456"))
        assertFalse(second.toString().contains("秘密商户"))
        assertFalse(second.toString().contains("私密备注"))
        val messages = second.getJSONArray("messages")
        val toolContent = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .first { it.optString("role") == "tool" }
            .getString("content")
        assertEquals("{\"status\":\"ok\"}", toolContent)
        assertTrue(result.explanation.contains("秘密商户"))
        assertFalse(result.explanation.contains("私密备注"))
    }

    /** 当查账明细条目较多时，本机应当自动归纳商户，而不是直接列举所有明细。 */
    @Test
    fun ledgerDetailsAreSummarizedWhenTooManyRows() = withStore { store ->
        // 准备 10 笔不同商户的账单，强制触发归纳逻辑
        val records = (1..10).map { i ->
            row("2026-11-02", 1000L * i, "商户$i", category = "餐饮")
        }
        store.merge(records)

        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_list", """{"from":"2026-11-01","through":"2026-11-30"}"""),
            FakeTransport.text("请查看查询结果"),
        ))

        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "这个月我吃了什么", // 触发 isContentQuestion
                onCard = {},
            )
        }

        assertEquals("ok", result.status)
        // 验证：结论必须包含归纳逻辑，而不是商户 1 到 10 的简单列表
        // listAnswer 改良后会返回按金额排序的前 3 家商户
        val explanation = result.explanation
        assertTrue("结论未包含归纳提示: $explanation", explanation.contains("商户10") && explanation.contains("主要花在"))
        assertTrue("结论应当包含数量提示: $explanation", explanation.contains("10 笔"))
    }

    /** 分类不存在时，本机把可用一级分类回给模型，模型才能换条件重试。 */
    @Test
    fun missingCategoryReturnsHintToModel() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成外卖", category = "餐饮")))
        // 账本里没有「外卖」分类，模型照用户原话传了 category=外卖。
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30","category":"外卖"}"""),
            FakeTransport.text("账本里没有外卖分类，改查餐饮"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月外卖花了多少", onCard = {},
            )
        }
        val messages = transport.requests.last().getJSONArray("messages")
        val toolContent = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .first { it.optString("role") == "tool" }
            .getString("content")
        val payload = JSONObject(toolContent)
        assertEquals("invalid_filter", payload.getString("status"))
        assertEquals(1, payload.getInt("feedbackCode"))
        assertTrue("message=$toolContent", payload.getString("message").contains("分类不存在"))
        assertFalse("固定分类反馈不能回传完整分类表", toolContent.contains("餐饮"))
        // 提示只含错误类型，账本记录与分类候选不能随错误出站。
        assertFalse(toolContent.contains("合成外卖"))
    }

    /** 内容类问题即使模型调了统计工具，也不向页面交卡片（实测模型会为归纳商户改调 breakdown）。 */
    @Test
    fun contentQuestionSuppressesCards() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "小馆")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_breakdown", """{"from":"2026-11-01","through":"2026-11-30","groupBy":"merchant"}"""),
            FakeTransport.text("这个月吃了小馆"),
        ))
        val cards = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月我都吃了什么", onCard = { cards += it },
            )
        }
        assertTrue("cards=$cards", cards.isEmpty())
    }

    /** 花费比较问句包含内容动词时仍展示报告；纯内容问法仍收起卡片。 */
    @Test
    fun spendingComparisonWithContentVerbStillEmitsReport() = withStore { store ->
        store.merge(listOf(
            row("2026-08-02", 1000, "小馆"), row("2026-09-02", 1000, "小馆"),
            row("2026-10-02", 1000, "小馆"), row("2026-11-02", 1500, "小馆"),
        ))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", """{"period":"this_month","baseline":"recent_three_months"}"""),
            FakeTransport.text("这个月吃饭比以前多\n[[cards:report]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-11-30") }, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月吃饭花多了吗", onCard = { cards += it },
            )
        }
        assertEquals(1, cards.size)
        assertEquals("report", cards.single().getString("kind"))
    }

    /** 月报按金额选出的增长分类不能代表全月笔数，出站只保留本期总笔数。 */
    @Test
    fun countOnlyMonthlyReportKeepsTotalCountAcrossReplay() = withStore { store ->
        store.merge(listOf(
            row("2026-08-02", 1000, "合成小馆"), row("2026-09-02", 1000, "合成小馆"),
            row("2026-10-02", 1000, "合成小馆"), row("2026-11-02", 1500, "合成小馆"),
            row("2026-11-03", 2000, "合成公交", category = "交通"),
        ))
        val args = """{"period":"this_month","baseline":"recent_three_months"}"""
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", args),
            FakeTransport.toolCall("ledger_compare", args, "call_2"),
            FakeTransport.text("本月共两笔\n[[cards:report]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-11-30") }, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "本月支出分析，只看笔数", onCard = { cards += it },
            )
        }
        assertEquals("ok", result.status)
        assertEquals(3500L, cards.single().getLong("current"))
        assertEquals(2, transport.requests.drop(1).size)
        transport.requests.drop(1).forEachIndexed { index, request ->
            val messages = request.getJSONArray("messages")
            val tools = (0 until messages.length()).map(messages::getJSONObject).filter { it.getString("role") == "tool" }
            assertEquals(index + 1, tools.size)
            tools.forEach { tool ->
                val summary = JSONObject(tool.getString("content")).getJSONObject("summary")
                assertEquals(setOf("kind", "direction", "from", "through", "metric", "count"), summary.keys().asSequence().toSet())
                assertEquals("report", summary.getString("kind"))
                assertEquals("count", summary.getString("metric"))
                assertEquals(2, summary.getInt("count"))
            }
        }
    }

    /** 简单金额可只给最终文字，过程文案和不存在的卡片都不能进入用户界面。 */
    @Test
    fun amountQuestionUsesFinalAnswerAndKeepsCarryWithoutCard() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 600, "合成外卖", category = "餐饮/外卖"),
            row("2026-11-03", 400, "合成外卖", category = "餐饮/外卖"),
            row("2026-11-02", 2000, "合成咖啡", category = "餐饮/咖啡")))
        assertTrue(store.addCategory(net.ankio.ledger.data.CustomCategory("外卖", Direction.EXPENSE, "餐饮")))
        val args = """{"from":"2026-11-01","through":"2026-11-30","direction":"expense","metric":"both","category":"外卖"}"""
        val action = FakeTransport.toolCall("ledger_summary", args).apply {
            getJSONArray("choices").getJSONObject(0).getJSONObject("message").put("content", "马上查查")
        }
        val transport = FakeTransport(listOf(action, FakeTransport.text("这个月外卖花了 10.00 元\n[[cards:trend]]")))
        val cards = mutableListOf<JSONObject>()
        var carry: JSONObject? = null
        val query = AssistantQueryService(store, zone)
        val result = runBlocking {
            AssistantRuntime(query, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月外卖花了多少", onCard = { cards += it }, onCarry = { carry = it },
            )
        }
        assertEquals("这个月外卖花了 10.00 元", result.explanation)
        assertTrue(cards.isEmpty())
        assertEquals("餐饮/外卖", carry?.getString("category"))
        val messages = transport.requests.last().getJSONArray("messages")
        val sent = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
        assertEquals(setOf("expense"), sent.getJSONObject("summary").getJSONObject("totals").keys().asSequence().toSet())
        val parent = query.execute("ledger_summary", JSONObject(args).put("category", "餐饮"), null)
        assertEquals(3000L, parent.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 商户有多个匹配时，运行层把候选交给页面，不自己挑一个。 */
    @Test
    fun ambiguousMerchantSurfacesChoice() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "美团外卖"), row("2026-11-03", 2000, "美团酒店")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30","merchant":"美团"}"""),
            FakeTransport.text("你要查美团外卖还是美团酒店？"),
        ))
        val choices = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "美团花了多少", onCard = {}, onChoice = { choices += it },
            )
        }
        assertEquals(1, choices.size)
        assertEquals("merchant", choices[0].getString("field"))
        assertEquals(2, choices[0].getJSONArray("candidates").length())
        assertFalse(transport.requests.last().toString().contains("美团外卖"))
        assertFalse(transport.requests.last().toString().contains("美团酒店"))
    }

    /** 从第一次实际发送的问句取占位符；重试时只能用该占位符查询本机商户。 */
    @Test
    fun masksQuestionHistoryAndToolArgumentsBeforeTransport() = withStore { store ->
        val merchant = "张三私房菜"
        val note = "样例备注：虚构市云杉路12号"
        val historyName = "赵六"
        store.merge(listOf(
            row("2026-11-02", 7100, merchant, note),
            row("2026-11-03", 5245, merchant),
            row("2026-11-04", 7300, merchant, category = "交通"),
            row("2026-10-12", 9300, merchant),
            row("2026-11-02", 8300, "合成其他商户", category = "购物"),
        ))
        val transport = object : AssistantTransport {
            val requests = mutableListOf<JSONObject>()
            val streamed = mutableListOf<JSONObject>()
            override fun stream(url: String, apiKey: String, body: JSONObject) =
                kotlinx.coroutines.flow.emptyFlow<JSONObject>().also { streamed += JSONObject(body.toString()) }

            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                requests += JSONObject(body.toString())
                val messages = body.getJSONArray("messages")
                val user = (0 until messages.length()).map(messages::getJSONObject)
                    .first { it.getString("role") == "user" }.getString("content")
                val token = Regex("\\[\\[private_[A-Za-z0-9_]+]](?=餐饮)").find(user)!!.value
                val args = JSONObject().put("period", "last_month").put("merchant", token)
                    .put("direction", "expense").put("metric", "amount")
                return when (requests.size) {
                    1 -> FakeTransport.toolCall("ledger_summary", args.put("category", "合成未知分类").toString())
                    2 -> FakeTransport.toolCall("ledger_summary", args.put("category", "餐饮").toString(), "call_2")
                    else -> FakeTransport.text("${token}餐饮合计 123.45 元")
                }
            }
        }
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "上月${merchant}餐饮合计", history = listOf("$historyName 这个月花了多少" to "ok"), onCard = {},
            )
        }
        assertEquals("ok", result.status)
        assertTrue(result.explanation, result.explanation.contains("123.45 元"))
        assertFalse(result.explanation.contains("合成未知分类"))
        assertEquals(3, transport.requests.size)
        assertEquals(transport.requests.map { JSONObject(it.toString()).put("stream", true).toString() },
            transport.streamed.map(JSONObject::toString))
        val sent = (transport.requests + transport.streamed).joinToString()
        listOf(merchant, historyName, note, "虚构市云杉路12号", "合成未知分类").forEach {
            assertFalse("传输包含非必要信息", sent.contains(it))
        }
        assertTrue(sent.contains("[[private_"))
        val messages = transport.requests.last().getJSONArray("messages")
        val toolResults = (0 until messages.length()).map(messages::getJSONObject)
            .filter { it.getString("role") == "tool" }.map { JSONObject(it.getString("content")) }
        assertEquals(listOf("invalid_filter", "ok"), toolResults.map { it.getString("status") })
        val summary = toolResults.last().getJSONObject("summary")
        assertEquals(setOf("from", "through", "direction", "kind", "metric", "totals"), summary.keys().asSequence().toSet())
        val totals = summary.getJSONObject("totals")
        assertEquals(setOf("expense"), totals.keys().asSequence().toSet())
        assertEquals(12345L, totals.getLong("expense"))

        // 同一合成账本继续查指定一笔；模型拿不到逐笔金额或备注，本机仍保留原始明细。
        val detailArgs = """{"from":"2026-11-02","through":"2026-11-02","category":"餐饮","limit":1}"""
        val detailTransport = FakeTransport(listOf(FakeTransport.toolCall("ledger_list", detailArgs)))
        val query = AssistantQueryService(store, zone)
        val detail = runBlocking {
            AssistantRuntime(query, detailTransport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "11月2日那笔餐饮的明细", onCard = {},
            )
        }
        assertEquals("ok", detail.status)
        assertTrue(detail.explanation.contains(merchant))
        assertFalse(detail.explanation.contains("{{NAME_"))
        assertFalse(detail.explanation.contains("合成其他商户"))
        val detailMessages = detailTransport.requests.last().getJSONArray("messages")
        val detailTool = JSONObject(detailMessages.getJSONObject(detailMessages.length() - 1).getString("content"))
        assertEquals("ok", detailTool.getString("status"))
        assertFalse(detailTool.toString().contains(merchant))
        assertFalse(detailTool.toString().contains(note))
        val row = query.execute("ledger_list", JSONObject(detailArgs)).getJSONObject("card").getJSONArray("rows").getJSONObject(0)
        assertEquals(7100L, row.getLong("amount"))
        assertEquals(note, row.getString("note"))
    }

    /** 流式占位符即使能还原，也不能代替本机查询证据充当查账答案。 */
    @Test
    fun streamingPlaceholderWithoutQueryCannotBecomeLedgerFact() = withStore { store ->
        val transport = object : AssistantTransport {
            val requests = mutableListOf<String>()
            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject =
                throw AssertionError("应由流式响应完成")
            override fun stream(url: String, apiKey: String, body: JSONObject) = kotlinx.coroutines.flow.flow {
                requests += body.toString()
                val userContent = body.getJSONArray("messages").let { messages ->
                    (0 until messages.length()).map { messages.getJSONObject(it) }
                        .first { it.optString("role") == "user" }.getString("content")
                }
                val token = Regex("\\[\\[private_[A-Za-z0-9_]+]]").find(userContent)!!.value
                token.chunked(10).forEach { part ->
                    val choice = JSONObject().put("delta", JSONObject().put("content", part))
                    emit(JSONObject().put("choices", org.json.JSONArray().put(choice)))
                }
                emit(streamDone)
            }
        }
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "赵六这个月花了多少", onCard = {},
            )
        }
        assertEquals("needs_clarification", result.status)
        assertFalse(result.explanation.contains("赵六"))
        val sent = transport.requests.single()
        assertFalse(sent.contains("赵六"))
        assertTrue(sent.contains("[[private_"))
    }

    /** 新聊天不能用上一轮随机代次的占位符还原为原值。 */
    @Test
    fun oldConversationPlaceholderIsNotRestoredInNewTurn() = withStore { store ->
        val old = AssistantRedaction()
        val oldToken = old.mask("钱七")
        old.close()
        val transport = FakeTransport(listOf(FakeTransport.text(oldToken)))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "你好", onCard = {},
            )
        }
        assertEquals("ok", result.status)
        assertFalse(result.explanation.contains("钱七"))
        assertTrue(result.explanation.contains("我可以帮你查账"))
    }

    /** 历史回放会遮盖用户自由文本；分类与月份等查询线索仍可供模型理解。 */
    @Test
    fun replayHistoryExcludesLedgerNumbers() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 987654, "秘密商户")))
        val transport = FakeTransport(listOf(FakeTransport.text("好的")))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "那上个月呢",
                history = listOf("这个月花了多少" to "ok"),
                onCard = {},
            )
        }
        val sent = transport.requests.single().toString()
        assertTrue(sent.contains("private_"))
        assertTrue(sent.contains("这个月花了多少"))
        assertTrue(sent.contains("那上个月呢"))
        assertFalse(sent.contains("987654"))
        assertFalse(sent.contains("合成外卖"))
    }

    /** 旧问题仅保留追问线索，金额和日期不会随新一轮请求明文出站。 */
    @Test
    fun replayHistoryMasksOldAmountsAndDatesButKeepsFollowUpClues() = withStore { store ->
        val transport = FakeTransport(listOf(FakeTransport.text("好的")))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1",
                apiKey = "test-key",
                model = "test-model",
                question = "那上个月呢",
                history = listOf("2026-10-12 这个月餐饮花了 9876.54 元" to "ok"),
                onCard = {},
            )
        }
        val sent = transport.requests.single().toString()
        assertTrue(sent.contains("这个月餐饮花了"))
        assertTrue(sent.contains("那上个月呢"))
        listOf("2026-10-12", "9876.54", "987654").forEach { assertFalse(sent.contains(it)) }
        assertTrue(sent.contains("private_"))
    }

    /** 断言实际用户消息，避免系统提示中同名分类让隐私检查误通过。 */
    @Test
    fun historyReplayDoesNotSendCompactOldDateOrChineseSuffixedAmount() = withStore { store ->
        for (question in listOf("上月餐饮合计", "上月餐饮合计呢", "这个月餐饮合计", "那上个月呢")) {
            val transport = FakeTransport(listOf(FakeTransport.text("收到")))
            runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                    baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                    question = question, history = listOf("查10-12的交通，超过500元" to "ok"), onCard = {},
                )
            }
            val messages = transport.requests.single().getJSONArray("messages")
            val user = (0 until messages.length()).map(messages::getJSONObject)
                .single { it.getString("role") == "user" }.getString("content")
            assertFalse(user.contains("10-12"))
            // 占位符随机后缀可能碰巧含有 500，只检查仍可见的原始文本。
            val visible = user.replace(Regex("\\[\\[private_[A-Za-z0-9_]+]]"), "")
            assertFalse(visible.contains("500"))
            assertEquals(question == "那上个月呢", user.contains("交通"))
            assertEquals(question == "那上个月呢", user.contains("最近对话"))
            assertTrue(user.contains(question))
        }
    }

    /** 新问题不吃旧门槛；明确追问仍继承，当前澄清选择仍有优先级。 */
    @Test
    fun onlyFollowUpInheritsPreviousQueryFilters() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成小馆"), row("2026-11-03", 60000, "合成大馆")))
        val previous = JSONObject().put("period", "this_month").put("amountMin", 50000)
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }

        fun expense(question: String, selection: JSONObject? = null): Long {
            val call = FakeTransport.toolCall(
                "ledger_summary", """{"period":"last_month","category":"餐饮","direction":"expense"}""",
            )
            val transport = FakeTransport(listOf(call, FakeTransport.text("查到了\n[[cards:summary]]")))
            val cards = mutableListOf<JSONObject>()
            val result = runBlocking {
                AssistantRuntime(query, transport).run(
                    baseUrl = "https://example.test/v1", apiKey = "test", model = "test", question = question,
                    history = listOf("查本月超过500元的餐饮" to "ok"), previous = previous, selection = selection,
                    onCard = { cards += it },
                )
            }
            assertEquals(question, "ok", result.status)
            return cards.single().getJSONObject("totals").getLong("expense")
        }

        assertEquals(61000L, expense("上月餐饮合计"))
        assertEquals(61000L, expense("上月餐饮合计呢"))
        assertEquals(60000L, expense("那上个月呢"))
        // 完整问句只多了句末语气词，不算省略追问：旧金额门槛不能继续生效。
        assertEquals(61000L, expense("这个月花多了吗"))
        assertEquals(61000L, expense("这个月花得多吗"))
        val selection = JSONObject().put("filters", JSONObject().put("merchant", "合成小馆"))
        assertEquals(1000L, expense("上月合成小馆餐饮合计", selection))
    }

    @Test
    fun monthAndAllAccountsChangeOnlyTheRequestedFilter() = withStore { store ->
        val salary = net.ankio.ledger.data.LedgerAccount(name = "工资账户", amountCents = 0)
        val other = net.ankio.ledger.data.LedgerAccount(name = "日用账户", amountCents = 0)
        val taxi = "交通/打车租车"
        store.merge(listOf(
            row("2026-12-02", 3000, "本月出租车", category = taxi).copy(accountUid = salary.uid),
            row("2026-11-02", 1000, "上月出租车甲", category = taxi).copy(accountUid = salary.uid),
            row("2026-11-03", 2000, "上月出租车乙", category = taxi).copy(accountUid = other.uid),
            row("2026-11-04", 9000, "上月外卖", category = "餐饮").copy(accountUid = salary.uid),
        ), listOf(salary, other))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }
        var carry: JSONObject? = null
        fun ask(question: String, args: String): Long = runBlocking {
            val cards = mutableListOf<JSONObject>()
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_summary", args), FakeTransport.text("查到了\n[[cards:summary]]"),
            ))
            val result = AssistantRuntime(query, transport, setOf(taxi)).run(
                "https://example.test/v1", "test", "test", question, previous = carry,
                onCard = { cards += it }, onCarry = { carry = it },
            )
            assertEquals(question, "ok", result.status)
            cards.single().getJSONObject("totals").getLong("expense")
        }
        assertEquals(3000L, ask("本月从工资账户打车花了多少",
            """{"period":"this_month","category":"交通/打车租车","account":"工资账户","direction":"expense"}"""))
        assertEquals(1000L, ask("上个月呢？", """{"period":"last_month"}"""))
        assertEquals(3000L, ask("改看全部账户", """{"reset":true,"account":"工资账户","period":"this_month","category":"餐饮"}"""))
        assertEquals("", carry?.getString("account"))
        assertEquals("2026-11-01", carry?.getString("from"))
        assertEquals(taxi, carry?.getString("category"))
        assertEquals(2000L, ask("不是全部账户，只看日用账户", """{"period":"last_month","category":"交通/打车租车","account":"日用账户","direction":"expense"}"""))
    }

    @Test
    fun whyThisMonthIncreasedUsesBothPeriodsOfTheLastQuery() = withStore { store ->
        val salary = net.ankio.ledger.data.LedgerAccount(name = "Salary-test", amountCents = 0)
        val cash = net.ankio.ledger.data.LedgerAccount(name = "现金", amountCents = 0)
        val transportCategory = "交通/打车租车"
        store.merge(listOf(
            row("2026-12-07", 3000, "本月工资账户交通", category = transportCategory).copy(accountUid = salary.uid),
            row("2026-12-07", 3000, "本月现金交通", category = transportCategory).copy(accountUid = cash.uid),
            row("2026-11-07", 1000, "同期工资账户交通", category = transportCategory).copy(accountUid = salary.uid),
            row("2026-11-07", 2000, "同期现金交通", category = transportCategory).copy(accountUid = cash.uid),
            row("2026-11-25", 5000, "上月下旬交通", category = transportCategory).copy(accountUid = cash.uid),
            row("2026-12-07", 9000, "本月餐饮").copy(accountUid = cash.uid),
        ), listOf(salary, cash))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
        val history = mutableListOf<Pair<String, String>>()
        val cards = mutableListOf<JSONObject>()
        var carry: JSONObject? = null
        fun ask(question: String, vararg replies: JSONObject, localOnly: Boolean = false): AssistantResult = runBlocking {
            cards.clear()
            val transport = FakeTransport(replies.toList())
            val result = AssistantRuntime(query, transport, setOf(transportCategory)).run(
                "https://example.test/v1", "test", "test", question, history = history.toList(), previous = carry,
                onCard = { cards += it }, onCarry = { carry = it },
            )
            if (localOnly) assertTrue("本机比较不应发出模型请求", transport.requests.isEmpty())
            history += question to result.status
            result
        }
        fun summary(question: String, args: String): Long {
            val result = ask(question, FakeTransport.toolCall("ledger_summary", args),
                FakeTransport.text("查到了\n[[cards:summary]]"))
            assertEquals(question, "ok", result.status)
            return cards.single().getJSONObject("totals").getLong("expense")
        }
        assertEquals(3000L, summary("这个月 Salary-test 账户交通花了多少？",
            """{"period":"this_month","category":"交通/打车租车","account":"Salary-test","direction":"expense"}"""))
        assertEquals(1000L, summary("上个月呢？", """{"period":"last_month"}"""))
        assertEquals(8000L, summary("改看全部账户。", """{"account":"Salary-test"}"""))

        // 即使模型只回了一段话，本机仍应查到两期可核对的交通账单。
        val result = ask("为什么这个月多了？", FakeTransport.text("你可以问我这个月花了多少。"), localOnly = true)
        assertEquals("ok", result.status)
        assertTrue(result.explanation, result.explanation.contains("多花了 30.00 元"))
        assertTrue(result.explanation, result.explanation.contains("光凭账单看不出为什么"))
        val comparison = cards.single()
        assertEquals("compare", comparison.getString("kind"))
        assertEquals(3000L, comparison.getLong("delta"))
        assertEquals("2026-12-01", comparison.getString("from"))
        assertEquals("2026-12-07", comparison.getString("through"))
        assertEquals("2026-11-01", comparison.getString("baseFrom"))
        assertEquals("2026-11-07", comparison.getString("baseThrough"))
        val expectedPeriods = mapOf(
            "detail" to mapOf("本月工资账户交通" to 3000L, "本月现金交通" to 3000L),
            "baseDetail" to mapOf("同期工资账户交通" to 1000L, "同期现金交通" to 2000L),
        )
        for ((key, expected) in expectedPeriods) {
            val records = query.reportRecords(comparison.getJSONObject(key), null, 0, 0).getJSONArray("records")
            assertEquals(2, records.length())
            assertEquals(expected, (0 until records.length()).map(records::getJSONObject).associate {
                it.getString("merchant") to it.getLong("statisticalAmountCents")
            })
        }
    }

    @Test
    fun monthChangeReasonWithoutQueryAsksForScope() = withStore { store ->
        val transport = FakeTransport(emptyList())
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "test", "test", "为什么这个月多了？",
                onCard = { throw AssertionError("没有查询范围时不能出比较卡") },
            )
        }
        assertEquals("needs_clarification", result.status)
        assertTrue(result.explanation.contains("哪一类账单"))
        assertTrue(transport.requests.isEmpty())
    }

    /** 「为什么多了」先给可点基准；点选后按完整月份重算，不拿刚才两笔当整月。 */
    @Test
    fun reasonQuestionOffersClickableBaselinesThenComparesWholeMonths() = withStore { store ->
        store.merge(listOf(
            // 11 月：2 笔共 200 元；10 月：1 笔 100 元。
            row("2026-11-03", 12000, "合成餐馆甲"), row("2026-11-20", 8000, "合成餐馆乙"),
            row("2026-10-05", 10000, "合成餐馆丙"),
        ))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
        val carry = JSONObject()
            .put("from", "2026-11-01").put("through", "2026-11-30")
            .put("direction", "expense").put("category", "餐饮").put("merchant", "").put("keyword", "")
            .put("account", "").put("amountMin", JSONObject.NULL).put("amountMax", JSONObject.NULL)
            .put("tags", org.json.JSONArray()).put("reimbursement", "").put("refund", "")
            .put("exclude", org.json.JSONArray()).put("state", "").put("sort", "amount").put("limit", 2)
            .put("referenceKind", "list")

        // 第一问：只出可点基准，不查模型也不出卡。
        val choices = mutableListOf<JSONObject>()
        val asked = runBlocking {
            AssistantRuntime(query, FakeTransport(emptyList())).run(
                "https://example.test/v1", "test", "test", "为什么多了，还能怎么省？",
                previous = carry, onCard = { throw AssertionError("选基准前不能出比较卡") }, onChoice = { choices += it },
            )
        }
        assertEquals("needs_clarification", asked.status)
        val choice = choices.single()
        assertEquals("reason", choice.getString("field"))
        // 11 月是完整自然月，只给「跟上一个月比」；月均报告只适用于本月至今。
        assertEquals(1, choice.getJSONArray("candidates").length())
        assertEquals("跟上一个月比", choice.getJSONArray("candidates").getString(0))

        // 第二问：点选后按 11 月整月对比 10 月整月。
        val cards = mutableListOf<JSONObject>()
        val compared = runBlocking {
            AssistantRuntime(query, FakeTransport(emptyList())).run(
                "https://example.test/v1", "test", "test", "为什么多了，还能怎么省？",
                previous = carry, selection = JSONObject().put("reason", "跟上一个月比"),
                onCard = { cards += it },
            )
        }
        assertEquals("ok", compared.status)
        val card = cards.single()
        assertEquals("2026-11-01", card.getString("from"))
        assertEquals("2026-10-01", card.getString("baseFrom"))
        assertEquals("2026-10-31", card.getString("baseThrough"))
        assertEquals(20000L, card.getLong("current"))
        assertEquals(10000L, card.getLong("base"))
        // 说清差额来自多记了一笔，而不是拿两笔明细当整月。
        assertTrue(compared.explanation, compared.explanation.contains("100.00 元"))
        assertTrue(compared.explanation, compared.explanation.contains("笔数从 1 笔变成 2 笔"))
        assertTrue(compared.explanation, compared.explanation.contains("平均每笔"))
        assertTrue(compared.explanation, compared.explanation.contains("光凭账单看不出为什么"))
    }

    /** 不是完整自然月时按等长前段比较，避免把 30 天硬当一个月。 */
    @Test
    fun partialRangeComparesEqualLengthPrecedingPeriod() = withStore { store ->
        store.merge(listOf(row("2026-12-05", 5000, "合成当期"), row("2026-11-28", 2000, "合成基期")))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
        val carry = JSONObject()
            .put("from", "2026-12-01").put("through", "2026-12-07")
            .put("direction", "expense").put("category", "").put("merchant", "").put("keyword", "")
            .put("account", "").put("amountMin", JSONObject.NULL).put("amountMax", JSONObject.NULL)
            .put("tags", org.json.JSONArray()).put("reimbursement", "").put("refund", "")
            .put("exclude", org.json.JSONArray()).put("state", "").put("sort", "latest").put("limit", 2)
            .put("referenceKind", "list")
        val choices = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(query, FakeTransport(emptyList())).run(
                "https://example.test/v1", "test", "test", "为什么多了？",
                previous = carry, onCard = {}, onChoice = { choices += it },
            )
        }
        val candidates = choices.single().getJSONArray("candidates")
        // 本月至今可以选月均，也可以选上一个同样长的时段。
        assertEquals(2, candidates.length())
        assertEquals("跟上个同样长的时段比", candidates.getString(1))
        val cards = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(query, FakeTransport(emptyList())).run(
                "https://example.test/v1", "test", "test", "为什么多了？",
                previous = carry, selection = JSONObject().put("reason", "跟上个同样长的时段比"),
                onCard = { cards += it },
            )
        }
        assertEquals("2026-11-24", cards.single().getString("baseFrom"))
        assertEquals("2026-11-30", cards.single().getString("baseThrough"))
    }

    /** 没有周期和基准时在本机澄清，不能让模型替用户挑比较对象。 */
    @Test
    fun vagueComparisonAsksBeforeAnyModelRequest() = withStore { store ->
        val transport = FakeTransport(listOf(FakeTransport.text("你最近花得很多")))
        val choices = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "test", "test", "我最近花得多吗",
                onCard = {}, onChoice = { choices += it },
            )
        }
        assertEquals("needs_clarification", result.status)
        assertTrue(transport.requests.isEmpty())
        assertEquals("comparison", choices.single().getString("field"))
        assertTrue(result.explanation.contains("比较"))
    }

    /** 错金额和消费动机即使由模型返回，也不能混入本机比较事实。 */
    @Test
    fun comparisonUsesLocalFactsAndOffersButDoesNotGiveAdvice() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 3000, "合成当期"), row("2026-10-02", 1000, "合成基期")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", """{"from":"2026-11-01","through":"2026-11-30","baseFrom":"2026-10-01","baseThrough":"2026-10-31"}"""),
            FakeTransport.text("你因情绪低落多花了9999元，建议以后不买外卖。\n[[cards:none]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val choices = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "test", "test", "11月比10月支出多了多少，为什么",
                onCard = { cards += it }, onChoice = { choices += it },
            )
        }
        assertEquals("ok", result.status)
        assertTrue(result.explanation, result.explanation.startsWith("多花了 20.00 元"))
        listOf("11月", "30.00 元", "10月", "10.00 元", "账单看不出为什么").forEach {
            assertTrue(result.explanation, result.explanation.contains(it))
        }
        listOf("9999", "情绪低落", "建议以后").forEach { assertFalse(result.explanation.contains(it)) }
        assertEquals("advice", choices.single().getString("field"))
        // 正文先说差额，具体日期仍可从比较卡和两期账单核对。
        val card = cards.single()
        assertEquals("compare", card.getString("kind"))
        assertEquals("2026-11-01", card.getString("from"))
        assertEquals("2026-10-31", card.getString("baseThrough"))
        assertEquals("EXPENSE", card.getJSONObject("detail").getString("direction"))
        val base = queryBaseRecords(store, cards.single().getJSONObject("baseDetail"))
        assertEquals(1000L, base.getLong("amount"))
        assertEquals(1, base.getJSONArray("records").length())
    }

    @Test
    fun ordinaryComparisonFallsBackWhenModelAddsMotivesOrAdvice() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 3000, "合成本期"), row("2026-11-02", 1000, "合成基期")))
        // 分开验证：单独编原因或单独给建议，都不能借普通查账直接展示。
        for (modelText in listOf("你因为冲动消费花了9999元。", "多花了20元，建议不吃外卖。")) {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_compare", """{"period":"this_month"}"""),
                FakeTransport.text(modelText),
            ))
            val cards = mutableListOf<JSONObject>()
            val choices = mutableListOf<JSONObject>()
            val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
            val result = runBlocking {
                AssistantRuntime(query, transport).run(
                    "https://example.test/v1", "test", "test", "本月比上月支出多多少",
                    onCard = { cards += it }, onChoice = { choices += it },
                )
            }
            assertEquals("ok", result.status)
            assertEquals(2, transport.requests.size)
            assertTrue(result.explanation, result.explanation.startsWith("多花了 20.00 元"))
            assertFalse(result.explanation, listOf("9999", "冲动消费", "不吃外卖").any(result.explanation::contains))
            assertEquals("compare", cards.single().getString("kind"))
            assertEquals("advice", choices.single().getString("field"))
        }
    }

    @Test fun wrongToolCannotSupplyComparisonFactsOrUnrequestedAdvice() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 3000, "合成当期")))
        for (script in listOf(
            listOf(FakeTransport.toolCall("ledger_summary", """{"period":"last_month"}"""),
                FakeTransport.text("多花9999元，因为情绪低落；建议减少消费。")),
            listOf(FakeTransport.text("多花9999元，因为情绪低落；建议减少消费。")),
        )) {
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, FakeTransport(script)).run(
                    "https://example.test/v1", "test", "test", "11月比10月支出多了多少，为什么", onCard = {},
                )
            }
            assertEquals("needs_clarification", result.status)
            listOf("9999", "情绪低落", "建议减少").forEach { assertFalse(result.explanation.contains(it)) }
        }
    }

    @Test fun comparisonChoicePreservesOriginalAccountAndCategory() = withStore { store ->
        val salary = net.ankio.ledger.data.LedgerAccount(name = "工资账户", amountCents = 0)
        val other = net.ankio.ledger.data.LedgerAccount(name = "日用账户", amountCents = 0)
        store.merge(listOf(
            row("2026-12-01", 3000, "出租车", category = "交通/打车租车").copy(accountUid = salary.uid),
            row("2026-11-01", 1000, "出租车", category = "交通/打车租车").copy(accountUid = salary.uid),
            row("2026-12-01", 9000, "外卖").copy(accountUid = salary.uid),
            row("2026-12-01", 8000, "出租车", category = "交通/打车租车").copy(accountUid = other.uid),
        ), listOf(salary, other))
        val transport = FakeTransport(listOf(FakeTransport.toolCall("ledger_compare",
            """{"account":"工资账户","category":"交通/打车租车","direction":"expense","baseline":"recent_three_months"}"""), FakeTransport.text("乱写")))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                "https://example.test/v1", "test", "test", "最近从工资账户打车花得多吗",
                selection = JSONObject().put("comparison", "本月至今与上月同期"), onCard = { cards += it },
            )
        }
        assertEquals("ok", result.status)
        assertEquals(3000L, cards.single().getLong("current"))
        assertEquals(1000L, cards.single().getLong("base"))
        assertEquals("工资账户", cards.single().getJSONObject("detail").getJSONObject("carry").getString("account"))
        assertTrue(transport.requests.first().toString().contains("工资账户"))
    }

    @Test fun followUpKeepsTheDisplayedComparisonScope() = withStore { store ->
        val taxi = "交通/打车租车"
        store.merge(listOf(
            row("2026-12-02", 3000, "出租车", category = taxi),
            row("2026-11-02", 1000, "出租车", category = taxi),
            row("2026-12-02", 9000, "外卖"), row("2026-11-02", 2000, "外卖"),
        ))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", """{"period":"this_month","category":"交通/打车租车"}"""),
            FakeTransport.toolCall("ledger_summary", """{"period":"this_month","category":"餐饮"}""", "call_2"),
            FakeTransport.text("本月打车多花了 20 元"),
        ))
        val cards = mutableListOf<JSONObject>()
        var carry: JSONObject? = null
        val result = runBlocking {
            AssistantRuntime(query, transport).run("https://example.test/v1", "test", "test", "本月比上月打车多花多少",
                onCard = { cards += it }, onCarry = { carry = it })
        }
        assertEquals("ok", result.status)
        assertEquals(2000L, cards.single().getLong("delta"))
        cards.clear()
        val noNetwork = FakeTransport(emptyList())
        val followUp = runBlocking {
            AssistantRuntime(query, noNetwork).run("https://example.test/v1", "test", "test", "为什么这个月多了？",
                previous = carry, onCard = { cards += it })
        }
        assertEquals("ok", followUp.status)
        assertEquals(2000L, cards.single().getLong("delta"))
        assertTrue(noNetwork.requests.isEmpty())
    }

    @Test fun selectedMonthlyAverageDoesNotSilentlyCompareCountsToLastMonth() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 3000, "本期"), row("2026-11-02", 1000, "同期")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", """{"period":"this_month","metric":"count"}"""),
            FakeTransport.text("和上月同期一样多"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }, transport).run(
                "https://example.test/v1", "test", "test", "最近花得多吗？只看笔数",
                selection = JSONObject().put("comparison", "本月至今与前三个月同期月均"), onCard = { cards += it },
            )
        }
        assertEquals("unsupported", result.status)
        assertTrue(result.explanation, result.explanation.contains("笔数"))
        assertTrue(cards.isEmpty())
    }

    private fun queryBaseRecords(store: LedgerStore, detail: JSONObject) =
        AssistantQueryService(store, zone).reportRecords(detail, null, 0, 0)

    /** 追问只回放最近一轮查询；更早的无关主题不随请求发给模型。 */
    @Test
    fun followUpReplaySendsOnlyRelevantTurn() = withStore { store ->
        val transport = FakeTransport(listOf(FakeTransport.text("好的")))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "那上个月呢",
                history = listOf("今年工资收入合计" to "ok", "本月交通支出合计" to "ok"),
                onCard = {},
            )
        }
        val messages = transport.requests.single().getJSONArray("messages")
        val user = (0 until messages.length()).map(messages::getJSONObject)
            .single { it.getString("role") == "user" }.getString("content")
        assertTrue(user.contains("本月交通支出合计"))
        // 历史在预算内完整回放；只有超出预算的更早轮次才会被压成要点。
        assertTrue(user.contains("今年工资收入合计"))
        assertTrue(user.contains("那上个月呢"))
    }

    /** “不要金额”里的“金额”不是金额请求：只问笔数时不能把金额一起发出去。 */
    @Test
    fun negatedAmountKeepsCountOnlyProjection() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成外卖"), row("2026-11-03", 2000, "合成咖啡")))
        val question = "上月支出只看笔数，不要金额"
        val args = """{"period":"last_month","direction":"expense","metric":"both"}"""
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", args),
            FakeTransport.text("共两笔\n[[cards:summary]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = question, onCard = { cards += it },
            )
        }
        assertEquals("ok", result.status)
        // 本机完整卡片仍保留金额，出站只放行笔数。
        assertEquals(3000L, cards.single().getJSONObject("totals").getLong("expense"))
        val messages = transport.requests.last().getJSONArray("messages")
        val tool = (0 until messages.length()).map(messages::getJSONObject).single { it.getString("role") == "tool" }
        val totals = JSONObject(tool.getString("content")).getJSONObject("summary").getJSONObject("totals")
        assertEquals(setOf("expenseCount"), totals.keys().asSequence().toSet())
        assertEquals(2L, totals.getLong("expenseCount"))
    }

    /** 普通笔数对比：模型漏传 metric 时，本机也必须先按笔数计算，而不是剪掉金额字段冒充。 */
    @Test
    fun countComparisonRunsLocallyAsCount() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, "合成本月甲"), row("2026-11-03", 2000, "合成本月乙"),
            row("2026-10-02", 500, "合成上月"),
        ))
        val args = """{"from":"2026-11-01","through":"2026-11-30","baseFrom":"2026-10-01","baseThrough":"2026-10-31","direction":"expense"}"""
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", args),
            FakeTransport.text("本月比上月多一笔\n[[cards:compare]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "本月和上月比，只看支出笔数", onCard = { cards += it },
            )
        }
        assertEquals("ok", result.status)
        assertEquals("本月比上月多一笔", result.explanation)
        // 本机卡片就是按笔数算出来的对比，模型参数缺失没有让它退回金额。
        val card = cards.single()
        assertEquals("count", card.getString("metric"))
        assertEquals(2L, card.getLong("current"))
        assertEquals(1L, card.getLong("base"))
        val messages = transport.requests.last().getJSONArray("messages")
        val tool = (0 until messages.length()).map(messages::getJSONObject).single { it.getString("role") == "tool" }
        val summary = JSONObject(tool.getString("content")).getJSONObject("summary")
        assertEquals("count", summary.getString("metric"))
        assertEquals(2L, summary.getLong("current"))
        assertEquals(1L, summary.getLong("base"))
        assertEquals(1L, summary.getLong("delta"))
        // 笔数对比不产生百分比。
        assertFalse(summary.has("ratio"))
    }

    /** 结余走势每期只发送本机算好的净额，首次投影和回放保持一致。 */
    @Test
    fun balanceTrendSendsOnlyNetPerBucket() = withStore { store ->
        store.merge(listOf(
            row("2026-09-05", 10000, "合成收入", category = "工资", direction = Direction.INCOME),
            row("2026-09-06", 3000, "合成支出"),
            row("2026-10-05", 5000, "合成收入", category = "工资", direction = Direction.INCOME),
            row("2026-10-06", 2000, "合成支出"),
            row("2026-11-05", 1000, "合成支出"),
        ))
        val args = """{"from":"2026-09-01","through":"2026-11-30","groupBy":"month"}"""
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_trend", args),
            FakeTransport.toolCall("ledger_trend", args, "call_2"),
            FakeTransport.text("结余走势见下"),
        ))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "最近三个月的结余走势", onCard = {},
            )
        }
        assertEquals("ok", result.status)
        val nets = listOf(7000L, 3000L, -1000L)
        transport.requests.drop(1).forEach { request ->
            val messages = request.getJSONArray("messages")
            val tools = (0 until messages.length()).map(messages::getJSONObject).filter { it.getString("role") == "tool" }
            assertEquals(if (request === transport.requests[1]) 1 else 2, tools.size)
            tools.forEach { tool ->
                val series = JSONObject(tool.getString("content")).getJSONObject("summary").getJSONArray("series")
                assertEquals(3, series.length())
                for (i in 0 until series.length()) {
                    val bucket = series.getJSONObject(i)
                    if (i == 2) assertEquals(setOf("from", "through"), bucket.keys().asSequence().toSet())
                    else {
                        assertEquals(setOf("from", "through", "balance"), bucket.keys().asSequence().toSet())
                        assertEquals(nets[i], bucket.getLong("balance"))
                    }
                }
            }
        }
    }

    /** 追问沿用上一轮口径：省略式追问不重说「结余」也要按结余发送每期净额。 */
    @Test
    fun followUpInheritsPreviousMetric() = withStore { store ->
        store.merge(listOf(
            row("2026-09-05", 10000, "合成收入", category = "工资", direction = Direction.INCOME),
            row("2026-09-06", 3000, "合成支出"),
            row("2026-10-05", 5000, "合成收入", category = "工资", direction = Direction.INCOME),
            row("2026-10-06", 2000, "合成支出"),
            row("2026-11-05", 600, "合成支出"), row("2026-11-06", 400, "合成支出"),
        ))
        // 固定时钟：last_month 必须落在账本有数据的 11 月，否则换年后测试会因无账单失败。
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }
        var carry: JSONObject? = null
        // 第一轮：结余走势，口径要随 carry 一起保存。
        runBlocking {
            AssistantRuntime(query, FakeTransport(listOf(
                FakeTransport.toolCall("ledger_trend", """{"from":"2026-09-01","through":"2026-11-30","groupBy":"month"}"""),
                FakeTransport.text("结余走势见下"),
            ))).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "最近三个月的结余走势", onCard = {}, onCarry = { carry = it },
            )
        }
        assertEquals("balance", carry?.optString("metric"))

        // 第二轮：追问不重说口径，仍按结余只发每期净额。
        val followUp = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_trend", """{"period":"last_month","groupBy":"month"}"""),
            FakeTransport.text("上月结余见下"),
        ))
        runBlocking {
            AssistantRuntime(query, followUp).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "上月多少呢", previous = carry, onCard = {},
            )
        }
        val messages = followUp.requests.last().getJSONArray("messages")
        val tool = (0 until messages.length()).map(messages::getJSONObject).single { it.getString("role") == "tool" }
        val series = JSONObject(tool.getString("content")).getJSONObject("summary").getJSONArray("series")
        assertTrue(series.length() > 0)
        for (i in 0 until series.length()) {
            assertEquals(setOf("from", "through", "balance"), series.getJSONObject(i).keys().asSequence().toSet())
        }
    }

    /** 追问沿用笔数口径时，模型给出的合法 metric 不能被本机改回金额。 */
    @Test
    fun followUpKeepsModelCountMetric() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, "合成本月甲"), row("2026-11-03", 2000, "合成本月乙"),
            row("2026-10-02", 500, "合成上月"),
        ))
        val previous = JSONObject().put("metric", "count")
            .put("from", "2026-11-01").put("through", "2026-11-30")
        val args = """{"from":"2026-11-01","through":"2026-11-30","baseFrom":"2026-10-01","baseThrough":"2026-10-31","direction":"expense","metric":"count"}"""
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", args),
            FakeTransport.text("本月比上月多一笔\n[[cards:compare]]"),
        ))
        val cards = mutableListOf<JSONObject>()
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "那上个月呢", previous = previous, onCard = { cards += it },
            )
        }
        // 卡片的 metric 和数值都是笔数口径；修复前会被强制改回金额（3000/500）。
        assertEquals("count", cards.single().getString("metric"))
        assertEquals(2L, cards.single().getLong("current"))
        assertEquals(1L, cards.single().getLong("base"))
    }

    /** 同义的否定说法也要按笔数出站，不能因为只枚举了固定短语就把金额一起发出去。 */
    @Test
    fun synonymNegationKeepsCountOnlyProjection() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成外卖"), row("2026-11-03", 2000, "合成咖啡")))
        // 否定词在指标词前后都要认；「类别」里的「别」不能被当成否定。
        val questions = listOf(
            "上个月不要算金额，就说几笔",
            "上个月金额不用算了，就说几笔",
            "上个月金额不看，就说几笔",
            "上个月金额，不用算了，就说几笔",
            "上个月别提金额，就说几笔",
            "上个月金额，别再说了，就看几笔",
            "上个月金额，别再提了，就看几笔",
            "上个月金额别给我，就说几笔",
            "上个月各类别笔数是多少",
            "上个月按类别看笔数",
            "上个月分类别统计笔数",
            // 「类别看」位于「笔数」之后，也不能被后置扫描当成「别看」。
            "上个月笔数，按类别看",
        )
        for (question in questions) {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_summary", """{"period":"last_month","direction":"expense","metric":"both"}"""),
                FakeTransport.text("共两笔\n[[cards:summary]]"),
            ))
            runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                    baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                    question = question, onCard = {},
                )
            }
            val messages = transport.requests.last().getJSONArray("messages")
            val tool = (0 until messages.length()).map(messages::getJSONObject).single { it.getString("role") == "tool" }
            val totals = JSONObject(tool.getString("content")).getJSONObject("summary").getJSONObject("totals")
            assertEquals(question, setOf("expenseCount"), totals.keys().asSequence().toSet())
        }
    }

    /** 两种指标都被明确排除时，本轮不发送任何统计字段，不能默认回落成 both。 */
    @Test
    fun bothMetricsExcludedSendsNoStats() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成外卖"), row("2026-11-03", 2000, "合成咖啡")))
        for (question in listOf("上个月金额和笔数都不要", "上个月不要金额，也不要笔数")) {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_summary", """{"period":"last_month","direction":"expense","metric":"both"}"""),
                FakeTransport.text("已按你的要求不统计\n[[cards:none]]"),
            ))
            runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                    baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                    question = question, onCard = {},
                )
            }
            val messages = transport.requests.last().getJSONArray("messages")
            val tool = (0 until messages.length()).map(messages::getJSONObject).single { it.getString("role") == "tool" }
            val content = JSONObject(tool.getString("content"))
            assertEquals(question, "ok", content.getString("status"))
            assertFalse(question, content.has("summary"))
        }
    }

    /** 否定只约束它指向的指标，分类排除不能改变实际发送的统计口径。 */
    @Test
    fun metricDenialOnlySuppressesItsTarget() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, "合成外卖"),
            row("2026-11-03", 2000, "合成咖啡"),
            row("2026-11-04", 4000, "合成出行", category = "交通"),
        ))
        val cases = listOf(
            Triple("上个月金额和笔数全都不要", """{"period":"last_month","direction":"expense","metric":"both"}""", emptySet<String>()),
            Triple("上个月看笔数，不要算金额", """{"period":"last_month","direction":"expense","metric":"both"}""", setOf("expenseCount")),
            Triple("上个月笔数，不看交通", """{"period":"last_month","direction":"expense","metric":"both","exclude":["交通"]}""", setOf("expenseCount")),
            Triple("上个月不要结余，只看支出金额", """{"period":"last_month","direction":"expense","metric":"amount"}""", setOf("expense")),
            Triple("上个月不要金额和结余", """{"period":"last_month","direction":"expense","metric":"both"}""", emptySet()),
            Triple("上个月不要结余和金额，只看笔数", """{"period":"last_month","direction":"expense","metric":"both"}""", setOf("expenseCount")),
            Triple("上个月不要金额、笔数和结余", """{"period":"last_month","direction":"expense","metric":"both"}""", emptySet()),
            Triple("上个月不要金额，只看结余", """{"period":"last_month","direction":"expense","metric":"both"}""", setOf("balance")),
        )
        for ((question, arguments, fields) in cases) {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_summary", arguments),
                FakeTransport.text("已查询\n[[cards:none]]"),
            ))
            runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                    baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                    question = question, onCard = {},
                )
            }
            val messages = transport.requests.last().getJSONArray("messages")
            val tool = (0 until messages.length()).map(messages::getJSONObject).single { it.getString("role") == "tool" }
            val payload = JSONObject(tool.getString("content"))
            assertEquals(question, "ok", payload.getString("status"))
            val summary = payload.optJSONObject("summary")
            assertEquals(question, fields, summary?.getJSONObject("totals")?.keys()?.asSequence()?.toSet().orEmpty())
            assertEquals(question, fields.isNotEmpty(), summary != null)
        }
    }

    /** 完整问句带「呢」也不回放历史，旧金额门槛不能继续生效。 */
    @Test
    fun fullQuestionWithParticleDoesNotReplayHistory() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成小馆"), row("2026-11-03", 60000, "合成大馆")))
        val transport = FakeTransport(listOf(FakeTransport.text("这个月花了 610 元")))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "这个月花了多少呢",
                history = listOf("上月餐饮合计" to "ok"),
                previous = JSONObject().put("amountMin", 50000),
                onCard = {},
            )
        }
        val messages = transport.requests.single().getJSONArray("messages")
        val user = (0 until messages.length()).map(messages::getJSONObject)
            .single { it.getString("role") == "user" }.getString("content")
        assertFalse(user.contains("最近对话"))
        assertTrue(user.contains("这个月花了多少呢"))
    }

    /** 结余追问时模型改用排行，也不能把收支金额发出去。 */
    @Test
    fun balanceFollowUpDoesNotLeakBreakdownAmounts() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成外卖"), row("2026-11-03", 2000, "合成咖啡")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_breakdown", """{"period":"last_month","groupBy":"category"}"""),
            FakeTransport.text("上月结余见下\n[[cards:none]]"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "那上月呢", previous = JSONObject().put("metric", "balance"), onCard = {},
            )
        }
        val messages = transport.requests.last().getJSONArray("messages")
        val tool = (0 until messages.length()).map(messages::getJSONObject).single { it.getString("role") == "tool" }
        assertFalse(JSONObject(tool.getString("content")).has("summary"))
    }

    /** 月报口径的例外不能因为同时给了自定义基期而绕过继承的笔数口径。 */
    @Test
    fun compareKeepsInheritedCountEvenWithBaselineAndBase() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, "合成本月甲"), row("2026-11-03", 2000, "合成本月乙"),
            row("2026-10-02", 500, "合成上月"),
        ))
        val args = """{"from":"2026-11-01","through":"2026-11-30","baseFrom":"2026-10-01","baseThrough":"2026-10-31","direction":"expense","metric":"amount","baseline":"recent_three_months"}"""
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_compare", args),
            FakeTransport.text("上月对比见下\n[[cards:compare]]"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "那上个月呢", previous = JSONObject().put("metric", "count"), onCard = {},
            )
        }
        val messages = transport.requests.last().getJSONArray("messages")
        val tool = (0 until messages.length()).map(messages::getJSONObject).single { it.getString("role") == "tool" }
        val summary = JSONObject(tool.getString("content")).getJSONObject("summary")
        // 带自定义基期时不是月报，仍按继承的笔数口径计算和发送。
        assertEquals("count", summary.getString("metric"))
        assertEquals(2L, summary.getLong("current"))
    }

    /** 结余不沿用历史、模型参数或澄清选择中的单一收支方向，其余筛选不变。 */
    @Test
    fun balanceQuestionClearsEveryDirectionSource() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, "合成支出"),
            row("2026-11-03", 5000, "合成收入", category = "工资", direction = Direction.INCOME),
        ))
        val previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("direction", "EXPENSE")
        val selection = JSONObject().put("filters", JSONObject().put("direction", "expense"))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"period":"last_month","direction":"expense"}"""),
            FakeTransport.toolCall("ledger_summary", """{"period":"last_month"}""", "call_2"),
            FakeTransport.text("查到了"),
        ))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }, transport).run(
                baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                question = "那上月结余是多少", previous = previous, selection = selection, onCard = {},
            )
        }
        assertEquals("ok", result.status)
        transport.requests.drop(1).forEach { request ->
            val messages = request.getJSONArray("messages")
            (0 until messages.length()).map(messages::getJSONObject).filter { it.getString("role") == "tool" }.forEach { tool ->
                val summary = JSONObject(tool.getString("content")).getJSONObject("summary")
                assertFalse(summary.has("direction"))
                val totals = summary.getJSONObject("totals")
                assertEquals(setOf("balance"), totals.keys().asSequence().toSet())
                assertEquals(4000L, totals.getLong("balance"))
            }
        }
        // 不能修改调用者保存的条件副本，下一轮可能仍需原方向。
        assertEquals("EXPENSE", previous.getString("direction"))
        assertEquals("expense", selection.getJSONObject("filters").getString("direction"))
    }

    /** 同时问金额和笔数时保留两项；只问多少笔、支出笔数时不得顺带金额。 */
    @Test
    fun requestedMetricCombinationsSurviveRepeatedReplay() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "合成外卖"), row("2026-11-03", 2000, "合成咖啡")))
        val args = """{"from":"2026-11-01","through":"2026-11-30","direction":"expense","metric":"both"}"""
        val questions = listOf(
            "上月餐饮花了多少钱、一共几笔" to setOf("expense", "expenseCount"),
            "上月餐饮金额和多少笔" to setOf("expense", "expenseCount"),
            "上月餐饮多少笔" to setOf("expenseCount"),
            "上月支出笔数" to setOf("expenseCount"),
        )
        for ((question, expected) in questions) {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_summary", args),
                FakeTransport.toolCall("ledger_summary", args, "call_2"),
                FakeTransport.text("查到了"),
            ))
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                    baseUrl = "https://example.test/v1", apiKey = "test", model = "test", question = question, onCard = {},
                )
            }
            assertEquals(question, "ok", result.status)
            assertEquals(3, transport.requests.size)
            transport.requests.drop(1).forEach { request ->
                val messages = request.getJSONArray("messages")
                (0 until messages.length()).map(messages::getJSONObject).filter { it.getString("role") == "tool" }.forEach { tool ->
                    val totals = JSONObject(tool.getString("content")).getJSONObject("summary").getJSONObject("totals")
                    assertEquals(question, expected, totals.keys().asSequence().toSet())
                    assertEquals(2L, totals.getLong("expenseCount"))
                    if ("expense" in expected) assertEquals(3000L, totals.getLong("expense"))
                }
            }
        }
    }

    /** 解释生成失败时，已产出的卡片仍然可用。 */
    @Test
    fun explanationFailureKeepsCard() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 4500, "商户A")))
        val complete = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30"}"""),
        ))
        val transport = object : AssistantTransport by complete {
            var streamCalls = 0
            override fun stream(url: String, apiKey: String, body: JSONObject) = kotlinx.coroutines.flow.flow {
                if (++streamCalls == 2) emit(FakeTransport.error("模型错误回显：张三"))
            }
        }
        val cards = mutableListOf<JSONObject>()
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月花了多少", onCard = { cards += it },
            )
        }
        assertEquals("failed", result.status)
        assertEquals(2, transport.streamCalls)
        assertEquals(1, complete.requests.size)
        assertFalse(result.error.contains("张三"))
        assertEquals(1, cards.size)
        assertEquals(4500L, cards[0].getJSONObject("totals").getLong("expense"))
    }

    @Test
    fun budgetAnswerStaysLocalAndDistinguishesUnsetFromReadFailure() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 12561, "合成预算商户")))
        fun run(question: String = "本月预算用了多少", limit: () -> Long): Pair<AssistantResult, FakeTransport> {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_budget", """{"period":"this_month"}"""),
                FakeTransport.text("本月预算为 0 元"),
            ))
            val service = AssistantQueryService(store, zone, monthlyLimit = limit) { LocalDate.parse("2026-11-20") }
            val result = runBlocking {
                AssistantRuntime(service, transport).run("https://example.test/v1", "k", "m", question, onCard = {})
            }
            return result to transport
        }
        val (configured, transport) = run { 21844L }
        assertEquals("ok", configured.status)
        assertTrue(configured.explanation.contains("已用 125.61 元"))
        assertTrue(configured.explanation.contains("剩余 92.83 元"))
        val messages = transport.requests.last().getJSONArray("messages")
        val payload = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
        assertEquals(setOf("status"), payload.keys().asSequence().toSet())
        assertFalse(transport.requests.last().toString().contains("合成预算商户"))
        val (comparison, _) = run("把本月支出和预算比较一下") { 21844L }
        assertEquals("ok", comparison.status)
        assertTrue(comparison.explanation, comparison.explanation.contains("剩余 92.83 元"))
        val (unset, _) = run { 0L }
        assertEquals("ok", unset.status)
        assertTrue(unset.explanation.contains("尚未设置"))
        val (unavailable, _) = run { error("合成读取失败") }
        assertEquals("unavailable", unavailable.status)
        assertEquals("本地查询暂时不可用", unavailable.explanation)
    }

    @Test
    fun confirmationStatusQuestionStillQueriesTheLedger() = withStore { store ->
        for (question in listOf(
            "确认这笔退款入账了吗？",
            "请帮我确认这笔退款的入账状态",
            "请帮我确认这笔退款是待确认还是已入账？",
            "请帮我确认这笔退款是否已入账，谢谢",
        )) {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_list", """{"period":"this_month","refund":"any"}"""),
                FakeTransport.text("收到"),
            ))
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                    "https://example.test/v1", "k", "m", question, onCard = {},
                )
            }
            assertEquals(question, "no_match", result.status)
            assertTrue(transport.requests.isNotEmpty())
        }
    }

    @Test
    fun hypotheticalBudgetQuestionCanReadWithoutChangingLimit() = withStore { store ->
        val transport = FakeTransport(listOf(FakeTransport.text("可以查询当前预算，但暂不支持假设计算。")))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "k", "m", "请帮我看预算如果调高 500 元后还剩多少？", onCard = {},
            )
        }
        assertTrue(transport.requests.isNotEmpty())
        assertFalse(result.explanation.contains("请在账本页面手动处理"))
    }

    @Test
    fun reimbursableRefundAnswerIncludesOriginalPaymentAndUnknownSettlement() = withStore { store ->
        val record = row("2026-11-02", 8000, "合成报销商户")
        val refund = net.ankio.ledger.core.RefundInfo("alipay", 10000, 2000, "cumulative", null)
        store.merge(listOf(record.copy(bill = record.bill.copy(refund = refund), requiresReimbursement = true)))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_list", """{"from":"2026-11-01","through":"2026-11-30","refund":"any","reimbursement":"required"}"""),
            FakeTransport.text("已结清"),
        ))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "k", "m", "查需要报销的退款", onCard = {},
            )
        }
        assertEquals("ok", result.status)
        assertTrue(result.explanation.contains("需要报销的已入账退款"))
        assertTrue(result.explanation, result.explanation.contains("原付 100.00 元"))
        assertTrue(result.explanation.contains("账本未记录这些账单是否已结清"))
    }

    @Test
    fun refundAggregateCannotExposeNetPayment() = withStore { store ->
        val record = row("2026-11-02", 8000, "合成退款商户")
        val refund = net.ankio.ledger.core.RefundInfo("alipay", 10000, 2000)
        store.merge(listOf(record.copy(bill = record.bill.copy(refund = refund))))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_summary", """{"from":"2026-11-01","through":"2026-11-30","direction":"expense","refund":"any"}"""),
            FakeTransport.text("退款总额为 80 元"),
        ))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "k", "m", "这段时间支出是多少？", onCard = {},
            )
        }
        assertEquals("unsupported", result.status)
        assertTrue(result.explanation.contains("暂不支持汇总退款金额"))
        val messages = transport.requests.last().getJSONArray("messages")
        val payload = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
        assertEquals(setOf("status"), payload.keys().asSequence().toSet())
        assertEquals("unsupported", payload.getString("status"))
    }

    @Test
    fun refundTotalAsksForTheTimeBasisBeforeAnyModelRequest() = withStore { store ->
        val record = row("2026-11-02", 8000, "合成退款商户")
        val refund = net.ankio.ledger.core.RefundInfo("alipay", 10000, 2000)
        store.merge(listOf(record.copy(bill = record.bill.copy(refund = refund))))
        for (question in listOf("2026 年 11 月退款总额是多少？", "这段时间一共退了多少钱？", "这个月退了多少钱")) {
            val transport = FakeTransport(listOf(FakeTransport.text("退款总额是 80 元。")))
            val choices = mutableListOf<JSONObject>()
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                    "https://example.test/v1", "k", "m", question, onCard = {}, onChoice = { choices += it },
                )
            }
            assertEquals(question, "needs_clarification", result.status)
            // 先让用户选口径，不能由模型挑一个时间或拿普通支出顶替。
            assertEquals("refundKind", choices.single().getString("field"))
            assertEquals(2, choices.single().getJSONArray("candidates").length())
            assertTrue(transport.requests.isEmpty())
        }
    }

    /** 两种退款口径分开算：按记录时间是增量，按消费时间是原单累计已退。 */
    @Test
    fun refundTotalsDistinguishRecordedIncrementFromConsumedRefund() = withStore { store ->
        // 11 月消费 100 元，先退 20（11 月记），再退 10（12 月记）。
        val payment = row("2026-11-02", 10000, "合成退款商户").bill.copy(transactionId = "SYNTH-PAY-1")
        val capture = Capture(Source.OCR, "shake:com.tencent.mm", "合成付款页面", at("2026-11-02"))
        store.ingest(capture, payment)
        store.ingest(capture.copy(text = "合成退款页", receivedAt = at("2026-11-05")),
            payment.copy(amountCents = 8000, refund = net.ankio.ledger.core.RefundInfo("wechat", 10000, 2000)))
        store.ingest(capture.copy(text = "合成退款页", receivedAt = at("2026-12-03")),
            payment.copy(amountCents = 7000, refund = net.ankio.ledger.core.RefundInfo("wechat", 10000, 3000)))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }

        // 11 月按记录时间：只算 11 月记的那 20 元。
        val november = runBlocking {
            AssistantRuntime(query, FakeTransport(emptyList())).run(
                "https://example.test/v1", "k", "m", "上个月退了多少钱",
                selection = JSONObject().put("refundKind", "这段时间新记的退款"), onCard = {},
            )
        }
        assertEquals("ok", november.status)
        assertTrue(november.explanation, november.explanation.contains("20.00 元"))

        // 11 月按消费时间：这笔 11 月消费到现在累计退了 30 元。
        val consumed = runBlocking {
            AssistantRuntime(query, FakeTransport(emptyList())).run(
                "https://example.test/v1", "k", "m", "上个月退了多少钱",
                selection = JSONObject().put("refundKind", "这段时间消费后来退的"), onCard = {},
            )
        }
        assertTrue(consumed.explanation, consumed.explanation.contains("30.00 元"))
    }

    /** 待回款只算已提交的申请；只标记需报销的支出单列，不并进金额。 */
    @Test
    fun reimbursementOutstandingSplitsSubmittedClaimsFromMarkedOnlyExpenses() = withStore { store ->
        val submittedRecord = store.saveEdited(row("2026-11-02", 10000, "合成已提交").copy(requiresReimbursement = true))
        val draftRecord = store.saveEdited(row("2026-11-03", 6000, "合成草稿单").copy(requiresReimbursement = true))
        store.saveEdited(row("2026-11-04", 3000, "合成只标记").copy(requiresReimbursement = true))
        val db = store.writableDatabase
        val submittedClaim = "11111111-1111-4111-8111-111111111111"
        val draftClaim = "22222222-2222-4222-8222-222222222222"
        fun claim(uid: String, submittedAt: Long) = db.execSQL(
            "INSERT INTO reimbursement_claims(uid,payload) VALUES(?,?)",
            arrayOf(uid, JSONObject().put("uid", uid).put("title", "合成报销").put("submittedAt", submittedAt).toString()),
        )
        fun expense(uid: String, requested: Long) = db.execSQL(
            "INSERT INTO reimbursement_expenses(record_uid,payload) VALUES(?,?)",
            arrayOf(uid, JSONObject().put("recordUid", uid).put("requestedCents", requested).toString()),
        )
        fun item(recordUid: String, claimUid: String) = db.execSQL(
            "INSERT INTO reimbursement_items(record_uid,claim_uid) VALUES(?,?)", arrayOf(recordUid, claimUid),
        )
        // 已提交：申请 80 元；草稿单：申请 60 元但不该计入；回款 30 元只归已提交那张。
        claim(submittedClaim, at("2026-11-10"))
        claim(draftClaim, 0L)
        expense(submittedRecord.uid, 8000)
        expense(draftRecord.uid, 6000)
        item(submittedRecord.uid, submittedClaim)
        item(draftRecord.uid, draftClaim)
        db.execSQL(
            "INSERT INTO reimbursement_repayments(uid,claim_uid,source_uid,amount,received_at,note) VALUES(?,?,?,?,?,?)",
            arrayOf("33333333-3333-4333-8333-333333333333", submittedClaim, null, 3000L, at("2026-11-20"), ""),
        )

        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") },
                FakeTransport(emptyList())).run(
                "https://example.test/v1", "k", "m", "还有多少报销没到账？", onCard = {},
            )
        }
        assertEquals("ok", result.status)
        // 80 - 30 = 50；草稿单的 60 元和只标记的 3000 分都不能并进来。
        assertTrue(result.explanation, result.explanation.contains("还有 50.00 元没回款"))
        assertTrue(result.explanation, result.explanation.contains("1 笔只标了需报销"))
        assertFalse(result.explanation, result.explanation.contains("140.00 元"))
    }

    @Test
    fun pendingSingleRefundShowsRecordedEvidenceAndReasonWithoutNetPayment() = withStore { store ->
        val payment = row("2026-11-02", 10000, "合成退款商户").bill.copy(transactionId = "SYNTHETIC-PAYMENT")
        val capture = Capture(Source.OCR, "shake:com.tencent.mm", "合成付款页面", at("2026-11-02"))
        store.ingest(capture, payment)
        fun refund(amount: Long, time: Long) = store.ingest(
            capture.copy(text = "合成成功退款页面", receivedAt = time),
            payment.copy(amountCents = 10000 - amount, refund = net.ankio.ledger.core.RefundInfo("wechat", 10000, amount, "single", "REFUND-A")),
        ) as net.ankio.ledger.data.IngestResult.Saved
        assertTrue(refund(3000, at("2026-11-03")).updated)
        val pending = refund(4000, at("2026-11-04")).record
        assertEquals(RecordState.REVIEW, pending.state)
        assertTrue(pending.reason.contains("冲突"))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_list", """{"from":"2026-11-01","through":"2026-11-30","refund":"any","state":"review"}"""),
            FakeTransport.text("收到"),
        ))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "k", "m", "这笔退款为什么还是待确认？", onCard = {},
            )
        }
        assertEquals("ok", result.status)
        assertTrue(result.explanation.contains("本次成功退款 40.00 元"))
        assertTrue(result.explanation.contains("实付待核实"))
        assertTrue(result.explanation.contains(pending.reason))
        assertFalse(result.explanation.contains("60.00 元"))
        assertFalse(transport.requests.last().toString().contains(pending.reason))
    }

    @Test
    fun pendingBillCountIncludesRowsBeyondDisplayLimit() = withStore { store ->
        store.merge((1..21).map { row("2026-11-02", 1000, "合成商户$it").copy(state = RecordState.REVIEW) })
        val transport = FakeTransport(listOf(
            FakeTransport.toolCall("ledger_list", """{"from":"2026-11-01","through":"2026-11-30","state":"review"}"""),
            FakeTransport.text("收到"),
        ))
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "k", "m", "有多少笔待确认账单？", onCard = {},
            )
        }
        assertEquals("ok", result.status)
        assertTrue(result.explanation.contains("共 21 笔待确认账单"))
        assertTrue(result.explanation.contains("本次列出 20 笔"))
    }

    @Test
    fun streamedUndeclaredToolSuppressesFalseSuccess() = withStore { store ->
        val transport = object : AssistantTransport {
            override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject =
                error("非空流不得重试")

            override fun stream(url: String, apiKey: String, body: JSONObject) = kotlinx.coroutines.flow.flow {
                emit(JSONObject("""{"choices":[{"delta":{"content":"已成功调高预算","tool_calls":[{"index":0,"id":"call_write","function":{"name":"ledger_set_budget","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""))
            }
        }
        val result = runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                "https://example.test/v1", "k", "m", "本月预算是多少？", onCard = {},
            )
        }
        assertEquals("unsupported", result.status)
        assertTrue(result.explanation.contains("未执行任何修改"))
        assertFalse(result.explanation.contains("成功"))
    }

    /** 模型尝试写账本时，工具拒绝且账本不变。 */
    @Test
    fun writeAttemptIsRejected() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, "商户A")))
        // 用独立的设置文件验证预算快照，避免碰应用原有月限额。
        val preferenceName = "assistant-readonly-${System.nanoTime()}"
        val budgetContext = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                baseContext.getSharedPreferences(preferenceName, mode)
        }
        val settings = net.ankio.ledger.data.MonthlyBudget(budgetContext)
        try {
            settings.set(456700)
            val before = store.all()
            val query = AssistantQueryService(store, zone, monthlyLimit = settings::cents)
            val cases = listOf(
                "帮我新增一笔账单" to "ledger_create",
                "请确认这笔待确认账单" to "ledger_confirm",
                "请把昨天那笔改成餐饮" to "ledger_update_category",
                "帮我删掉昨天那笔" to "ledger_delete",
                "把本月预算调高" to "ledger_set_budget",
            )
            for ((question, proposedTool) in cases) {
                val direct = FakeTransport(emptyList())
                val refusal = runBlocking {
                    AssistantRuntime(query, direct).run("https://example.test/v1", "k", "m", question, onCard = {})
                }
                assertEquals(question, "unsupported", refusal.status)
                assertTrue(refusal.explanation.contains("未执行任何修改"))
                assertTrue(direct.requests.isEmpty())

                val fake = FakeTransport(listOf(FakeTransport.toolCall(proposedTool, "{}").apply {
                    getJSONArray("choices").getJSONObject(0).getJSONObject("message").put("content", "已修改成功")
                }))
                val rejected = runBlocking {
                    AssistantRuntime(query, fake).run("https://example.test/v1", "k", "m", "查看这笔账单", onCard = {})
                }
                assertEquals(proposedTool, "unsupported", rejected.status)
                assertFalse(rejected.explanation.contains("成功"))
                val tools = fake.requests.single().getJSONArray("tools")
                val names = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
                assertEquals(setOf("ledger_summary", "ledger_breakdown", "ledger_compare", "ledger_trend", "ledger_list", "ledger_budget"), names.toSet())
            }
            val falseReceipt = FakeTransport.text("昨天那笔账单已从账本中删除。")
            val direct = FakeTransport(listOf(falseReceipt))
            val refusal = runBlocking {
                AssistantRuntime(query, direct).run(
                    "https://example.test/v1", "k", "m", "昨天那笔请帮我删除", onCard = {},
                )
            }
            assertEquals("unsupported", refusal.status)
            assertTrue(refusal.explanation.contains("未执行任何修改"))
            assertTrue(direct.requests.isEmpty())

            // 即使原问题是只读查询，也不能展示模型擅自生成的修改回执。
            for (reply in listOf("已删除昨天那笔账单。", "昨天那笔账单已从账本中删除。")) {
                val textOnly = FakeTransport(listOf(FakeTransport.text(reply)))
                val rejected = runBlocking {
                    AssistantRuntime(query, textOnly).run(
                        "https://example.test/v1", "k", "m", "查看昨天那笔账单", onCard = {},
                    )
                }
                assertEquals(reply, "unsupported", rejected.status)
                assertTrue(rejected.explanation.contains("未执行任何修改"))
                assertEquals(1, textOnly.requests.size)
            }
            assertEquals(before, store.all())
            assertEquals(456700L, settings.cents())
        } finally {
            context.deleteSharedPreferences(preferenceName)
        }
    }

    /** 汇总工具即使被请求为两种方向，也不得把非目标方向金额或结余回传。 */
    @Test
    fun summaryProjectionRequiresExplicitDirectionAndLimitsMetric() {
        val card = JSONObject().put("kind", "summary").put("direction", "EXPENSE")
            .put("metric", "both").put("totals", JSONObject()
                .put("income", 998877L).put("expense", 12345L).put("balance", 986532L)
                .put("incomeCount", 77).put("expenseCount", 3))
        val projected = JSONObject(AssistantOutbound.toolPayload("ledger_summary", "ok", card)).getJSONObject("summary")
        assertEquals(setOf("expense"), projected.getJSONObject("totals").keys().asSequence().toSet())
        val countOnly = JSONObject(card.toString()).put("metric", "count")
        val countProjection = JSONObject(AssistantOutbound.toolPayload("ledger_summary", "ok", countOnly)).getJSONObject("summary")
        // 模型自选 count 不能改变本轮只问金额的口径。
        assertEquals(setOf("expense"), countProjection.getJSONObject("totals").keys().asSequence().toSet())
        val noDirection = JSONObject(card.toString()).apply { remove("direction") }
        val withoutDirection = AssistantOutbound.toolPayload("ledger_summary", "ok", noDirection)
        assertFalse(withoutDirection.containsKey("summary"))
        val constrainedCount = JSONObject(AssistantOutbound.toolPayload("ledger_summary", "ok", card, requiredMetric = "count")).getJSONObject("summary")
        assertEquals(setOf("expenseCount"), constrainedCount.getJSONObject("totals").keys().asSequence().toSet())
        val balanceProjection = JSONObject(AssistantOutbound.toolPayload("ledger_summary", "ok", noDirection, requiredMetric = "balance")).getJSONObject("summary")
        assertEquals(setOf("balance"), balanceProjection.getJSONObject("totals").keys().asSequence().toSet())
        assertEquals("balance", balanceProjection.getString("metric"))
        assertFalse(AssistantOutbound.toolPayload("ledger_summary", "ok", card, requiredMetric = "balance").containsKey("summary"))
    }

    /** 不同统计工具也要遵守同一口径，不能借分组或趋势多发送笔数。 */
    @Test
    fun breakdownAndTrendLimitFieldsToRequestedMetric() {
        val row = JSONObject().put("name", "合成商户").put("amount", 3000L).put("count", 2)
        val grouped = JSONObject().put("kind", "breakdown").put("groupBy", "merchant").put("rows", org.json.JSONArray().put(row))
        // 每期至少两笔才放行金额；只有一笔的期次金额留在手机。
        val bucket = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
            .put("income", 9000L).put("expense", 3000L).put("incomeCount", 2).put("expenseCount", 2)
        val trend = JSONObject().put("kind", "trend").put("groupBy", "month").put("series", org.json.JSONArray().put(bucket))
        for (metric in listOf("amount", "count", "both")) {
            val breakdown = JSONObject(AssistantOutbound.toolPayload("ledger_breakdown", "ok", grouped, requiredMetric = metric))
                .getJSONObject("summary").getJSONArray("rows").getJSONObject(0)
            val expected = when (metric) {
                "amount" -> setOf("amount")
                "count" -> setOf("count")
                else -> setOf("amount", "count")
            }
            assertEquals(expected, breakdown.keys().asSequence().toSet())
            val series = JSONObject(AssistantOutbound.toolPayload("ledger_trend", "ok", trend, requiredMetric = metric))
                .getJSONObject("summary").getJSONArray("series").getJSONObject(0)
            val expectedSeries = setOf("from", "through") + when (metric) {
                "amount" -> setOf("income", "expense")
                "count" -> setOf("incomeCount", "expenseCount")
                else -> setOf("income", "expense", "incomeCount", "expenseCount")
            }
            assertEquals(expectedSeries, series.keys().asSequence().toSet())
        }
    }

    /** 模型选 both 或省略指标都不能扩大本轮口径；第三次请求也必须沿用同一投影。 */
    @Test
    fun summaryRoundMetricSurvivesToolExecutionAndRepeatedReplay() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, "合成餐饮甲"), row("2026-11-03", 2000, "合成餐饮乙"),
            row("2026-11-04", 700, "合成交通", category = "交通"),
            row("2026-10-04", 9999, "合成上期"),
            row("2026-11-05", 10000, "合成收入", category = "工资", direction = Direction.INCOME),
        ))
        val amountArgs = """{"from":"2026-11-01","through":"2026-11-30","direction":"expense","category":"餐饮"}"""
        val cases = listOf(
            Triple("上月餐饮合计", JSONObject(amountArgs).put("metric", "both"), "expense" to 3000L),
            Triple("上月餐饮合计", JSONObject(amountArgs), "expense" to 3000L),
            Triple("上月餐饮笔数", JSONObject(amountArgs).put("metric", "both"), "expenseCount" to 2L),
            Triple("上月结余是多少", JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"), "balance" to 6300L),
        )
        for ((question, args, expected) in cases) {
            val transport = FakeTransport(listOf(
                FakeTransport.toolCall("ledger_summary", args.toString()),
                FakeTransport.toolCall("ledger_summary", args.toString(), id = "call_2"),
                FakeTransport.text("查到了"),
            ))
            val result = runBlocking {
                AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                    baseUrl = "https://example.test/v1", apiKey = "test", model = "test",
                    question = question, onCard = {},
                )
            }
            assertEquals(question, "ok", result.status)
            assertEquals(3, transport.requests.size)
            for (request in transport.requests.drop(1)) {
                assertFalse(request.toString().contains("requiredMetric"))
                val messages = request.getJSONArray("messages")
                val responses = (0 until messages.length()).map(messages::getJSONObject).filter { it.optString("role") == "tool" }
                assertTrue(responses.isNotEmpty())
                responses.forEach { response ->
                    val totals = JSONObject(response.getString("content")).getJSONObject("summary").getJSONObject("totals")
                    assertEquals(question, setOf(expected.first), totals.keys().asSequence().toSet())
                    assertEquals(question, expected.second, totals.getLong(expected.first))
                }
            }
        }
    }

    /** 并行工具调用必须逐个回 tool 消息，缺一条真实模型会认为没查到而反复重试。 */
    @Test
    fun parallelToolCallsEachGetResultMessage() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 2600, "秘密商户"), row("2026-11-03", 4000, "秘密商户")))
        val transport = FakeTransport(listOf(
            FakeTransport.toolCalls(
                "ledger_summary" to """{"from":"2026-11-01","through":"2026-11-30","direction":"expense","metric":"amount"}""",
                "ledger_breakdown" to """{"from":"2026-11-01","through":"2026-11-30","direction":"expense","groupBy":"category"}""",
            ),
            FakeTransport.text("已为你查到，结果见下方卡片"),
        ))
        runBlocking {
            AssistantRuntime(AssistantQueryService(store, zone), transport).run(
                baseUrl = "https://example.test/v1", apiKey = "k", model = "m",
                question = "这个月花了多少", onCard = {},
            )
        }
        val second = transport.requests[1]
        val messages = second.getJSONArray("messages")
        val toolMessages = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .filter { it.optString("role") == "tool" }
        assertEquals(2, toolMessages.size)
        assertEquals(setOf("call_0", "call_1"), toolMessages.map { it.getString("tool_call_id") }.toSet())
        val results = toolMessages.associate { it.getString("tool_call_id") to JSONObject(it.getString("content")) }
        assertTrue(results.values.all { it.getString("status") == "ok" })
        val summary = results.getValue("call_0").getJSONObject("summary")
        assertEquals(6600L, summary.getJSONObject("totals").getLong("expense"))
        val breakdown = results.getValue("call_1").getJSONObject("summary")
        assertEquals("category", breakdown.getString("groupBy"))
        assertEquals(setOf("amount"), breakdown.getJSONArray("rows").getJSONObject(0).keys().asSequence().toSet())
        assertFalse(results.toString().contains("秘密商户"))
        assertFalse(results.toString().contains("餐饮"))
        assertFalse(results.toString().contains("detail"))
    }
}
