package net.ankio.ledger.core

/** 连续记账统计，只覆盖当月。 */
data class Streaks(
    /** 当月有记账的天数。 */
    val recorded: Int,
    /** 从今天（或昨天）往回数的连续天数。 */
    val current: Int,
    /** 当月最长的连续天数。 */
    val longest: Int,
)

object StreakCalculator {
    /**
     * 计算当月的连续记账情况，不跨月累计。
     *
     * @param days 从当月 1 号到今天，每天是否已经记过账（顺序为日期升序）
     */
    fun compute(days: List<Boolean>): Streaks {
        if (days.isEmpty()) return Streaks(0, 0, 0)

        var longest = 0
        var run = 0
        for (filled in days) {
            run = if (filled) run + 1 else 0
            if (run > longest) longest = run
        }

        // 倒着数：今天还没记账不算断，否则用户一早打开就会看到「连续 0 天」。
        var current = 0
        for (index in days.indices.reversed()) {
            if (days[index]) {
                current++
            } else if (index == days.lastIndex) {
                continue
            } else {
                break
            }
        }

        return Streaks(recorded = days.count { it }, current = current, longest = longest)
    }
}
