package net.ankio.ledger.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** 连续记账：改倒数的断点规则应先让这里失败。 */
class StreakTest {

    private fun compute(vararg days: Boolean) = StreakCalculator.compute(days.toList())

    @Test
    fun `没有账单时全是零`() {
        val result = StreakCalculator.compute(emptyList())
        assertEquals(Streaks(0, 0, 0), result)
    }

    @Test
    fun `每天都记账时三项相等`() {
        val result = compute(true, true, true, true)
        assertEquals(Streaks(recorded = 4, current = 4, longest = 4), result)
    }

    @Test
    fun `今天还没记账时从昨天往回数`() {
        // 今天（最后一位）空着，前面三天连着记了，连续天数仍是 3。
        val result = compute(true, true, true, false)
        assertEquals(3, result.current)
        assertEquals(3, result.longest)
        assertEquals(3, result.recorded)
    }

    @Test
    fun `今天记了账就只有一天连续`() {
        val result = compute(true, false, true)
        assertEquals(1, result.current)
        assertEquals(1, result.longest)
        assertEquals(2, result.recorded)
    }

    @Test
    fun `中间断开时只数最后一段`() {
        // 昨天断了，今天记了：连续 1 天，最长是月初那两天。
        val result = compute(true, true, false, true)
        assertEquals(1, result.current)
        assertEquals(2, result.longest)
        assertEquals(3, result.recorded)
    }

    @Test
    fun `今天和昨天都没记账时连续为零`() {
        val result = compute(true, true, false, false)
        assertEquals(0, result.current)
        assertEquals(2, result.longest)
    }

    @Test
    fun `只有今天记账时连续为一天`() {
        val result = compute(false, false, true)
        assertEquals(1, result.current)
        assertEquals(1, result.longest)
        assertEquals(1, result.recorded)
    }

    @Test
    fun `最长连续取全月最大的一段`() {
        val result = compute(true, true, true, false, true, true)
        assertEquals(2, result.current)
        assertEquals(3, result.longest)
        assertEquals(5, result.recorded)
    }
}
