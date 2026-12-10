package net.ankio.ledger.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** 周期账的日期推算：改任何一条规则都应先让这里失败。 */
class RecurringScheduleTest {

    private fun date(value: String) = LocalDate.parse(value)

    private fun rule(
        frequency: RecurrenceFrequency,
        startsOn: String,
        interval: Int = 1,
        endsOn: String? = null,
        dayOfMonth: Int? = null,
        dayOfWeek: Int? = null,
    ) = RecurrenceRule(frequency, interval, date(startsOn), endsOn?.let(::date), dayOfMonth, dayOfWeek)

    private fun dates(rule: RecurrenceRule, through: String) =
        RecurringSchedule.occurrences(rule, date(through)).map { it.toString() }

    @Test
    fun `每日按间隔天数推进`() {
        val result = dates(rule(RecurrenceFrequency.DAILY, "2026-01-01", interval = 3), "2026-01-10")
        assertEquals(listOf("2026-01-01", "2026-01-04", "2026-01-07", "2026-01-10"), result)
    }

    @Test
    fun `每周对齐到开始日之后的首个目标星期`() {
        // 2026-01-01 是周四，第一个周一是 01-05。
        val result = dates(
            rule(RecurrenceFrequency.WEEKLY, "2026-01-01", dayOfWeek = 1),
            "2026-01-31",
        )
        assertEquals(listOf("2026-01-05", "2026-01-12", "2026-01-19", "2026-01-26"), result)
    }

    @Test
    fun `每月 31 号在小月落到月末`() {
        val result = dates(
            rule(RecurrenceFrequency.MONTHLY, "2026-01-31", dayOfMonth = 31),
            "2026-04-30",
        )
        // 2026 不是闰年，2 月只有 28 天；3 月回到 31 号，说明没有逐月累加漂移。
        assertEquals(listOf("2026-01-31", "2026-02-28", "2026-03-31", "2026-04-30"), result)
    }

    @Test
    fun `开始日之前的月份不补`() {
        // 10 月 15 日建的「每月 1 号」，不该补出 10 月 1 日那一笔。
        val result = dates(
            rule(RecurrenceFrequency.MONTHLY, "2026-10-15", dayOfMonth = 1),
            "2026-12-31",
        )
        assertEquals(listOf("2026-11-01", "2026-12-01"), result)
    }

    @Test
    fun `隔月用间隔 2 表达`() {
        val result = dates(
            rule(RecurrenceFrequency.MONTHLY, "2026-01-15", interval = 2, dayOfMonth = 15),
            "2026-06-30",
        )
        assertEquals(listOf("2026-01-15", "2026-03-15", "2026-05-15"), result)
    }

    @Test
    fun `每年 2 月 29 日在平年落到 28 日`() {
        val result = dates(rule(RecurrenceFrequency.YEARLY, "2024-02-29"), "2028-12-31")
        assertEquals(
            listOf("2024-02-29", "2025-02-28", "2026-02-28", "2027-02-28", "2028-02-29"),
            result,
        )
    }

    @Test
    fun `结束日之后不再生成`() {
        val result = dates(
            rule(RecurrenceFrequency.DAILY, "2026-01-01", endsOn = "2026-01-05"),
            "2026-01-31",
        )
        assertEquals(listOf("2026-01-01", "2026-01-02", "2026-01-03", "2026-01-04", "2026-01-05"), result)
    }

    @Test
    fun `目标日期早于开始日时没有发生日`() {
        val result = dates(rule(RecurrenceFrequency.DAILY, "2026-02-01"), "2026-01-31")
        assertTrue(result.isEmpty())
    }

    @Test
    fun `补记只取水位线之后并推进到目标日期`() {
        val plan = RecurringCatchUp.plan(
            rule(RecurrenceFrequency.MONTHLY, "2026-01-01", dayOfMonth = 1),
            lastGeneratedOn = date("2026-02-01"),
            today = date("2026-04-15"),
        )
        requireNotNull(plan)
        assertEquals(listOf("2026-03-01", "2026-04-01"), plan.dates.map { it.toString() })
        assertEquals("2026-04-15", plan.watermark.toString())
        assertEquals(2, plan.pending)
    }

    @Test
    fun `超过单次额度时只写一部分并把水位线停在最后一笔`() {
        val plan = RecurringCatchUp.plan(
            rule(RecurrenceFrequency.DAILY, "2026-01-01"),
            lastGeneratedOn = null,
            today = date("2026-01-10"),
            capacity = 3,
        )
        requireNotNull(plan)
        assertEquals(listOf("2026-01-01", "2026-01-02", "2026-01-03"), plan.dates.map { it.toString() })
        assertEquals("2026-01-03", plan.watermark.toString())
        assertEquals(10, plan.pending)
    }

    @Test
    fun `已经补到今天时不再产生计划`() {
        val plan = RecurringCatchUp.plan(
            rule(RecurrenceFrequency.DAILY, "2026-01-01"),
            lastGeneratedOn = date("2026-01-10"),
            today = date("2026-01-10"),
        )
        assertNull(plan)
    }

    @Test
    fun `开始日晚于今天时不产生计划`() {
        val plan = RecurringCatchUp.plan(
            rule(RecurrenceFrequency.DAILY, "2026-02-01"),
            lastGeneratedOn = null,
            today = date("2026-01-10"),
        )
        assertNull(plan)
    }

    @Test
    fun `结束日已过完时计划标记为可停用`() {
        val plan = RecurringCatchUp.plan(
            rule(RecurrenceFrequency.DAILY, "2026-01-01", endsOn = "2026-01-05"),
            lastGeneratedOn = null,
            today = date("2026-01-10"),
        )
        requireNotNull(plan)
        assertTrue(plan.finished)
    }

    @Test
    fun `还有后续发生日时不停用`() {
        val plan = RecurringCatchUp.plan(
            rule(RecurrenceFrequency.DAILY, "2026-01-01", endsOn = "2026-01-20"),
            lastGeneratedOn = null,
            today = date("2026-01-10"),
        )
        requireNotNull(plan)
        assertEquals(false, plan.finished)
    }
}
