package net.ankio.ledger.assistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 只读阶段一：本机快照指代、下钻与日期续问。
 * 这里用固定的卡片快照和假查询源覆盖三问链路与安全边界，不连数据库、不碰模型。
 */
class AssistantReferencesTest {

    /** 假查询源：按 UID+ID 双校验返回固定账单快照；尾参数是列表查询，便于用尾随 lambda 写夹具。 */
    private class FakeReader(
        private val records: Map<String, JSONObject> = emptyMap(),
        private val lists: (JSONObject) -> JSONObject,
    ) : AssistantReferences.Reader {
        val calls = mutableListOf<JSONObject>()

        override fun list(args: JSONObject): JSONObject {
            calls += JSONObject(args.toString())
            return lists(args)
        }

        override fun record(uid: String, id: Long): JSONObject? =
            records[uid]?.takeIf { it.optLong("id", 0L) == id }

        override fun period(name: String): Pair<LocalDate, LocalDate> = when (name) {
            "last_month" -> LocalDate.parse("2026-11-01") to LocalDate.parse("2026-11-30")
            "last_week" -> LocalDate.parse("2026-11-30") to LocalDate.parse("2026-12-06")
            else -> throw IllegalArgumentException("未知周期：$name")
        }
    }

    private fun row(
        uid: String,
        id: Long,
        merchant: String,
        amount: Long,
        day: String,
        category: String = "餐饮",
    ): JSONObject = JSONObject().put("id", id).put("uid", uid).put("merchant", merchant)
        .put("category", category).put("note", "").put("amount", amount)
        .put("direction", "EXPENSE")
        .put("occurredAt", LocalDate.parse(day).toEpochDay() * 86_400_000L)
        .put("state", "POSTED")

    /** 没有填写金额的账单：行有效，但金额只能说明「待核实」。 */
    private fun unknownRow(uid: String, id: Long, merchant: String, day: String): JSONObject = JSONObject()
        .put("id", id).put("uid", uid).put("merchant", merchant)
        .put("category", "餐饮").put("note", "").put("amount", JSONObject.NULL)
        .put("direction", "EXPENSE")
        .put("occurredAt", LocalDate.parse(day).toEpochDay() * 86_400_000L)
        .put("state", "POSTED")

    private fun carry(from: String, through: String, direction: String = "expense"): JSONObject = JSONObject()
        .put("from", from).put("through", through).put("direction", direction)
        .put("category", "").put("merchant", "").put("keyword", "").put("account", "")
        .put("amountMin", JSONObject.NULL).put("amountMax", JSONObject.NULL)
        .put("tags", JSONArray()).put("reimbursement", "").put("refund", "")
        .put("exclude", JSONArray()).put("state", "")

    private fun detail(from: String, through: String, direction: String = "EXPENSE"): JSONObject =
        JSONObject().put("from", from).put("through", through).put("direction", direction)
            .put("category", JSONObject.NULL).put("merchant", JSONObject.NULL).put("keyword", JSONObject.NULL)
            .put("accountUid", JSONObject.NULL).put("amountMin", JSONObject.NULL).put("amountMax", JSONObject.NULL)
            .put("tags", JSONArray()).put("reimbursement", "").put("refund", "")
            .put("exclude", JSONArray()).put("state", "posted")
            .put("carry", carry(from, through, direction.lowercase()))

    private fun breakdown(from: String, through: String, groups: List<Pair<String, Long>>): JSONObject {
        val rows = JSONArray()
        groups.forEachIndexed { index, (name, amount) ->
            rows.put(JSONObject().put("name", name).put("amount", amount).put("count", index + 1))
        }
        return JSONObject().put("kind", "breakdown").put("groupBy", "category").put("direction", "EXPENSE")
            .put("from", from).put("through", through).put("filters", JSONArray()).put("calculatedAt", 1L)
            .put("rows", rows).put("detail", detail(from, through))
    }

    private fun merchantRanking(from: String, through: String, shops: List<Pair<String, Long>>): JSONObject {
        val rows = JSONArray()
        shops.forEachIndexed { index, (name, amount) ->
            rows.put(JSONObject().put("name", name).put("amount", amount).put("count", index + 1))
        }
        return JSONObject().put("kind", "breakdown").put("groupBy", "merchant").put("direction", "EXPENSE")
            .put("from", from).put("through", through).put("filters", JSONArray()).put("calculatedAt", 1L)
            .put("rows", rows).put("detail", detail(from, through))
    }

    private fun listCard(from: String, through: String, rows: List<JSONObject>, sort: String = "amount"): JSONObject =
        JSONObject().put("kind", "list").put("sort", sort).put("from", from).put("through", through)
            .put("filters", JSONArray()).put("calculatedAt", 1L)
            .put("rows", JSONArray(rows)).put("count", rows.size)
            .put("detail", detail(from, through))

    private fun turn(question: String, card: JSONObject?, carry: JSONObject? = null): JSONObject = JSONObject()
        .put("question", question).put("state", "completed").put("status", "ok")
        .put("cards", if (card == null) JSONArray() else JSONArray().put(card))
        .put("carry", carry ?: JSONObject.NULL)
        .put("createdAt", 1L)

    private fun session(vararg turns: JSONObject): JSONObject =
        JSONObject().put("id", "reference-test").put("turns", JSONArray(turns.toList()))

    private fun ok(card: JSONObject): JSONObject = JSONObject().put("status", "ok")
        .put("query", JSONObject().put("from", card.optString("from")).put("through", card.optString("through")))
        .put("card", card)

    private val weekRows = listOf(
        row("u1", 1, "合成餐馆", 12000, "2026-12-02"),
        row("u2", 2, "合成商店", 8000, "2026-12-03"),
    )
    private val monthRows = listOf(
        row("u3", 3, "上月餐馆", 9000, "2026-11-10"),
        row("u4", 4, "上月商店", 7000, "2026-11-15"),
    )
    private val weekRanking = breakdown("2026-11-30", "2026-12-06", listOf("餐饮" to 20000, "交通" to 5000))

    /** 三问链路：分类排行取快照类名与原范围，再只换周期。 */
    @Test
    fun threeQuestionsKeepCategoryScopeSortAndLimit() {
        val reader = FakeReader { args ->
            ok(listCard(args.getString("from"), args.getString("through"),
                if (args.getString("from") == "2026-11-30") weekRows else monthRows, args.optString("sort", "amount")))
        }
        val drill = AssistantReferences.run(reader, session(turn("上周哪一类花得最多？", weekRanking)), "那一类最大的两笔呢？")
        assertNotNull(drill)
        assertEquals("ok", drill!!.getString("status"))
        assertEquals(1, reader.calls.size)
        // 范围、方向来自快照卡；分类取当时展示的行名；按金额取两行。
        assertEquals("2026-11-30", reader.calls[0].getString("from"))
        assertEquals("2026-12-06", reader.calls[0].getString("through"))
        assertEquals("餐饮", reader.calls[0].getString("category"))
        assertEquals("expense", reader.calls[0].getString("direction"))
        assertEquals("amount", reader.calls[0].getString("sort"))
        assertEquals(2, reader.calls[0].getInt("limit"))
        assertEquals(2, drill.getJSONArray("cards").getJSONObject(0).getJSONArray("rows").length())
        assertEquals(2, drill.getJSONObject("carry").getInt("limit"))
        assertEquals("amount", drill.getJSONObject("carry").getString("sort"))
        assertEquals("餐饮", drill.getJSONObject("carry").getString("category"))
        // 正文是短结论：不给逐笔金额和 ISO 日期，明细由界面把账单行直接排出。
        assertEquals("「餐饮」里，这两笔花得最多。", drill.getString("explanation"))
        assertEquals("inlineRecords", drill.getJSONArray("cards").getJSONObject(0).getString("presentation"))

        // 第三问：只换范围，分类、方向、sort/limit 都保持。
        val second = session(
            turn("上周哪一类花得最多？", weekRanking),
            turn("那一类最大的两笔呢？", drill.getJSONArray("cards").getJSONObject(0), drill.getJSONObject("carry")),
        )
        val swapped = AssistantReferences.run(reader, second, "换成上个月。")
        assertNotNull(swapped)
        assertEquals("ok", swapped!!.getString("status"))
        assertEquals(2, reader.calls.size)
        assertEquals("2026-11-01", reader.calls[1].getString("from"))
        assertEquals("2026-11-30", reader.calls[1].getString("through"))
        assertEquals("餐饮", reader.calls[1].getString("category"))
        assertEquals("expense", reader.calls[1].getString("direction"))
        assertEquals("amount", reader.calls[1].getString("sort"))
        assertEquals(2, reader.calls[1].getInt("limit"))
        // 正文只给结论，日期范围在明细块和 carry 里，不再拼进正文。
        assertEquals("上个月「餐饮」里花得最多的是这两笔。", swapped.getString("explanation"))
        assertEquals("inlineRecords", swapped.getJSONArray("cards").getJSONObject(0).getString("presentation"))
        assertEquals("2026-11-01", swapped.getJSONObject("carry").getString("from"))
    }

    /** 明确点选的行：任何一轮都可以，点的是当轮卡片里的那一行。 */
    @Test
    fun pickedRowFromEarlierTurnKeepsTheRecordIdentity() {
        val rowJson = row("u1", 7, "合成餐馆", 12000, "2026-12-02")
        val reader = FakeReader(mapOf("u1" to JSONObject(rowJson.toString()))) {
            ok(listCard("2026-11-30", "2026-12-06", listOf(rowJson)))
        }
        val target = session(
            turn("上周明细", listCard("2026-11-30", "2026-12-06", listOf(rowJson))),
            turn("谢谢", null),
        )
        val result = AssistantReferences.run(reader, target, "这笔呢", JSONObject().put("turn", 0).put("card", 0).put("row", 0))
        assertNotNull(result)
        assertEquals("ok", result!!.getString("status"))
        val shown = result.getJSONArray("cards").getJSONObject(0).getJSONArray("rows").getJSONObject(0)
        assertEquals(7L, shown.getLong("id"))
        assertEquals("u1", shown.getString("uid"))
        // 只读核对入口：索引与标识都对得上才返回账单。
        assertEquals(7L, AssistantReferences.recordForRow(reader, target, 0, 0, 0))
        assertNull(AssistantReferences.recordForRow(reader, target, 0, 0, 3))
        assertNull(AssistantReferences.recordForRow(reader, target, 5, 0, 0))
    }

    /** 已删除的原账单：说明现状，不按新行号另指一笔。 */
    @Test
    fun deletedOriginalIsReportedInsteadOfRepointed() {
        val rowJson = row("u1", 7, "合成餐馆", 12000, "2026-12-02")
        val reader = FakeReader { ok(listCard("2026-11-30", "2026-12-06", listOf(rowJson))) }
        val target = session(turn("上周明细", listCard("2026-11-30", "2026-12-06", listOf(rowJson))))
        val result = AssistantReferences.run(reader, target, "第一笔呢")
        assertNotNull(result)
        assertEquals("no_match", result!!.getString("status"))
        assertEquals(0, result.getJSONArray("cards").length())
        assertNull(AssistantReferences.recordForRow(reader, target, 0, 0, 0))
    }

    /** 旧版本卡片没有账单 UID，不能双校验就不猜。 */
    @Test
    fun legacyCardWithoutUidIsNeverGuessed() {
        val legacy = JSONObject().put("id", 9).put("merchant", "旧账单").put("category", "餐饮")
            .put("note", "").put("amount", 100L).put("direction", "EXPENSE")
            .put("occurredAt", 0L).put("state", "POSTED")
        val reader = FakeReader(mapOf("u1" to JSONObject(legacy.toString()))) {
            ok(listCard("2026-11-30", "2026-12-06", listOf(legacy)))
        }
        val target = session(turn("上周明细", listCard("2026-11-30", "2026-12-06", listOf(legacy))))
        val result = AssistantReferences.run(reader, target, "第一笔")
        assertNotNull(result)
        assertEquals("no_match", result!!.getString("status"))
        assertNull(AssistantReferences.recordForRow(reader, target, 0, 0, 0))
    }

    /** 旧排行卡没有 carry 时，日期和方向退回卡片自身。 */
    @Test
    fun legacyBreakdownWithoutCarryFallsBackToCardRange() {
        val legacy = JSONObject().put("kind", "breakdown").put("groupBy", "category").put("direction", "EXPENSE")
            .put("from", "2026-11-30").put("through", "2026-12-06")
            .put("rows", JSONArray().put(JSONObject().put("name", "餐饮").put("amount", 20000).put("count", 3)))
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), weekRows)) }
        val result = AssistantReferences.run(reader, session(turn("上周哪一类花得最多", legacy)), "那一类最大的两笔呢")
        assertNotNull(result)
        assertEquals("ok", result!!.getString("status"))
        assertEquals("2026-11-30", reader.calls[0].getString("from"))
        assertEquals("2026-12-06", reader.calls[0].getString("through"))
        assertEquals("餐饮", reader.calls[0].getString("category"))
    }

    /** 同一句点到两个名称时不替用户猜，给出带名称的选项，选中后按 picked 继续。 */
    @Test
    fun ambiguousNamesOfferOneReferenceChoice() {
        val reader = FakeReader { args ->
            ok(listCard(args.getString("from"), args.getString("through"), weekRows, args.optString("sort", "amount")))
        }
        val question = "餐饮和交通那一类最大的两笔呢"
        val first = AssistantReferences.run(reader, session(turn("上周哪类花得多", weekRanking)), question)
        assertNotNull(first)
        assertEquals("needs_clarification", first!!.getString("status"))
        val choice = first.getJSONObject("choice")
        assertEquals("reference", choice.getString("field"))
        assertEquals(question, choice.getString("question"))
        assertEquals(2, choice.getJSONArray("candidates").length())
        assertEquals(2, choice.getJSONArray("refs").length())
        assertTrue(choice.getJSONArray("refs").getJSONObject(1).getInt("turn") == 0)
        assertEquals(1, choice.getJSONArray("refs").getJSONObject(1).getInt("row"))

        val picked = AssistantReferences.run(
            reader, session(turn("上周哪类花得多", weekRanking)), question,
            JSONObject(choice.getJSONArray("refs").getJSONObject(1).toString()),
        )
        assertNotNull(picked)
        assertEquals("ok", picked!!.getString("status"))
        assertEquals("交通", reader.calls.last().getString("category"))
        assertEquals(2, reader.calls.last().getInt("limit"))
    }

    /** 「那家店」沿用最近一张商户排行。 */
    @Test
    fun shopReferenceUsesTheLatestMerchantRanking() {
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), weekRows, it.optString("sort"))) }
        val target = session(turn("上周哪些店花得多", merchantRanking("2026-11-30", "2026-12-06",
            listOf("合成餐馆" to 12000, "合成商店" to 8000))))
        val result = AssistantReferences.run(reader, target, "那家店最大的两笔呢")
        assertNotNull(result)
        assertEquals("ok", result!!.getString("status"))
        assertEquals("合成餐馆", reader.calls[0].getString("merchant"))
        assertEquals("amount", reader.calls[0].getString("sort"))
        assertEquals(2, reader.calls[0].getInt("limit"))
        assertNull(reader.calls[0].optString("category").takeIf { it.isNotEmpty() })
    }

    /** 没有可沿用的卡片时只反问，不猜。 */
    @Test
    fun missingSnapshotAsksInsteadOfGuessing() {
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), weekRows)) }
        val result = AssistantReferences.run(reader, session(turn("最近搬家有点乱", null)), "那一类最大的两笔呢")
        assertNotNull(result)
        assertEquals("needs_clarification", result!!.getString("status"))
        assertTrue(reader.calls.isEmpty())
    }

    /** 跨会话不继承：新会话里的「换成上个月」没有范围可换。 */
    @Test
    fun dateSwitchDoesNotInheritAcrossSessions() {
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), monthRows)) }
        val result = AssistantReferences.run(reader, session(), "换成上个月")
        assertNotNull(result)
        assertEquals("needs_clarification", result!!.getString("status"))
        assertTrue(reader.calls.isEmpty())
    }

    /** 没有指代语义的问题继续交给模型运行循环。 */
    @Test
    fun ordinaryQuestionsStayWithTheModel() {
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), weekRows)) }
        val target = session(turn("上周哪一类花得最多？", weekRanking))
        assertNull(AssistantReferences.run(reader, target, "最近搬家，感觉开销有点乱。"))
        assertNull(AssistantReferences.run(reader, target, "谢谢"))
        assertNull(AssistantReferences.run(reader, target, "为什么多了，还能怎么省？"))
        assertNull(AssistantReferences.run(reader, target, "那一类呢"))
        assertTrue(reader.calls.isEmpty())
    }

    /** 失效的点选只能报错，不能落到别的行。 */
    @Test
    fun stalePickIsRejected() {
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), weekRows)) }
        val target = session(turn("上周明细", listCard("2026-11-30", "2026-12-06", weekRows)))
        val result = AssistantReferences.run(reader, target, "这笔呢", JSONObject().put("turn", 3).put("card", 0).put("row", 0))
        assertNotNull(result)
        assertEquals("invalid_filter", result!!.getString("status"))
        assertTrue(reader.calls.isEmpty())
    }

    /** 独立的商户问句不是指代：历史排行不能被它们接走。 */
    @Test
    fun independentMerchantQuestionsStayWithTheModel() {
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), weekRows)) }
        val target = session(turn("上周哪些店花得多", merchantRanking("2026-11-30", "2026-12-06",
            listOf("合成餐馆" to 12000, "合成商店" to 8000))))
        assertNull(AssistantReferences.run(reader, target, "最近常去的商户有哪些"))
        assertNull(AssistantReferences.run(reader, target, "上个月哪家店花最多"))
        assertNull(AssistantReferences.run(reader, target, "谢谢"))
        assertTrue(reader.calls.isEmpty())
    }

    /** 「第二家」按原行取；越界时报错，不能落回第一行。 */
    @Test
    fun ordinalRowIsUsedAsShownAndNeverFallsBack() {
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), weekRows, it.optString("sort"))) }
        val target = session(turn("上周哪些店花得多", merchantRanking("2026-11-30", "2026-12-06",
            listOf("合成餐馆" to 12000, "合成商店" to 8000))))
        val second = AssistantReferences.run(reader, target, "第二家最大的两笔呢")
        assertNotNull(second)
        assertEquals("ok", second!!.getString("status"))
        assertEquals("合成商店", reader.calls[0].getString("merchant"))
        assertEquals(2, reader.calls[0].getInt("limit"))

        val missing = AssistantReferences.run(reader, target, "第五家最大的两笔呢")
        assertNotNull(missing)
        assertEquals("no_match", missing!!.getString("status"))
        assertEquals(0, missing.getJSONArray("cards").length())
        // 越界时没有再发查询，也没有指向别的商户。
        assertEquals(1, reader.calls.size)
    }

    /** 「第二个」按最近一张有行的卡取；同一轮多张都合适时先问。 */
    @Test
    fun bareOrdinalUsesTheLatestCardAndAsksWhenCardsTie() {
        val records = weekRows.associate { it.getString("uid") to JSONObject(it.toString()) }
        val reader = FakeReader(records) { ok(listCard(it.getString("from"), it.getString("through"), weekRows, "latest")) }
        val single = session(turn("上周明细", listCard("2026-11-30", "2026-12-06", weekRows, "latest")))
        val result = AssistantReferences.run(reader, single, "第二个呢")
        assertNotNull(result)
        assertEquals("ok", result!!.getString("status"))
        assertEquals("u2", result.getJSONArray("cards").getJSONObject(0)
            .getJSONArray("rows").getJSONObject(0).getString("uid"))

        // 同一轮同时有明细和排行，第二项在哪张卡上不确定，交给用户选。
        val tied = session(JSONObject().put("question", "上周概览").put("state", "completed").put("status", "ok")
            .put("cards", JSONArray()
                .put(listCard("2026-11-30", "2026-12-06", weekRows, "latest"))
                .put(breakdown("2026-11-30", "2026-12-06", listOf("餐饮" to 20000, "交通" to 5000)))))
        val ambiguous = AssistantReferences.run(reader, tied, "第二个呢")
        assertNotNull(ambiguous)
        assertEquals("needs_clarification", ambiguous!!.getString("status"))
        val choice = ambiguous.getJSONObject("choice")
        assertEquals(2, choice.getJSONArray("candidates").length())
        assertEquals(1, choice.getJSONArray("refs").getJSONObject(1).getInt("card"))
        assertEquals(1, choice.getJSONArray("refs").getJSONObject(1).getInt("row"))
    }

    /** 未填金额和真实的 0 元都不能被说成「花得最少」，也不能把样本当成分类总额。 */
    @Test
    fun unknownAndZeroAmountsAreReportedAsIs() {
        val rows = listOf(unknownRow("u11", 11, "合成餐馆", "2026-12-02"), row("u12", 12, "合成商店", 0, "2026-12-03"))
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), rows, it.optString("sort"))) }
        val result = AssistantReferences.run(reader, session(turn("上周哪一类花得最多？", weekRanking)), "那一类最大的两笔呢？")
        assertNotNull(result)
        assertEquals("ok", result!!.getString("status"))
        val text = result.getString("explanation")
        assertTrue(text, text.contains("0 元") && text.contains("待核实"))
        assertFalse(text, text.contains("最多") || text.contains("合计") || text.contains("总额"))
        assertFalse(text, text.contains("2026-12-02"))
        // 行本身仍有效，界面照常排出账单行。
        assertEquals("inlineRecords", result.getJSONArray("cards").getJSONObject(0).getString("presentation"))
    }

    /** 旧格式的行没有账单标识，短正文照旧，但不打内联标记，避免点不出原账单。 */
    @Test
    fun rowsWithoutIdentityAreNotMarkedInline() {
        val legacy = JSONObject().put("id", 0L).put("merchant", "旧账单").put("category", "餐饮")
            .put("note", "").put("amount", 100L).put("direction", "EXPENSE")
            .put("occurredAt", 0L).put("state", "POSTED")
        val reader = FakeReader { ok(listCard(it.getString("from"), it.getString("through"), listOf(legacy), it.optString("sort"))) }
        val result = AssistantReferences.run(reader, session(turn("上周哪一类花得最多？", weekRanking)), "那一类最大的两笔呢？")
        assertNotNull(result)
        assertEquals("ok", result!!.getString("status"))
        assertFalse(result.getJSONArray("cards").getJSONObject(0).has("presentation"))
    }

    /** 原账单有变时正文保留变更提示，卡片仍是内联明细。 */
    @Test
    fun changedOriginalKeepsTheChangeNotice() {
        val shown = row("u1", 7, "合成餐馆", 12000, "2026-12-02")
        val current = JSONObject(shown.toString()).put("amount", 9900L)
        val reader = FakeReader(mapOf("u1" to current)) { ok(listCard("2026-11-30", "2026-12-06", listOf(shown))) }
        val target = session(turn("上周明细", listCard("2026-11-30", "2026-12-06", listOf(shown))))
        val result = AssistantReferences.run(reader, target, "第一笔呢")
        assertNotNull(result)
        assertEquals("ok", result!!.getString("status"))
        val text = result.getString("explanation")
        assertTrue(text, text.contains("原账单金额已变更"))
        assertTrue(text, text.contains("12月2日"))
        assertEquals("inlineRecords", result.getJSONArray("cards").getJSONObject(0).getString("presentation"))
    }
}
