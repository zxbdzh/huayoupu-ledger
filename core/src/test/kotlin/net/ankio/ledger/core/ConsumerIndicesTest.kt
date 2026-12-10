package net.ankio.ledger.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 消费指数的分档边界：改任何一档阈值都应先让这里的断言失败。 */
class ConsumerIndicesTest {

    private fun input(
        expense: Long = 10_000,
        small: Long = 0,
        categories: Map<String, Long> = emptyMap(),
        netWorth: Long = 0,
        budget: Long? = null,
        fallback: Long? = null,
    ) = ConsumerIndicesCalculator.Input(expense, small, categories, netWorth, budget, fallback)

    @Test
    fun `没有支出时四项都不可计算`() {
        val result = ConsumerIndicesCalculator.compute(input(expense = 0))

        for (reading in listOf(result.engel, result.hedonism, result.latte, result.survival)) {
            assertEquals("—", reading.text)
            assertNull(reading.value)
            assertNull(reading.label)
            assertNull(reading.bar)
        }
    }

    @Test
    fun `恩格尔系数按餐饮支出口径分档`() {
        // 餐饮 6000 / 总支出 10000 = 60%，正好落在「贫困」的下边界。
        val poor = ConsumerIndicesCalculator.compute(input(categories = mapOf("餐饮" to 6_000)))
        assertEquals("贫困", poor.engel.label)
        assertEquals("60%", poor.engel.text)

        // 59% 退到「温饱」。
        val adequate = ConsumerIndicesCalculator.compute(input(categories = mapOf("餐饮" to 5_900)))
        assertEquals("温饱", adequate.engel.label)

        // 低于 30% 是「富足」。
        val wealthy = ConsumerIndicesCalculator.compute(input(categories = mapOf("餐饮" to 2_900)))
        assertEquals("富足", wealthy.engel.label)
    }

    @Test
    fun `恩格尔系数只统计餐饮一级分类`() {
        val result = ConsumerIndicesCalculator.compute(
            input(categories = mapOf("餐饮" to 3_000, "交通" to 7_000)),
        )
        // 交通不算食品，30% 落在「富裕」。
        assertEquals("富裕", result.engel.label)
    }

    @Test
    fun `享乐指数合并购物与休闲娱乐`() {
        val result = ConsumerIndicesCalculator.compute(
            input(categories = mapOf("购物" to 2_000, "休闲娱乐" to 2_000)),
        )
        // 4000 / 10000 = 40%，命中「放纵」。
        assertEquals("放纵", result.hedonism.label)

        val moderate = ConsumerIndicesCalculator.compute(
            input(categories = mapOf("购物" to 1_000, "休闲娱乐" to 1_500)),
        )
        assertEquals("适中", moderate.hedonism.label)
    }

    @Test
    fun `拿铁因子按单笔小额支出占比分档`() {
        val result = ConsumerIndicesCalculator.compute(input(small = 5_000))
        assertEquals("琐碎", result.latte.label)

        val clean = ConsumerIndicesCalculator.compute(input(small = 1_000))
        assertEquals("整洁", clean.latte.label)
    }

    @Test
    fun `生存月数优先用月预算作分母`() {
        // 净资产 30000，预算 10000 → 3 个月，「稳妥」。
        val result = ConsumerIndicesCalculator.compute(input(netWorth = 30_000, budget = 10_000))
        assertEquals("稳妥", result.survival.label)
        assertEquals("3.0 个月", result.survival.text)
    }

    @Test
    fun `没有预算时退回历史月均支出`() {
        val result = ConsumerIndicesCalculator.compute(input(netWorth = 60_000, fallback = 10_000))
        assertEquals("充裕", result.survival.label)
    }

    @Test
    fun `零预算与零月均都不算可计算`() {
        val zeroBudget = ConsumerIndicesCalculator.compute(input(netWorth = 60_000, budget = 0))
        assertNull(zeroBudget.survival.value)

        val zeroFallback = ConsumerIndicesCalculator.compute(input(netWorth = 60_000, fallback = 0))
        assertNull(zeroFallback.survival.value)
    }

    @Test
    fun `净资产为零或负数时生存月数不可计算`() {
        assertNull(ConsumerIndicesCalculator.compute(input(netWorth = 0, budget = 10_000)).survival.value)
        assertNull(ConsumerIndicesCalculator.compute(input(netWorth = -5_000, budget = 10_000)).survival.value)
    }

    @Test
    fun `刻度条始终在 0 到 1 之间`() {
        val extreme = ConsumerIndicesCalculator.compute(
            input(expense = 100, small = 100, categories = mapOf("餐饮" to 100), netWorth = 12_000_000, budget = 100),
        )
        for (reading in listOf(extreme.engel, extreme.hedonism, extreme.latte, extreme.survival)) {
            val bar = requireNotNull(reading.bar)
            assertTrue("刻度条越界: $bar", bar in 0.0..1.0)
        }
    }

    @Test
    fun `分类名缺失时按零计入`() {
        // 用户把「餐饮」改名后，恩格尔系数分母仍在但分子为 0，应显示 0% 而不是「—」。
        val result = ConsumerIndicesCalculator.compute(input(categories = mapOf("吃饭" to 10_000)))
        assertEquals("0%", result.engel.text)
        assertEquals("富足", result.engel.label)
    }

    @Test
    fun `没有支出数据时不盖章`() {
        val indices = ConsumerIndicesCalculator.compute(input(expense = 0))
        assertNull(ConsumerIndicesCalculator.verdict(indices))
    }

    @Test
    fun `存款撑不满一个月时印章是余粮告急`() {
        // 净资产 5000，预算 10000 → 0.5 个月，压过其他所有条件。
        val indices = ConsumerIndicesCalculator.compute(
            input(categories = mapOf("餐饮" to 6_000), netWorth = 5_000, budget = 10_000),
        )
        assertEquals("余粮告急", ConsumerIndicesCalculator.verdict(indices)?.seal)
    }

    @Test
    fun `享乐高且存款不足三个月时印章是精致穷`() {
        // 享乐 50%，净资产 20000 / 预算 10000 = 2 个月。
        val indices = ConsumerIndicesCalculator.compute(
            input(categories = mapOf("购物" to 5_000), netWorth = 20_000, budget = 10_000),
        )
        assertEquals("精致穷", ConsumerIndicesCalculator.verdict(indices)?.seal)
    }

    @Test
    fun `小额占比过半时印章是碎钞机`() {
        // 小额 60%，享乐与恩格尔都不高，前面几档都不命中。
        val indices = ConsumerIndicesCalculator.compute(input(small = 6_000))
        assertEquals("碎钞机", ConsumerIndicesCalculator.verdict(indices)?.seal)
    }

    @Test
    fun `该省省该花花优先于享乐派`() {
        // 享乐 45% 且小额只有 10%：命中更具体的那一档，而不是笼统的享乐派。
        val indices = ConsumerIndicesCalculator.compute(
            input(small = 1_000, categories = mapOf("购物" to 4_500)),
        )
        assertEquals("该省省该花花", ConsumerIndicesCalculator.verdict(indices)?.seal)
    }

    @Test
    fun `各项都在常规区间时印章是消费均衡`() {
        val indices = ConsumerIndicesCalculator.compute(
            input(small = 4_000, categories = mapOf("餐饮" to 3_500, "购物" to 2_000)),
        )
        assertEquals("消费均衡", ConsumerIndicesCalculator.verdict(indices)?.seal)
        assertTrue(ConsumerIndicesCalculator.verdict(indices)!!.comment.isNotBlank())
    }
}
