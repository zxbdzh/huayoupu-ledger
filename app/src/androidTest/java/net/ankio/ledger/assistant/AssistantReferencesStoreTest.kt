package net.ankio.ledger.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.LedgerStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/**
 * 只读阶段一在真实账本上的回归：卡片行带稳定账单标识、点选双校验，
 * 以及「分类排行 → 最大的两笔 → 换成上个月」三问链路。全部使用合成账单。
 */
@RunWith(AndroidJUnit4::class)
class AssistantReferencesStoreTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = ZoneId.systemDefault()

    // 固定时钟：上周 11-30 至 12-06，上个月 11-01 至 11-30。
    private val today = LocalDate.parse("2026-12-09")

    private fun at(day: String) = LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun row(
        day: String,
        amount: Long,
        merchant: String,
        category: String = "餐饮",
        direction: Direction = Direction.EXPENSE,
        state: RecordState = RecordState.POSTED,
    ) = LedgerRecord(
        capture = Capture(Source.MANUAL, "reference-test", "", at(day)),
        bill = ParsedBill(amount, direction, merchant, category, at(day), null, true, "", true),
        state = state,
    )

    private fun withStore(block: (LedgerStore) -> Unit) {
        val name = "references-${System.nanoTime()}.db"
        val store = LedgerStore(context, name)
        try {
            block(store)
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    private fun queryService(store: LedgerStore) = AssistantQueryService(store, zone) { today }

    private fun session(vararg turns: JSONObject): JSONObject =
        JSONObject().put("id", "reference-store-test").put("turns", JSONArray(turns.toList()))

    private fun turn(question: String, card: JSONObject?, carry: JSONObject? = null): JSONObject = JSONObject()
        .put("question", question).put("state", "completed").put("status", "ok")
        .put("cards", JSONArray().put(card)).put("carry", carry ?: JSONObject.NULL).put("createdAt", 1L)

    private fun rowsOf(result: JSONObject): JSONArray =
        result.getJSONArray("cards").getJSONObject(0).getJSONArray("rows")

    /** 明细行必须带 uid 与 id，并且两个标识一起才对上同一笔账单。 */
    @Test
    fun listRowsCarryStableIdentity() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 12000, "合成餐馆"), row("2026-12-03", 8000, "合成商店")))
        val query = queryService(store)
        val rows = query.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-30").put("through", "2026-12-06"),
        ).getJSONObject("card").getJSONArray("rows")
        assertEquals(2, rows.length())
        val expected = store.all().associate { it.uid to it.id }
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            assertEquals(expected.getValue(row.getString("uid")), row.getLong("id"))
            assertNotNull(query.recordByRef(row.getString("uid"), row.getLong("id")))
        }
        // 标识对不上时不能拿到任何账单。
        assertNull(query.recordByRef("00000000-0000-0000-0000-000000000000", rows.getJSONObject(0).getLong("id")))
    }

    /** 三问链路在真实账本上只换范围，分类、方向和排序都不变。 */
    @Test
    fun threeQuestionsKeepCategoryAndSortOnTheRealLedger() = withStore { store ->
        store.merge(listOf(
            row("2026-12-02", 12000, "合成餐馆"),
            row("2026-12-03", 8000, "合成商店"),
            row("2026-12-01", 3000, "合成地铁", category = "交通"),
            row("2026-11-10", 9000, "上月餐馆"),
            row("2026-11-15", 7000, "上月商店"),
        ))
        val query = queryService(store)
        val ranking = query.execute(
            "ledger_breakdown",
            JSONObject().put("from", "2026-11-30").put("through", "2026-12-06").put("direction", "expense"),
        ).getJSONObject("card")
        assertEquals("餐饮", ranking.getJSONArray("rows").getJSONObject(0).getString("name"))

        val first = session(turn("上周哪一类花得最多？", ranking))
        val drill = AssistantReferences.run(query, first, "那一类最大的两笔呢？")
        assertNotNull(drill)
        assertEquals("ok", drill!!.getString("status"))
        val rows = rowsOf(drill)
        assertEquals(2, rows.length())
        assertEquals(12000L, rows.getJSONObject(0).getLong("amount"))
        assertEquals(8000L, rows.getJSONObject(1).getLong("amount"))
        assertEquals("2026-11-30", drill.getJSONArray("cards").getJSONObject(0).getString("from"))
        assertEquals("2026-12-06", drill.getJSONArray("cards").getJSONObject(0).getString("through"))
        // 真实查询的行带账单标识，短正文卡直接标内联明细。
        assertEquals("inlineRecords", drill.getJSONArray("cards").getJSONObject(0).getString("presentation"))
        // 卡片行落盘后可以直接点开核对。
        val second = session(
            turn("上周哪一类花得最多？", ranking),
            turn("那一类最大的两笔呢？", drill.getJSONArray("cards").getJSONObject(0), drill.getJSONObject("carry")),
        )
        assertEquals(rows.getJSONObject(0).getLong("id"), AssistantReferences.recordForRow(query, second, 1, 0, 0))

        val swapped = AssistantReferences.run(query, second, "换成上个月。")
        assertNotNull(swapped)
        assertEquals("ok", swapped!!.getString("status"))
        val monthRows = rowsOf(swapped)
        assertEquals(2, monthRows.length())
        assertEquals(9000L, monthRows.getJSONObject(0).getLong("amount"))
        assertEquals(7000L, monthRows.getJSONObject(1).getLong("amount"))
        assertEquals("2026-11-01", swapped.getJSONArray("cards").getJSONObject(0).getString("from"))
        assertEquals("2026-11-30", swapped.getJSONArray("cards").getJSONObject(0).getString("through"))
        assertEquals("餐饮", swapped.getJSONObject("carry").getString("category"))
        assertEquals("amount", swapped.getJSONObject("carry").getString("sort"))
        assertEquals(2, swapped.getJSONObject("carry").getInt("limit"))
    }

    /** 原账单被改动后仍指向同一笔，并说明现状。 */
    @Test
    fun changedBillIsReportedAsChanged() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 12000, "合成餐馆")))
        val query = queryService(store)
        val card = query.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-30").put("through", "2026-12-06"),
        ).getJSONObject("card")
        val target = session(turn("上周明细", card))
        val id = AssistantReferences.recordForRow(query, target, 0, 0, 0)
        assertEquals(card.getJSONArray("rows").getJSONObject(0).getLong("id"), id)

        val saved = store.all().single { it.id == id }
        store.saveEdited(saved.copy(bill = saved.bill.copy(amountCents = 9900)))
        val result = AssistantReferences.run(
            query, target, "这笔呢", JSONObject().put("turn", 0).put("card", 0).put("row", 0),
        )
        assertNotNull(result)
        assertEquals("ok", result!!.getString("status"))
        // 仍指向同一笔，金额取现在的值，并明确说明变更。
        assertEquals(id, result.getJSONArray("cards").getJSONObject(0)
            .getJSONArray("rows").getJSONObject(0).getLong("id"))
        assertEquals(9900L, result.getJSONArray("cards").getJSONObject(0)
            .getJSONArray("rows").getJSONObject(0).getLong("amount"))
        assertTrue(result.getString("explanation").contains("已变更"))
    }

    /** 原账单删除后不再指向任何记录。 */
    @Test
    fun deletedBillIsNeverRepointed() = withStore { store ->
        store.merge(listOf(row("2026-12-02", 12000, "合成餐馆")))
        val query = queryService(store)
        val card = query.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-30").put("through", "2026-12-06"),
        ).getJSONObject("card")
        val target = session(turn("上周明细", card))
        val id = AssistantReferences.recordForRow(query, target, 0, 0, 0)
        assertNotNull(id)
        assertTrue(store.softDelete(id!!))
        assertNull(AssistantReferences.recordForRow(query, target, 0, 0, 0))
        val result = AssistantReferences.run(query, target, "第一笔")
        assertNotNull(result)
        assertEquals("no_match", result!!.getString("status"))
        assertEquals(0, result.getJSONArray("cards").length())
    }
}
