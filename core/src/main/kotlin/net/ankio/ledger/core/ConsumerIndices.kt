package net.ankio.ledger.core

import java.util.Locale

/**
 * 一项消费指数的读数。
 *
 * 四个指数共用同一结构，界面只写一套卡片样式：读第二张时不用重新理解布局。
 */
data class IndexReading(
    /** 原始值：占比类为 0..1，生存月数为月数；不可计算时为 null。 */
    val value: Double?,
    /** 展示文本，不可计算时为「—」。 */
    val text: String,
    /** 两字分档标签，不可计算时为 null。 */
    val label: String?,
    /** 刻度条比例 0..1，不可计算时为 null。 */
    val bar: Double?,
) {
    companion object {
        /** 分母为零或缺少数据时的统一空读数，避免界面出现「0% 贫困」这种误导。 */
        val NONE = IndexReading(null, "—", null, null)
    }
}

/** 一次「消费体检」的完整结果；字段顺序与界面卡片顺序一致。 */
data class ConsumerIndices(
    val engel: IndexReading,
    val hedonism: IndexReading,
    val latte: IndexReading,
    val survival: IndexReading,
)

/**
 * 体检结论：一枚印章加一句点评。
 *
 * 印章由固定优先级链选出，第一个命中的就是结果；同一份账单每次打开看到的都一样，
 * 不做随机轮换，避免用户以为数据变了。
 */
data class ConsumerVerdict(val seal: String, val comment: String)

/**
 * 消费指数计算。
 *
 * 全部是纯函数：不读数据库、不看时区，输入已聚合好的分币金额。
 * 这样统计页离线可用，也能用单测覆盖每一条分档边界。
 */
object ConsumerIndicesCalculator {

    /** 单笔不超过 20 元的支出算作「拿铁因子」。 */
    const val LATTE_MAX_CENTS = 2_000L

    /** 恩格尔系数统计的一级分类。分类改名后这里匹配不到，该项就不再计入。 */
    val ENGEL_CATEGORIES = setOf("餐饮")

    /** 享乐指数统计的一级分类。 */
    val HEDONISM_CATEGORIES = setOf("购物", "休闲娱乐")

    /** 生存月数的刻度满格：12 个月已经算从容。 */
    private const val SURVIVAL_SCALE_MONTHS = 12.0

    /** 分档表按阈值从高到低排列，第一个命中的就是结果。 */
    private data class Tier(val min: Double, val label: String)

    private val ENGEL_TIERS = listOf(
        Tier(0.6, "贫困"),
        Tier(0.5, "温饱"),
        Tier(0.4, "小康"),
        Tier(0.3, "富裕"),
        Tier(0.0, "富足"),
    )

    private val HEDONISM_TIERS = listOf(
        Tier(0.4, "放纵"),
        Tier(0.25, "适中"),
        Tier(0.1, "克制"),
        Tier(0.0, "极简"),
    )

    private val LATTE_TIERS = listOf(
        Tier(0.5, "琐碎"),
        Tier(0.3, "细碎"),
        Tier(0.15, "正常"),
        Tier(0.0, "整洁"),
    )

    private val SURVIVAL_TIERS = listOf(
        Tier(12.0, "从容"),
        Tier(6.0, "充裕"),
        Tier(3.0, "稳妥"),
        Tier(1.0, "偏紧"),
        Tier(0.0, "告急"),
    )

    /** 计算所需的全部输入；都已是统计口径下的金额，不需要再扣退款。 */
    data class Input(
        /** 区间内支出净额合计。 */
        val expenseCents: Long,
        /** 区间内单笔不超过 [LATTE_MAX_CENTS] 的支出合计。 */
        val smallExpenseCents: Long,
        /** 一级分类名 → 支出金额。 */
        val expenseByCategory: Map<String, Long>,
        /** 计入资产的账户余额合计（资产减负债）。 */
        val netWorthCents: Long,
        /** 月预算；null 表示没设。 */
        val monthlyBudgetCents: Long?,
        /** 没设预算时的分母：最近完整月份的月均支出；null 表示无法计算。 */
        val fallbackMonthlyExpenseCents: Long?,
    )

    fun compute(input: Input): ConsumerIndices {
        val denominator = input.monthlyBudgetCents?.takeIf { it > 0 }
            ?: input.fallbackMonthlyExpenseCents?.takeIf { it > 0 }
        return ConsumerIndices(
            engel = share(amountOf(input.expenseByCategory, ENGEL_CATEGORIES), input.expenseCents, ENGEL_TIERS),
            hedonism = share(amountOf(input.expenseByCategory, HEDONISM_CATEGORIES), input.expenseCents, HEDONISM_TIERS),
            latte = share(input.smallExpenseCents, input.expenseCents, LATTE_TIERS),
            survival = survival(input.netWorthCents, denominator),
        )
    }

    /**
     * 体检结论。优先级从"存款告急"到"消费均衡"，第一个命中的就是结果；
     * 没有支出数据时不盖章，避免给空账本下一个结论。
     */
    fun verdict(indices: ConsumerIndices): ConsumerVerdict? {
        val engel = indices.engel.value ?: return null
        val hedonism = indices.hedonism.value ?: 0.0
        val latte = indices.latte.value ?: 0.0
        val months = indices.survival.value

        return when {
            months != null && months < 1 ->
                ConsumerVerdict("余粮告急", "存款撑不满一个月，接下来每笔支出都值得停三秒。")
            hedonism >= 0.4 && months != null && months < 3 ->
                ConsumerVerdict("精致穷", "取悦自己的钱花得痛快，家底却在肉眼可见地变薄。")
            hedonism < 0.1 && latte < 0.15 && engel >= 0.5 ->
                ConsumerVerdict("低欲主义", "几乎没有非必要开销，账单朴素得像一份苦行记录。")
            hedonism >= 0.4 && latte < 0.2 ->
                ConsumerVerdict("该省省该花花", "小钱抠得紧，心头好一笔到位，消费重心很明确。")
            latte >= 0.5 ->
                ConsumerVerdict("碎钞机", "没有大件，全是二十元以下的小额把预算磨成了渣。")
            engel >= 0.6 ->
                ConsumerVerdict("温饱边缘", "开销高度集中在吃饭上，其余项目几乎看不到。")
            hedonism >= 0.4 ->
                ConsumerVerdict("享乐派", "购物与娱乐占了不小比重，日子过得有滋味。")
            hedonism < 0.1 && latte < 0.15 ->
                ConsumerVerdict("极简主义", "物欲压得很低，每笔支出都落在刚需上。")
            months != null && months >= 6 && hedonism < 0.25 ->
                ConsumerVerdict("仓鼠型选手", "进多出少，余粮越囤越厚，抗风险能力不低。")
            months != null && months >= 12 ->
                ConsumerVerdict("储备充裕", "账面粮草足够从容，怎么花都不慌。")
            else ->
                ConsumerVerdict("消费均衡", "各项比例都落在常规区间，没有明显偏科。")
        }
    }

    /** 按一级分类名取金额；未命中返回 0，由占比函数决定是否可计算。 */
    private fun amountOf(byCategory: Map<String, Long>, names: Set<String>): Long =
        names.sumOf { name -> byCategory[name] ?: 0L }

    /** 占比类指数：分母为零时不可计算，界面显示「—」。 */
    private fun share(partCents: Long, totalCents: Long, tiers: List<Tier>): IndexReading {
        if (totalCents <= 0) return IndexReading.NONE
        val value = partCents.toDouble() / totalCents
        return IndexReading(
            value = value,
            text = percent(value),
            label = tierOf(value, tiers),
            bar = value.coerceIn(0.0, 1.0),
        )
    }

    /** 生存月数：账面能覆盖几个月的开销。资产为负或无从估算时不可计算。 */
    private fun survival(netWorthCents: Long, monthlyExpenseCents: Long?): IndexReading {
        if (netWorthCents <= 0 || monthlyExpenseCents == null || monthlyExpenseCents <= 0) return IndexReading.NONE
        val months = netWorthCents.toDouble() / monthlyExpenseCents
        return IndexReading(
            value = months,
            text = String.format(Locale.ROOT, "%.1f 个月", months),
            label = tierOf(months, SURVIVAL_TIERS),
            bar = (months / SURVIVAL_SCALE_MONTHS).coerceIn(0.0, 1.0),
        )
    }

    private fun tierOf(value: Double, tiers: List<Tier>): String =
        (tiers.firstOrNull { value >= it.min } ?: tiers.last()).label

    private fun percent(value: Double): String = String.format(Locale.ROOT, "%.0f%%", value * 100)
}
