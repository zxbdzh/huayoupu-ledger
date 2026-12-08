package net.ankio.ledger.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerReadView
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.LedgerStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/** 助手查账与统计页同口径、只读、追问继承与空结果边界。 */
@RunWith(AndroidJUnit4::class)
class AssistantQueryServiceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val zone = ZoneId.systemDefault()
    private fun at(day: String) = LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun row(
        day: String,
        amount: Long?,
        merchant: String = "测试商户",
        category: String = "餐饮",
        direction: Direction = Direction.EXPENSE,
        state: RecordState = RecordState.POSTED,
        note: String = "",
    ) = LedgerRecord(
        capture = Capture(Source.MANUAL, "assistant-test", "", at(day)),
        bill = ParsedBill(amount, direction, merchant, category, at(day), null, true, "", true),
        state = state,
        note = note,
    )

    private fun withStore(block: (LedgerStore) -> Unit) {
        val name = "assistant-${System.nanoTime()}.db"
        val store = LedgerStore(context, name)
        try {
            block(store)
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    /** 只扩展账户范围时，两期的实际日期及其他筛选都不应改变。 */
    @Test fun comparisonKeepsConfirmedBaselineWhenOnlyAccountChanges() = withStore { store ->
        val salary = net.ankio.ledger.data.LedgerAccount(name = "工资账户", amountCents = 0)
        val other = net.ankio.ledger.data.LedgerAccount(name = "日用账户", amountCents = 0)
        store.merge(listOf(
            row("2026-11-01", 3000).copy(accountUid = salary.uid),
            row("2026-10-01", 1000).copy(accountUid = salary.uid),
            row("2026-11-01", 4000).copy(accountUid = other.uid),
            row("2026-10-01", 2000).copy(accountUid = other.uid),
        ), listOf(salary, other))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-06") }
        val initial = query.execute("ledger_compare", JSONObject("""{"from":"2026-11-01","through":"2026-11-30","baseFrom":"2026-10-01","baseThrough":"2026-10-31","account":"工资账户"}""")).getJSONObject("card")
        val carry = initial.getJSONObject("detail").getJSONObject("carry")
        val changed = query.execute("ledger_compare", JSONObject().put("account", ""), carry).getJSONObject("card")
        assertEquals("2026-10-01", changed.getString("baseFrom"))
        assertEquals("2026-10-31", changed.getString("baseThrough"))
        assertEquals(7000L, changed.getLong("current"))
        assertEquals(3000L, changed.getLong("base"))
        assertEquals(3000L, query.reportRecords(changed.getJSONObject("baseDetail"), null, 0, 0).getLong("amount"))
    }

    /** 月均使用的每个基期都能以同一筛选打开账单核对，而不是只有日期标签。 */
    @Test fun monthlyAverageEvidenceMatchesEachHistoricalPeriod() = withStore { store ->
        store.merge(listOf(row("2026-11-01", 4000), row("2026-10-01", 1000),
            row("2026-09-01", 2000), row("2026-08-01", 3000)))
        val query = AssistantQueryService(store, zone) { LocalDate.parse("2026-11-06") }
        val card = query.execute("ledger_compare", JSONObject().put("period", "this_month").put("baseline", "recent_three_months")).getJSONObject("card")
        val periods = card.getJSONArray("basePeriods")
        assertEquals(2000L, card.getLong("base"))
        for (i in 0 until periods.length()) {
            val period = periods.getJSONObject(i)
            val evidence = query.reportRecords(period.getJSONObject("detail"), null, 0, 0)
            assertEquals(listOf(1000L, 2000L, 3000L)[i], evidence.getLong("amount"))
            assertEquals(1, evidence.getInt("count"))
            assertEquals(period.getString("from"), period.getJSONObject("detail").getString("from"))
        }
    }

    @Test
    fun monthlyBudgetUsesTheSameMonthAndSpendingAsHome() = withStore { store ->
        store.merge(listOf(
            row("2026-06-02", 3000),
            row("2026-06-25", 4000),
            row("2026-06-03", 5000, state = RecordState.REVIEW),
            row("2026-05-31", 6000),
        ))
        val query = AssistantQueryService(store, zone, monthlyLimit = { 6000L }) { LocalDate.parse("2026-06-10") }
        val result = query.execute("ledger_budget", JSONObject().put("period", "this_month"))
        assertEquals("ok", result.getString("status"))
        val card = result.getJSONObject("card")
        assertEquals("2026-06-01", card.getString("from"))
        assertEquals("2026-06-30", card.getString("through"))
        assertEquals(6000L, card.getLong("limit"))
        assertEquals(7000L, card.getLong("spent"))
        assertEquals(LedgerReadView(store).summary("2026-06").getJSONObject("totals").getLong("expense"), card.getLong("spent"))
        assertEquals(-1000L, card.getLong("remaining"))
        assertEquals("unsupported", query.execute("ledger_budget", JSONObject().put("category", "餐饮")).getString("status"))
        assertEquals("unsupported", query.execute("ledger_budget", JSONObject().put("period", "this_week")).getString("status"))
        val january = AssistantQueryService(store, zone, monthlyLimit = { 6000L }) { LocalDate.parse("2026-01-31") }
        for (period in listOf("this_quarter", "this_year")) {
            assertEquals("unsupported", january.execute("ledger_budget", JSONObject().put("period", period)).getString("status"))
        }
    }

    @Test
    fun dailyFiltersAndReimbursementMatchLedgerReadViews() = withStore { store ->
        val account = net.ankio.ledger.data.LedgerAccount(name = "合成差旅账户", amountCents = 20000)
        store.merge(listOf(
            row("2026-11-02", 2800, merchant = "合成餐馆", category = "餐饮/外卖").copy(
                accountUid = account.uid, tags = listOf("差旅"), requiresReimbursement = true,
            ),
            row("2026-11-03", 1900, merchant = "合成商店", category = "日用").copy(tags = listOf("差旅补充")),
        ), listOf(account))
        val service = AssistantQueryService(store, zone)
        val page = LedgerReadView(store)
        val range = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
        val all = page.records("2026-11", statistical = true).getJSONArray("records")
        val cases = listOf(
            JSONObject() to all,
            JSONObject().put("category", "餐饮") to page.records("2026-11", category = "餐饮", statistical = true).getJSONArray("records"),
            JSONObject().put("merchant", "合成餐馆") to page.records("2026-11", search = "合成餐馆", statistical = true).getJSONArray("records"),
            JSONObject().put("account", account.name) to org.json.JSONArray().put(all.getJSONObject(1)),
            JSONObject().put("tags", JSONArray().put("差旅")) to page.records("2026-11", tag = "差旅").getJSONArray("records"),
            JSONObject().put("reimbursement", "required") to page.records("2026-11", reimbursement = "required").getJSONArray("records"),
        )
        fun ids(rows: JSONArray) = (0 until rows.length()).map { rows.getJSONObject(it).getLong("id") }
        for ((filter, expected) in cases) {
            val args = JSONObject(range.toString())
            filter.keys().forEach { args.put(it, filter.get(it)) }
            val actual = service.execute("ledger_list", args).getJSONObject("card").getJSONArray("rows")
            assertEquals(filter.toString(), ids(expected), ids(actual))
        }
    }

    @Test
    fun reimbursementUsesTheSamePostedExpensesAsReimbursementPage() = withStore { store ->
        val expense = row("2026-11-02", 2800, merchant = "报销支出").copy(requiresReimbursement = true)
        val income = row("2026-11-03", 1900, merchant = "带标记的收入", direction = Direction.INCOME).copy(requiresReimbursement = true)
        val pending = row("2026-11-04", 1100, merchant = "带标记的待确认支出", state = RecordState.REVIEW).copy(requiresReimbursement = true)
        val deleted = row("2026-11-05", 500, merchant = "已暂删支出").copy(requiresReimbursement = true)
        store.merge(listOf(expense, income, pending, deleted))
        assertTrue(store.softDelete(store.all().single { it.uid == deleted.uid }.id))
        val page = net.ankio.ledger.data.ReimbursementStore(context, store).snapshot().getJSONArray("expenses")
        val args = JSONObject("""{"from":"2026-11-01","through":"2026-11-30","reimbursement":"required"}""")
        val service = AssistantQueryService(store, zone)
        val rows = service.execute("ledger_list", args).getJSONObject("card").getJSONArray("rows")
        assertEquals(1, page.length())
        assertEquals(1, rows.length())
        assertEquals(page.getJSONObject(0).getLong("id"), rows.getJSONObject(0).getLong("id"))
        assertEquals("no_match", service.execute("ledger_list", args.put("state", "review")).getString("status"))
    }

    @Test
    fun monthComparisonStopsAtShorterMonthEnd() = withStore { store ->
        store.merge(listOf(row("2026-02-28", 900), row("2026-03-01", 400), row("2026-03-31", 1500)))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-03-31") }
        val card = service.execute("ledger_compare", JSONObject().put("period", "this_month"))
            .getJSONObject("card")
        assertEquals("2026-02-01", card.getString("baseFrom"))
        assertEquals("2026-02-28", card.getString("baseThrough"))
        assertEquals(900L, card.getLong("base"))
        assertEquals(1900L, card.getLong("current"))
    }

    @Test
    fun monthlyReportRanksChangesAcrossThreeComparableMonths() = withStore { store ->
        store.merge(listOf(
            row("2026-03-02", 1000), row("2026-04-02", 2000), row("2026-05-02", 3000),
            row("2026-05-04", 700, category = "交通"), row("2026-05-18", 9000),
            row("2026-06-02", 1400, category = "餐饮/外卖"), row("2026-06-05", 3000, category = "购物"),
            row("2026-06-06", 1500, category = "餐饮"), row("2026-06-07", 10000, note = "退款"),
            row("2026-06-09", 10000), row("2026-06-03", 5000, direction = Direction.INCOME),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-06-08") }
        val args = JSONObject().put("period", "this_month").put("baseline", "recent_three_months")
            .put("exclude", JSONArray().put("退款"))
        val card = service.execute("ledger_compare", args).getJSONObject("card")
        assertEquals("report", card.getString("kind"))
        assertEquals(5900L, card.getLong("current"))
        assertEquals(3, card.getInt("count"))
        assertEquals(2233L, card.getLong("base"))
        assertEquals(3667L, card.getLong("delta"))
        assertEquals(2200L, card.getLong("previousDelta"))
        val rows = card.getJSONArray("rows")
        assertEquals("购物", rows.getJSONObject(0).getString("name"))
        assertEquals(3000L, rows.getJSONObject(0).getLong("delta"))
        assertEquals(900L, rows.getJSONObject(1).getLong("delta"))
        assertEquals(2, rows.length())
        val detail = card.getJSONObject("detail")
        val all = service.reportRecords(detail, null, 0, 0)
        assertEquals(3, all.getInt("count"))
        assertEquals(5900L, all.getLong("amount"))
        assertEquals(3, all.getJSONArray("records").length())
        store.merge(listOf(row("2026-06-07", 2000, category = "餐饮/外卖")))
        val refreshed = service.reportRecords(detail, null, 0, 0)
        assertEquals(4, refreshed.getInt("count"))
        assertEquals(7900L, refreshed.getLong("amount"))
        val category = service.reportRecords(detail, "餐饮", 0, 0)
        assertEquals(3, category.getInt("count"))
        assertEquals(4900L, category.getLong("amount"))
        assertEquals(3, category.getJSONArray("records").length())
        assertTrue(category.getJSONArray("records").let { rows ->
            (0 until rows.length()).any { rows.getJSONObject(it).getLong("statisticalAmountCents") == 1400L }
        })
    }

    @Test
    fun monthlyReportKeepsFractionalAverageForRatioAndShowsActualBasePeriods() = withStore { store ->
        store.merge(listOf(
            row("2025-12-02", 2), row("2026-01-02", 1), row("2026-02-02", 1),
            row("2026-03-31", 2),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-03-31") }
        val card = service.execute("ledger_compare", JSONObject().put("baseline", "recent_three_months"))
            .getJSONObject("card")
        assertEquals(1L, card.getLong("base"))
        assertEquals(0.5, card.getDouble("ratio"), 0.0001)
        val periods = card.getJSONArray("basePeriods")
        assertEquals(3, periods.length())
        assertEquals("2026-02-01", periods.getJSONObject(0).getString("from"))
        assertEquals("2026-02-28", periods.getJSONObject(0).getString("through"))
        assertEquals("2026-01-01", periods.getJSONObject(1).getString("from"))
        assertEquals("2026-01-31", periods.getJSONObject(1).getString("through"))
        assertEquals("2025-12-01", periods.getJSONObject(2).getString("from"))
        assertEquals("2025-12-31", periods.getJSONObject(2).getString("through"))
    }

    /** 不足一分的真实下降仍要给出趋势，不能因为差额取整为 0 就说持平。 */
    @Test
    fun monthlyReportKeepsTrendForSubCentChange() = withStore { store ->
        store.merge(listOf(
            row("2025-12-02", 1), row("2026-01-02", 1), row("2026-02-02", 2),
            row("2026-03-31", 1),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-03-31") }
        val card = service.execute("ledger_compare", JSONObject().put("baseline", "recent_three_months"))
            .getJSONObject("card")
        // 月均 4/3 分，本期 1 分：绝对差额不足一分，但比例确为下降。
        assertEquals(0L, card.getLong("delta"))
        assertEquals(-0.25, card.getDouble("ratio"), 0.0001)
        assertEquals("lower", card.getString("trend"))
    }

    /** 追问只继承日期、模型未再传 period 时，对比基期仍按自然月同期计算。 */
    @Test
    fun followUpComparisonUsesMonthStartWhenPeriodIsOmitted() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000), row("2026-11-05", 1000),
            // 紧邻本期的等长区间（11 月 26-30 日）放一笔大额，用来区分两种基期算法。
            row("2026-11-26", 90000),
            row("2026-12-01", 3000),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-05") }
        val previous = JSONObject().put("from", "2026-12-01").put("through", "2026-12-05")
            .put("direction", "expense")
        val card = service.execute("ledger_compare", JSONObject(), previous).getJSONObject("card")
        assertEquals("2026-11-01", card.getString("baseFrom"))
        assertEquals("2026-11-05", card.getString("baseThrough"))
        assertEquals(2000L, card.getLong("base"))
    }

    /** 金额上下限按分做数值比较，不能因为绑定成字符串而失效。 */
    @Test
    fun amountRangeFiltersByCents() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 20000), row("2026-11-03", 5000)))
        val service = AssistantQueryService(store, zone)
        fun rows(args: JSONObject) = service.execute("ledger_list", args).getJSONObject("card").getJSONArray("rows")
        val range = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
        val atLeast = rows(JSONObject(range.toString()).put("amountMin", 10000))
        assertEquals(1, atLeast.length())
        assertEquals(20000L, atLeast.getJSONObject(0).getLong("amount"))
        val atMost = rows(JSONObject(range.toString()).put("amountMax", 10000))
        assertEquals(1, atMost.length())
        assertEquals(5000L, atMost.getJSONObject(0).getLong("amount"))
    }

    @Test
    fun monthlyReportKeepsCurrentAmountWhenHistoryIsMissing() = withStore { store ->        store.merge(listOf(row("2026-05-02", 1000), row("2026-06-04", 1500)))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-06-08") }
        val card = service.execute("ledger_compare", JSONObject().put("baseline", "recent_three_months"))
            .getJSONObject("card")
        assertEquals(1500L, card.getLong("current"))
        assertEquals(1, card.getInt("count"))
        assertTrue(card.isNull("base"))
        assertTrue(card.isNull("delta"))
        assertEquals(0, card.getJSONArray("rows").length())
    }

    /** 同一账本上，助手汇总的金额与笔数必须和统计页完全一致。 */
    @Test
    fun summaryMatchesStatisticsTotals() = withStore { store ->
        store.merge(
            listOf(
                row("2026-11-02", 1200),
                row("2026-11-03", 3400, merchant = "美团外卖", category = "餐饮/外卖"),
                row("2026-11-04", 5000, category = "交通"),
                row("2026-11-05", 800000, direction = Direction.INCOME, category = "工作收入"),
                row("2026-11-06", 900, state = RecordState.REVIEW),
                row("2026-10-31", 7000),
            )
        )
        // 软删除的记录不计入统计。
        val removed = store.saveEdited(row("2026-11-07", 1500))
        store.softDelete(removed.id)

        val expected = LedgerReadView(store).statistics("2026-11-01", "2026-11-30", false, "")
            .getJSONObject("totals")
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        )
        assertEquals("ok", result.getString("status"))
        val totals = result.getJSONObject("card").getJSONObject("totals")
        assertEquals(expected.getLong("expense"), totals.getLong("expense"))
        assertEquals(expected.getLong("income"), totals.getLong("income"))
        assertEquals(expected.getInt("expenseCount"), totals.getInt("expenseCount"))
        assertEquals(expected.getInt("incomeCount"), totals.getInt("incomeCount"))
        assertEquals(totals.getLong("income") - totals.getLong("expense"), totals.getLong("balance"))
        // 待确认账单不进入已入账汇总。
        assertEquals(3, totals.getInt("expenseCount"))
    }

    /** 一级分类筛选自动包含二级，与统计页分类口径一致。 */
    @Test
    fun topLevelCategoryIncludesChildren() = withStore { store ->
        store.merge(
            listOf(
                row("2026-11-02", 1200, category = "餐饮"),
                row("2026-11-03", 3400, category = "餐饮/外卖"),
                row("2026-11-04", 5000, category = "交通"),
            )
        )
        val result = AssistantQueryService(store, zone).execute(
            "ledger_breakdown",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("category", "餐饮").put("groupBy", "category"),
        )
        assertEquals("ok", result.getString("status"))
        val rows = result.getJSONObject("card").getJSONArray("rows")
        assertEquals(1, rows.length())
        val only = rows.getJSONObject(0)
        assertEquals("餐饮", only.getString("name"))
        assertEquals(4600L, only.getLong("amount"))
        assertEquals(2, only.getInt("count"))
    }

    /** 追问只替换显式给出的条件，其余沿用上一轮。 */
    @Test
    fun followUpInheritsPreviousFilters() = withStore { store ->
        store.merge(
            listOf(
                row("2026-11-02", 1000, merchant = "美团外卖"),
                row("2026-11-03", 2000, merchant = "饿了么"),
                row("2026-10-02", 3000, merchant = "美团外卖"),
            )
        )
        val service = AssistantQueryService(store, zone)
        val first = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("merchant", "美团外卖"),
        )
        assertEquals(1000L, first.getJSONObject("card").getJSONObject("totals").getLong("expense"))
        // 只改日期，商户条件继续生效。
        val second = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-10-01").put("through", "2026-10-31"),
            previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("merchant", "美团外卖"),
        )
        assertEquals(3000L, second.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 追问只换周期时，分类等条件必须继续生效（真实模型实测踩过）。 */
    @Test
    fun followUpWithNewPeriodKeepsCategory() = withStore { store ->
        store.merge(
            listOf(
                row("2026-11-02", 1000, category = "餐饮"),
                row("2026-11-03", 2000, category = "交通"),
                row("2026-10-02", 3000, category = "餐饮"),
            )
        )
        val previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("category", "餐饮")
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-10-01").put("through", "2026-10-31"),
            previous = previous,
        )
        assertEquals(3000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 模型判断换了话题时传 reset，上一轮条件全部清空。 */
    @Test
    fun resetDropsPreviousFilters() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, category = "餐饮"), row("2026-11-03", 2000, category = "交通")))
        val previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("category", "餐饮")
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("reset", true).put("from", "2026-11-01").put("through", "2026-11-30"),
            previous = previous,
        )
        assertEquals(3000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 新话题不带 previous，旧条件不会残留。 */
    @Test
    fun newTopicStartsWithEmptyFilters() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "美团外卖"), row("2026-11-03", 2000, merchant = "饿了么")))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
            previous = null,
        )
        assertEquals(3000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 空结果是 no_match，卡片不会生成。 */
    @Test
    fun emptyRangeReturnsNoMatch() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-09-01").put("through", "2026-09-30"),
        )
        assertEquals("no_match", result.getString("status"))
        assertFalse(result.has("card"))
    }

    /** 写入类工具一律拒绝，账本笔数不变。 */
    @Test
    fun writeToolsAreRejectedAndLedgerUntouched() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000)))
        val service = AssistantQueryService(store, zone)
        val before = count(store)
        for (tool in listOf("ledger_add", "ledger_delete", "ledger_update", "sql_query")) {
            val result = service.execute(tool, JSONObject().put("amount", 999))
            assertEquals("unsupported", result.getString("status"))
        }
        assertEquals(before, count(store))
    }

    /** 商户有多个匹配时返回候选，不静默选一个。 */
    @Test
    fun ambiguousMerchantReturnsCandidates() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "美团外卖"), row("2026-11-03", 2000, merchant = "美团酒店")))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("merchant", "美团"),
        )
        assertEquals("needs_clarification", result.getString("status"))
        assertEquals("merchant", result.getString("field"))
        val candidates = result.getJSONArray("candidates")
        assertEquals(2, candidates.length())
        assertTrue((0 until candidates.length()).map { candidates.getString(it) }.containsAll(listOf("美团外卖", "美团酒店")))
    }

    /** 用户点选候选后，选择优先于模型给的模糊词。 */
    @Test
    fun selectionOverridesAmbiguousTerm() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "美团外卖"), row("2026-11-03", 2000, merchant = "美团酒店")))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("merchant", "美团"),
            previous = null,
            selection = JSONObject().put("filters", JSONObject().put("merchant", "美团外卖")),
        )
        assertEquals("ok", result.getString("status"))
        assertEquals(1000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 消歧后带 selection 继续原查询。 */
    @Test
    fun selectionContinuesOriginalQuery() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "美团外卖"), row("2026-11-03", 2000, merchant = "美团酒店")))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
            previous = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
            selection = JSONObject().put("filters", JSONObject().put("merchant", "美团外卖")),
        )
        assertEquals(1000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 基期没有账单时对比返回 no_match，不编造比例。 */
    @Test
    fun compareWithEmptyBaseReturnsNoMatch() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_compare",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("baseFrom", "2025-11-01").put("baseThrough", "2025-11-30"),
        )
        assertEquals("no_match", result.getString("status"))
    }

    /** 对比按实际区间回显差额与比例。 */
    @Test
    fun compareReturnsDeltaAndRatio() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 3000), row("2026-10-02", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_compare",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("baseFrom", "2026-10-01").put("baseThrough", "2026-10-31")
                .put("metric", "amount"),
        )
        val card = result.getJSONObject("card")
        assertEquals(3000L, card.getLong("current"))
        assertEquals(2000L, card.getLong("base"))
        assertEquals(1000L, card.getLong("delta"))
        assertEquals(0.5, card.getDouble("ratio"), 0.0001)
        assertEquals("higher", card.getString("trend"))
    }

    @Test fun estimateOfferCallsOnlyTheActualCurrentMonthThisMonth() = withStore { store ->
        store.merge(listOf(
            row("2025-12-02", 1000, merchant = "合成外卖甲"),
            row("2026-12-03", 1200, merchant = "合成外卖乙"),
        ))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
        fun offer(from: String, through: String) = service.execute("ledger_summary", JSONObject()
            .put("from", from).put("through", through).put("keyword", "外卖"))
            .getString("message")

        assertFalse(offer("2025-12-01", "2025-12-31").contains("本月"))
        assertFalse(offer("2025-12-01", "2026-12-07").contains("本月"))
        assertTrue(offer("2026-12-01", "2026-12-07").contains("本月"))
    }

    /** 不完整基期是用户可达的拒绝；有效基期才会生成确认提议及其本机范围。 */
    @Test fun comparisonEstimateRejectsIncompleteBasePeriodBeforeOffering() = withStore { store ->
        val today = LocalDate.now(zone)
        val from = today.withDayOfMonth(1)
        val baseFrom = from.minusMonths(1)
        val baseThrough = from.minusDays(1)
        store.merge(listOf(row(today.toString(), 1200, merchant = "合成外卖基期探测")))
        val service = AssistantQueryService(store, zone)
        fun execute(baseStart: String, baseEnd: String?) = service.execute(
            "ledger_compare",
            JSONObject().put("from", from.toString()).put("through", today.toString())
                .put("direction", "expense").put("keyword", "外卖")
                .put("baseFrom", baseStart).apply { baseEnd?.let { put("baseThrough", it) } },
        )

        assertEquals("只有基期起日", "invalid_filter", execute(baseFrom.toString(), null).getString("status"))
        assertEquals("只有基期结束日", "invalid_filter", execute("", baseThrough.toString()).getString("status"))
        assertEquals("非法基期日期", "invalid_filter", execute("2026-13-45", "2026-12-01").getString("status"))
        val valid = execute(baseFrom.toString(), baseThrough.toString())
        assertEquals("needs_clarification", valid.getString("status"))
        assertTrue(valid.optJSONObject("estimateBaseScope") != null)
    }

    @Test fun keywordEstimateKeepsResolvedFiltersForTheConsentRerun() = withStore { store ->
        val salary = net.ankio.ledger.data.LedgerAccount(name = "工资账户", amountCents = 0)
        val other = net.ankio.ledger.data.LedgerAccount(name = "日用账户", amountCents = 0)
        store.merge(listOf(
            row("2026-11-02", 1200, merchant = "合成外卖甲").copy(accountUid = salary.uid),
            row("2026-11-03", 1800, merchant = "合成乙", note = "明确外卖").copy(accountUid = salary.uid),
            // 其他账户也有同关键词，避免只靠关键词就碰巧算出相同金额。
            row("2026-11-04", 9000, merchant = "合成外卖丙").copy(accountUid = other.uid),
        ), listOf(salary, other))
        val service = AssistantQueryService(store, zone) { LocalDate.parse("2026-12-07") }
        val proposed = service.execute("ledger_summary", JSONObject()
            .put("period", "this_month").put("from", "2026-11-01").put("through", "2026-11-30")
            .put("direction", "expense").put("keyword", "外卖").put("account", "工资账户")
            .put("metric", "amount").put("reset", true))
        assertEquals("needs_clarification", proposed.getString("status"))
        val args = proposed.getJSONObject("estimateArgs")
        assertEquals("2026-11-01", args.getString("from"))
        assertEquals("2026-11-30", args.getString("through"))
        assertEquals("工资账户", args.getString("account"))
        assertEquals("外卖", args.getString("keyword"))
        assertFalse(args.has("period"))
        assertEquals("amount", args.getString("metric"))
        assertFalse(args.has("reset"))

        val confirmed = service.execute("ledger_summary", args,
            selection = JSONObject().put("estimate", AssistantQueryService.ESTIMATE_CHOICES.first()))
        val card = confirmed.getJSONObject("card")
        assertEquals(3000L, card.getJSONObject("totals").getLong("expense"))
        assertEquals("2026-11-01", card.getString("from"))
        assertEquals("2026-11-30", card.getString("through"))
        val appliedFilters = card.getJSONArray("filters")
        assertTrue((0 until appliedFilters.length()).any {
            appliedFilters.getJSONObject(it).getString("label") == "账户" &&
                appliedFilters.getJSONObject(it).getString("value") == "工资账户"
        })
    }

    @Test fun keywordMatchesNote() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, note = "重庆火锅"), row("2026-11-03", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("keyword", "火锅"),
        )
        val rows = result.getJSONObject("card").getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals(1000L, rows.getJSONObject(0).getLong("amount"))
    }

    /** keyword 在商户和分类中同样能命中。 */
    @Test
    fun keywordMatchesMerchantAndCategory() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, merchant = "瑞幸咖啡", category = "餐饮/咖啡"),
            row("2026-11-03", 2000, merchant = "地铁", category = "交通"),
        ))
        val service = AssistantQueryService(store, zone)
        fun hit(keyword: String) = service.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("keyword", keyword),
        ).getJSONObject("card").getJSONArray("rows")
        assertEquals(1, hit("瑞幸").length())
        assertEquals(1, hit("交通").length())
    }

    /** 外卖只统计明确带外卖字样的记录，堂食餐饮和无标记餐饮不能算进来。 */
    @Test
    fun takeoutKeywordCountsOnlyRecordsThatMentionTakeout() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 3400, merchant = "合成外卖甲", category = "餐饮/外卖"),
            row("2026-11-03", 1200, merchant = "合成堂食", category = "餐饮"),
            row("2026-11-04", 500, merchant = "地铁", category = "交通"),
        ))
        val service = AssistantQueryService(store, zone)
        val proposed = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("keyword", "外卖"),
        )
        // 关键词统计先给无金额的估算提议，同意后才按本机范围汇总。
        assertEquals("needs_clarification", proposed.getString("status"))
        assertFalse(proposed.has("card"))
        val confirmed = service.execute(
            "ledger_summary", proposed.getJSONObject("estimateArgs"),
            selection = JSONObject().put("estimate", AssistantQueryService.ESTIMATE_CHOICES.first()),
        )
        // 4600 是全部餐饮总额；这里只能返回明确外卖的 3400。
        val totals = confirmed.getJSONObject("card").getJSONObject("totals")
        assertEquals(3400L, totals.getLong("expense"))
        assertEquals(1, totals.getInt("expenseCount"))
    }

    /** 账本只有餐饮、没有可靠外卖标记时，问外卖应说明缺少依据，不能把餐饮总额当外卖。 */
    @Test
    fun takeoutQueryWithoutTakeoutEvidenceReturnsNoMatch() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1200, merchant = "合成堂食", category = "餐饮"),
            row("2026-11-03", 800, merchant = "合成午餐", category = "餐饮"),
        ))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("keyword", "外卖"),
        )
        assertEquals("no_match", result.getString("status"))
        assertFalse(result.has("card"))
    }

    /** % 和 _ 按字面匹配，不能当通配符把整表带出来。 */
    @Test
    fun keywordWildcardIsLiteral() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000), row("2026-11-03", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("keyword", "%"),
        )
        assertEquals("no_match", result.getString("status"))
    }

    /** 渠道占位商户（支付宝支出）仍计入金额，不作为异常记录丢掉。 */
    @Test
    fun placeholderMerchantStillCounted() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 2850, merchant = "支付宝支出"),
            row("2026-11-03", 1000, merchant = "河南老式烩面"),
        ))
        val service = AssistantQueryService(store, zone)
        val summary = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        )
        assertEquals(3850L, summary.getJSONObject("card").getJSONObject("totals").getLong("expense"))
        val rows = service.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        ).getJSONObject("card").getJSONArray("rows")
        // 当前按普通商户返回；「商户未知」标记留待展示层处理。
        assertTrue((0 until rows.length()).any { rows.getJSONObject(it).getString("merchant") == "支付宝支出" })
    }

    /** 明细最多 20 条，count 是返回行数；总数要看 summary，不能拿它当全部命中。 */
    @Test
    fun listCapsAtTwentyWhileSummaryCountsAll() = withStore { store ->
        store.merge((1..25).map { row("2026-11-%02d".format(it), it * 100L) })
        val service = AssistantQueryService(store, zone)
        val list = service.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        ).getJSONObject("card")
        assertEquals(20, list.getJSONArray("rows").length())
        assertEquals(20, list.getInt("count"))
        val summary = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        )
        assertEquals(25, summary.getJSONObject("card").getJSONObject("totals").getInt("expenseCount"))
    }

    /** 按金额排序取出金额最大的几笔，不能按备注列排序。 */
    @Test
    fun listByAmountSortsLargestFirst() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000), row("2026-11-03", 9000), row("2026-11-04", 5000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("sort", "amount").put("limit", 2),
        )
        val rows = result.getJSONObject("card").getJSONArray("rows")
        assertEquals(2, rows.length())
        assertEquals(9000L, rows.getJSONObject(0).getLong("amount"))
        assertEquals(5000L, rows.getJSONObject(1).getLong("amount"))
    }

    /** 待确认账单单独列出，不影响已入账汇总。 */
    @Test
    fun reviewOnlyListsPendingRecords() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000), row("2026-11-03", 2500, state = RecordState.REVIEW)))
        val service = AssistantQueryService(store, zone)
        val pending = service.execute(
            "ledger_list",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30").put("state", "review"),
        )
        val rows = pending.getJSONObject("card").getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals("REVIEW", rows.getJSONObject(0).getString("state"))
        val posted = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30"),
        )
        assertEquals(1, posted.getJSONObject("card").getJSONObject("totals").getInt("expenseCount"))
    }

    @Test
    fun refundsUseLedgerStatusAndPendingKeepsUnknownAmount() = withStore { store ->
        val ordinary = row("2026-11-01", 1100, merchant = "退款字样商户", note = "不是真正退款")
        val original = row("2026-11-02", 8000, merchant = "测试商店")
        val pending = row("2026-11-03", null, merchant = "待核对商店", state = RecordState.REVIEW)
        val refund = net.ankio.ledger.core.RefundInfo("alipay", 10000, 2000, "cumulative", null)
        store.merge(listOf(ordinary, original.copy(bill = original.bill.copy(refund = refund)), pending))
        val service = AssistantQueryService(store, zone)
        val args = JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
        val refunds = service.execute("ledger_list", JSONObject(args.toString()).put("refund", "any"))
            .getJSONObject("card").getJSONArray("rows")
        assertEquals(1, refunds.length())
        val record = store.all().single { it.bill.merchant == "测试商店" }
        val actual = refunds.getJSONObject(0)
        assertEquals(record.state.name, actual.getString("state"))
        assertEquals(record.bill.amountCents, actual.getLong("amount"))
        assertEquals(2000L, actual.getLong("refunded"))
        val reviews = service.execute("ledger_list", JSONObject(args.toString()).put("state", "review").put("merchant", "待核对商店"))
            .getJSONObject("card").getJSONArray("rows")
        assertEquals(1, reviews.length())
        assertTrue(reviews.getJSONObject(0).isNull("amount"))
        for (tool in listOf("ledger_summary", "ledger_breakdown", "ledger_compare", "ledger_trend")) {
            val result = service.execute(tool, JSONObject(args.toString()).put("state", "review"))
            assertEquals(tool, "invalid_filter", result.getString("status"))
            assertFalse(result.has("card"))
        }
        assertEquals("no_match", service.execute("ledger_list", JSONObject(args.toString())
            .put("refund", "any").put("state", "review")).getString("status"))
    }

    /** 未知筛选字段被丢弃，不会拼进 SQL。 */
    @Test
    fun unknownArgumentsAreIgnored() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000)))
        val dirty = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("where", "1=1").put("url", "https://example.com"),
        )
        assertEquals("ok", dirty.getString("status"))
        val totals = dirty.getJSONObject("card").getJSONObject("totals")
        assertEquals(1000L, totals.getLong("expense"))
        assertEquals(1, totals.getInt("expenseCount"))
    }

    /** 月度趋势补齐空月份，走势才连续。 */
    @Test
    fun trendFillsEmptyMonths() = withStore { store ->
        store.merge(listOf(row("2026-09-10", 1000), row("2026-11-05", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_trend",
            JSONObject().put("from", "2026-09-01").put("through", "2026-11-30").put("groupBy", "month"),
        )
        assertEquals("ok", result.getString("status"))
        val series = result.getJSONObject("card").getJSONArray("series")
        assertEquals(3, series.length())
        assertEquals("2026年9月", series.getJSONObject(0).getString("label"))
        assertEquals(1000L, series.getJSONObject(0).getLong("expense"))
        assertEquals(0L, series.getJSONObject(1).getLong("expense"))
        assertEquals(2000L, series.getJSONObject(2).getLong("expense"))
    }

    /** 按周分组以周一为边界，首尾不完整的周也各占一个桶。 */
    @Test
    fun trendGroupsByWeek() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000), row("2026-11-10", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_trend",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-15").put("groupBy", "week"),
        )
        val series = result.getJSONObject("card").getJSONArray("series")
        assertEquals(3, series.length())
        assertEquals("2026-10-26", series.getJSONObject(0).getString("from"))
        assertEquals(1000L, series.getJSONObject(1).getLong("expense"))
        assertEquals(2000L, series.getJSONObject(2).getLong("expense"))
    }

    /** 「最近 7 天」按含今天往前数，不落到更早的账单。 */
    @Test
    fun recentDaysIncludesTodayOnly() = withStore { store ->
        val today = LocalDate.now(zone)
        store.merge(listOf(row(today.toString(), 1000), row(today.minusDays(10).toString(), 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("days", 7),
        )
        assertEquals(1000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 「上季度」按自然季度取上一整季。 */
    @Test
    fun lastQuarterResolvesToPreviousQuarter() = withStore { store ->
        val today = LocalDate.now(zone)
        val quarterStart = LocalDate.of(today.year, ((today.monthValue - 1) / 3) * 3 + 1, 1)
        val lastStart = quarterStart.minusMonths(3)
        store.merge(listOf(row(lastStart.plusDays(10).toString(), 5000), row(quarterStart.toString(), 1000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("period", "last_quarter"),
        )
        assertEquals(5000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 「5月1日到5日」省略年份时，落到最近一次发生的年份。 */
    @Test
    fun monthDayRangeInfersYear() = withStore { store ->
        val today = LocalDate.now(zone)
        val year = if (LocalDate.of(today.year, 5, 1).isAfter(today)) today.year - 1 else today.year
        store.merge(listOf(row("$year-05-03", 1000), row("${year - 1}-05-03", 2000)))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "05-01").put("through", "05-05"),
        )
        assertEquals(1000L, result.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    /** 排除词在商户、分类和备注中生效，一级分类能连带排除子类。 */
    @Test
    fun excludeTermsRemoveMatchingRecords() = withStore { store ->
        store.merge(listOf(
            row("2026-11-02", 1000, merchant = "海底捞", category = "餐饮"),
            row("2026-11-03", 2000, merchant = "退款", category = "餐饮"),
            row("2026-11-04", 3000, category = "交通/地铁"),
        ))
        val result = AssistantQueryService(store, zone).execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("exclude", JSONArray().put("退款").put("交通")),
        )
        val totals = result.getJSONObject("card").getJSONObject("totals")
        assertEquals(1000L, totals.getLong("expense"))
        assertEquals(1, totals.getInt("expenseCount"))
    }

    /** 排除条件随 carry 进入下一轮追问。 */
    @Test
    fun excludeCarriesIntoFollowUp() = withStore { store ->
        store.merge(listOf(row("2026-11-02", 1000, merchant = "海底捞"), row("2026-11-03", 2000, merchant = "退款")))
        val service = AssistantQueryService(store, zone)
        val first = service.execute(
            "ledger_summary",
            JSONObject().put("from", "2026-11-01").put("through", "2026-11-30")
                .put("exclude", JSONArray().put("退款")),
        )
        val carry = first.getJSONObject("card").getJSONObject("detail").getJSONObject("carry")
        val second = service.execute("ledger_summary", JSONObject(), previous = carry)
        assertEquals(1000L, second.getJSONObject("card").getJSONObject("totals").getLong("expense"))
    }

    private fun count(store: LedgerStore): Int =
        store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records", null).use { it.moveToFirst(); it.getInt(0) }
}
