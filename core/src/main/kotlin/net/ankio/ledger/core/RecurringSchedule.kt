package net.ankio.ledger.core

import java.time.LocalDate
import java.time.YearMonth

/** 周期账的重复节奏。 */
enum class RecurrenceFrequency { DAILY, WEEKLY, MONTHLY, YEARLY }

/**
 * 一条周期规则里与「什么时候发生」有关的字段。
 *
 * 金额、分类、账户等业务字段不在这里：这里只回答日期问题，好让它能被单独测试。
 */
data class RecurrenceRule(
    val frequency: RecurrenceFrequency,
    /** 每 N 个周期一次；隔月就是 MONTHLY + 2。 */
    val intervalCount: Int = 1,
    val startsOn: LocalDate,
    val endsOn: LocalDate? = null,
    /** MONTHLY 用：每月几号；null 取开始日的日。 */
    val dayOfMonth: Int? = null,
    /** WEEKLY 用：0 = 周日；null 取开始日的星期。 */
    val dayOfWeek: Int? = null,
)

/**
 * 周期账的发生日推算。
 *
 * 每次都从 [RecurrenceRule.startsOn] 重新推算，绝不逐月累加：
 * 1 月 31 日的月规则逐月加会漂成 2 月 31 日、再到 3 月 3 日。
 */
object RecurringSchedule {

    /**
     * 推算到 [through] 为止的全部发生日，按日期升序。
     *
     * 结果不含早于开始日的日期 —— 10 月 15 日建的「每月 1 号」规则，
     * 不应该补出一笔 10 月 1 日的账。
     */
    fun occurrences(rule: RecurrenceRule, through: LocalDate): List<LocalDate> {
        // 结束日之后不该再生成任何东西，所以上限取两者较小值。
        val limit = rule.endsOn?.let { if (it < through) it else through } ?: through
        val start = rule.startsOn
        if (limit < start) return emptyList()

        val step = rule.intervalCount.coerceAtLeast(1).toLong()
        val dates = mutableListOf<LocalDate>()

        when (rule.frequency) {
            RecurrenceFrequency.DAILY -> {
                var day = start
                while (day <= limit) {
                    dates += day
                    day = day.plusDays(step)
                }
            }

            RecurrenceFrequency.WEEKLY -> {
                // 锚点是从开始日当天或之后的首个目标星期，之后按整周步进。
                val target = normalizeWeekday(rule.dayOfWeek ?: start.dayOfWeek.value)
                val anchor = start.plusDays(((target - normalizeWeekday(start.dayOfWeek.value)) + 7) % 7L)
                var day = anchor
                while (day <= limit) {
                    dates += day
                    day = day.plusWeeks(step)
                }
            }

            RecurrenceFrequency.MONTHLY -> {
                // 当月没有这一天就取月末，但不改变后续月份的原定日期。
                val day = rule.dayOfMonth ?: start.dayOfMonth
                var cursor = YearMonth.from(start)
                while (true) {
                    val candidate = cursor.atDay(day.coerceAtMost(cursor.lengthOfMonth()))
                    if (candidate > limit) break
                    if (candidate >= start) dates += candidate
                    cursor = cursor.plusMonths(step)
                }
            }

            RecurrenceFrequency.YEARLY -> {
                // 年度规则只看开始日的月日；2 月 29 日在平年落到 2 月 28 日。
                var year = start.year
                while (true) {
                    val length = YearMonth.of(year, start.month).lengthOfMonth()
                    val candidate = LocalDate.of(year, start.month, start.dayOfMonth.coerceAtMost(length))
                    if (candidate > limit) break
                    if (candidate >= start) dates += candidate
                    year += step.toInt()
                }
            }
        }

        return dates
    }

    /** java.time 的星期是 1 = 周一 … 7 = 周日；规则里用 0 = 周日。 */
    private fun normalizeWeekday(value: Int): Long = (value % 7).toLong()
}

/**
 * 一次补记的计划。
 *
 * 水位线 [watermark] 只是优化：真正防重的是数据库上
 * (recurring_rule_id, occurred_at) 的唯一索引，补记重入也不会多记一笔。
 */
data class CatchUpPlan(
    /** 本次要写入的日期。 */
    val dates: List<LocalDate>,
    /** 尚待生成的总笔数，不受本次额度限制。 */
    val pending: Int,
    /** 处理完后水位线应该推到哪里。 */
    val watermark: LocalDate,
    /** 结束日已过完，规则应当停用。 */
    val finished: Boolean,
)

object RecurringCatchUp {
    /** 单次最多写入的笔数；剩下的留给下次，避免一次补出几千笔。 */
    const val MAX_ROWS_PER_RUN = 200

    /**
     * 算出这次要补哪些日期，以及水位线推到哪。
     *
     * @param lastGeneratedOn 上次补到哪一天；null 表示从未补过
     * @return 已经处理到目标日期时返回 null
     */
    fun plan(
        rule: RecurrenceRule,
        lastGeneratedOn: LocalDate?,
        today: LocalDate,
        capacity: Int = MAX_ROWS_PER_RUN,
    ): CatchUpPlan? {
        // 结束日之后不该再生成了，所以水位线的天花板是 min(today, endsOn)。
        val ceiling = rule.endsOn?.let { if (it < today) it else today } ?: today
        if (rule.startsOn > ceiling) return null
        if (lastGeneratedOn != null && lastGeneratedOn >= ceiling) return null

        val all = RecurringSchedule.occurrences(rule, ceiling)
        val fresh = if (lastGeneratedOn == null) all else all.filter { it > lastGeneratedOn }
        val dates = if (capacity > 0) fresh.take(capacity) else emptyList()

        // 没写完时水位线停在最后一笔，下次从这里接着补。
        val complete = dates.size == fresh.size
        val watermark = if (complete) ceiling else dates.lastOrNull() ?: lastGeneratedOn ?: rule.startsOn.minusDays(1)

        return CatchUpPlan(
            dates = dates,
            pending = fresh.size,
            watermark = watermark,
            finished = rule.endsOn != null && rule.endsOn <= today && complete,
        )
    }
}
