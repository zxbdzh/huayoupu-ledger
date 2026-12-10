package net.ankio.ledger.assistant

import android.database.Cursor
import net.ankio.ledger.data.BillTags
import net.ankio.ledger.data.CategoryCatalog
import net.ankio.ledger.data.LedgerReadView
import net.ankio.ledger.data.LedgerStore
import net.ankio.ledger.data.ReimbursementStore
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToLong

/**
 * 助手专用的只读查账服务。普通统计沿用账本口径，预算复用首页月汇总；
 * 本机结果交由出站白名单另行裁剪，筛选条件只通过参数化 SQL 使用。
 */
class AssistantQueryService(
    private val store: LedgerStore,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val monthlyLimit: () -> Long = { 0L },
    private val today: () -> LocalDate = { LocalDate.now(zone) },
) {

    /** 解析后的筛选条件；只在本地流转，不进入任何出站内容。 */
    private data class Filters(
        val from: LocalDate,
        val through: LocalDate,
        val direction: String = "",
        val category: String? = null,
        val merchant: String? = null,
        /** 在商户、分类和备注中做包含匹配；备注只参与本地筛选，不会随结果出站。 */
        val keyword: String? = null,
        val accountUid: String? = null,
        val accountName: String? = null,
        val amountMin: Long? = null,
        val amountMax: Long? = null,
        val tags: List<String> = emptyList(),
        val reimbursement: String = "",
        val reviewOnly: Boolean = false,
        val refund: String = "",
        /** 排除词：在商户、分类或备注中出现即排除。 */
        val exclude: List<String> = emptyList(),
    ) {
        fun labels(): JSONArray = JSONArray().apply {
            put(JSONObject().put("label", "日期").put("value", "$from 至 $through"))
            if (direction.isNotEmpty()) put(JSONObject().put("label", "方向").put("value", if (direction == "INCOME") "收入" else "支出"))
            category?.let { put(JSONObject().put("label", "分类").put("value", it)) }
            merchant?.let { put(JSONObject().put("label", "商户").put("value", it)) }
            keyword?.let { put(JSONObject().put("label", "关键词").put("value", it)) }
            accountName?.let { put(JSONObject().put("label", "账户").put("value", it)) }
            if (amountMin != null || amountMax != null) {
                val text = when {
                    amountMin != null && amountMax != null -> "¥${centsText(amountMin)} - ¥${centsText(amountMax)}"
                    amountMin != null -> "≥ ¥${centsText(amountMin)}"
                    else -> "≤ ¥${centsText(amountMax!!)}"
                }
                put(JSONObject().put("label", "金额").put("value", text))
            }
            if (tags.isNotEmpty()) put(JSONObject().put("label", "标签").put("value", tags.joinToString("、")))
            if (reimbursement.isNotEmpty()) put(JSONObject().put("label", "报销").put("value", if (reimbursement == "required") "需要报销" else "不需要报销"))
            if (exclude.isNotEmpty()) put(JSONObject().put("label", "排除").put("value", exclude.joinToString("、")))
            if (reviewOnly) put(JSONObject().put("label", "范围").put("value", "待确认账单"))
            if (refund.isNotEmpty()) put(JSONObject().put("label", "退款").put("value", if (refund == "any") "仅退款账单" else "排除退款账单"))
        }
    }

    /** 工具与提示共用本机时钟，避免模型用自己的日期缩窄查询。 */
    internal fun currentDate(): LocalDate = today()

    /** 「某月起至今」用同一本机时钟解析；只有省略年份时才回推。 */
    internal fun monthToDate(year: Int?, month: Int): Pair<LocalDate, LocalDate>? {
        if (month !in 1..12 || (year != null && year !in 1800..2100)) return null
        val end = today()
        val candidate = LocalDate.of(year ?: end.year, month, 1)
        val start = if (year == null && candidate > end) candidate.minusYears(1) else candidate
        return if (start.year in 1800..2100 && start <= end) start to end else null
    }

    /** 工具入口；[previous] 用于追问继承，[selection] 用于消歧后继续原查询。 */
    fun execute(tool: String, arguments: JSONObject, previous: JSONObject? = null, selection: JSONObject? = null): JSONObject = try {
        // 待确认记录可能缺金额，其状态只能用明细查询核对，不参与统计。
        val picked = selection?.optJSONObject("filters")
        fun effective(key: String): String? = picked?.takeIf { it.has(key) }?.optString(key)
            ?: arguments.takeIf { it.has(key) }?.optString(key)
            ?: previous?.takeUnless { arguments.optBoolean("reset") }?.optString(key)
        when {
            tool in STATISTICAL_TOOLS && effective("state") == "review" ->
                status("invalid_filter").put("message", "待确认账单请查询明细，暂不支持汇总")
            // 退款账单按原付款日期筛选，普通统计累加实付，不能充当按退款日期统计的退款总额。
            tool in STATISTICAL_TOOLS && effective("refund") == "any" ->
                status("unsupported").put("message", "暂不支持汇总退款金额，可查询退款账单明细。")
            tool in STATISTICAL_TOOLS && !effective("keyword").isNullOrBlank() &&
                selection?.optString("estimate") != ESTIMATE_CHOICES.first() -> estimateOffer(tool, arguments, previous, selection)
            tool == "ledger_summary" -> summary(arguments, previous, selection)
            tool == "ledger_breakdown" -> breakdown(arguments, previous, selection)
            tool == "ledger_compare" -> compare(arguments, previous, selection)
            tool == "ledger_trend" -> trend(arguments, previous, selection)
            tool == "ledger_list" -> list(arguments, previous, selection)
            tool == "ledger_budget" -> budget(arguments, previous)
            // 写入类或未知工具一律拒绝，账本保持只读。
            else -> status("unsupported").put("message", "只能查询账单，不能修改账本")
        }
    } catch (choice: AssistantChoiceException) {
        // 商户/账户有多个匹配：把候选交给页面做澄清卡，不猜一个继续查。
        status("needs_clarification")
            .put("message", choice.message ?: "有多个匹配，请选择")
            .put("field", choice.field).put("term", choice.term)
            .put("candidates", JSONArray(choice.candidates))
    } catch (error: IllegalArgumentException) {
        status("invalid_filter").put("message", error.message ?: "查询条件无效")
    } catch (error: Exception) {
        status("unavailable").put("message", "本地查询暂时不可用")
    }

    /** 先只确认有无可靠字面匹配；金额与证据在用户接受后才计算。 */
    private fun estimateOffer(tool: String, args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        if (records(f, "latest", 1).length() == 0) {
            return noMatch(f).put("message", "没有找到明确匹配的记录，无法据此估算；不能用更宽范围的总额代替。")
        }
        val scope = detailArgs(f)
        val carry = scope.getJSONObject("carry")
        // 确认时重放同一工具及其专属口径；通用筛选使用本机解析后的结果，避免模型原参数覆盖。
        val request = JSONObject(args.toString()).apply {
            listOf("period", "days", "months", "reset", "accountUid").forEach(::remove)
            for (key in carry.keys()) put(key, carry.get(key))
            if (carry.optString("state").isBlank()) remove("state")
        }
        val currentMonth = f.from == today().withDayOfMonth(1) && f.through == today()
        return status("needs_clarification").put("needsConfirmation", true)
            .put("field", "estimate").put("candidates", JSONArray(ESTIMATE_CHOICES))
            .put("estimateTool", tool).put("estimateArgs", request)
            .put("estimateScope", scope)
            .put("estimateBaseScope", if (tool == "ledger_compare") {
                val parsed = filters(args, previous, selection)
                val current = parsed.copy(direction = parsed.direction.ifEmpty { "EXPENSE" })
                val baseArgs = JSONObject(args.toString())
                val base = basePeriod(baseArgs, current)
                detailArgs(current.copy(from = base.first, through = base.second))
            } else JSONObject.NULL)
            .put("message", "${if (currentMonth) "本月" else "${f.from.monthValue}月至${f.through.monthValue}月"}可按明确包含「${f.keyword}」字样的记录估算；未明确标记的账单可能遗漏，不代表全部。要按可识别记录估算吗？")
    }

    /**
     * 只读退款汇总。两种口径分开算，不互相顶替：
     * 「按记录时间」数的是本期新记进来的退款增量（未确认的退款待办不计）；
     * 「按消费时间」数的是本期消费的账单截至现在一共退了多少。
     */
    internal fun refundSummary(args: JSONObject): JSONObject {
        val f = filters(args, null, null)
        val start = startMillis(f.from)
        val end = startMillis(f.through.plusDays(1))
        val db = store.readableDatabase
        fun totals(sql: String): Pair<Long, Int> = db.rawQuery(sql, arrayOf(start.toString(), end.toString())).use { c ->
            if (c.moveToNext()) c.getLong(0) to c.getInt(1) else 0L to 0
        }
        // 退款增量只在 capture_history 里；累计口径的页面报的是新的累计值，
        // 必须先减去同一笔上一次的累计值才是这次新增，否则重复退款会被算两遍。
        val (recordedCents, recordedCount) = totals(
            """SELECT COALESCE(SUM(x.delta),0),COUNT(*) FROM (
                 SELECT h.at AS at,h.record_id AS record_id,
                   CASE WHEN h.refund_mode='single' THEN COALESCE(h.refund_amount,0)
                        ELSE MAX(0,COALESCE(h.refund_amount,0)-COALESCE(h.prev,0)) END AS delta
                 FROM (SELECT record_id,sequence,at,kind,refund_mode,refund_amount,
                              LAG(refund_amount) OVER (PARTITION BY record_id ORDER BY sequence) AS prev
                       FROM capture_history WHERE kind IN ('partial_refund','full_refund')) h
               ) x
               WHERE x.at>=? AND x.at<? AND x.delta>0
                 AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=x.record_id)""",
        )
        // 按原消费时间：records.refund_amount 是当前累计已退，不能当作本期新增。
        val (consumedCents, consumedCount) = totals(
            """SELECT COALESCE(SUM(r.refund_amount),0),COUNT(*) FROM records r
               WHERE COALESCE(r.refund_amount,0)>0 AND r.occurred_at>=? AND r.occurred_at<?
                 AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)""",
        )
        return JSONObject().put("from", f.from.toString()).put("through", f.through.toString())
            .put("recordedCents", recordedCents).put("recordedCount", recordedCount)
            .put("consumedCents", consumedCents).put("consumedCount", consumedCount)
    }

    /**
     * 只读报销待回款：只算已提交申请、且明细有申请金额的部分；
     * 仅标记需报销还没有申请记录的支出单列为「进度未知」，不并进金额。
     */
    internal fun reimbursementOutstanding(): JSONObject = synchronized(store) {
        val db = store.readableDatabase
        val requested = mutableMapOf<String, Long>()
        db.rawQuery("SELECT record_uid,payload FROM reimbursement_expenses", null).use { c ->
            while (c.moveToNext()) {
                val payload = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                requested[c.getString(0)] = payload.optLong("requestedCents", 0L)
            }
        }
        // 草稿单（submittedAt 为 0）不算已提交，避免把还没交上去的钱当成待回款。
        val submitted = mutableSetOf<String>()
        db.rawQuery("SELECT uid,payload FROM reimbursement_claims", null).use { c ->
            while (c.moveToNext()) {
                val payload = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                if (payload.optLong("submittedAt", 0L) > 0) submitted += c.getString(0)
            }
        }
        var claimCents = 0L
        var claimCount = 0
        db.rawQuery("SELECT record_uid,claim_uid FROM reimbursement_items", null).use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) !in submitted) continue
                val amount = requested[c.getString(0)] ?: 0L
                if (amount <= 0L) continue
                claimCents += amount
                claimCount++
            }
        }
        var receivedCents = 0L
        db.rawQuery("SELECT claim_uid,amount FROM reimbursement_repayments", null).use { c ->
            while (c.moveToNext()) if (c.getString(0) in submitted) receivedCents += c.getLong(1)
        }
        val markedOnly = db.rawQuery(
            """SELECT COUNT(*) FROM records r
               WHERE r.state='POSTED' AND r.direction='EXPENSE' AND r.requires_reimbursement=1
                 AND NOT EXISTS(SELECT 1 FROM reimbursement_items i WHERE i.record_uid=r.uid)
                 AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)""",
            null,
        ).use { if (it.moveToNext()) it.getInt(0) else 0 }
        JSONObject().put("claimCents", claimCents).put("claimCount", claimCount)
            .put("receivedCents", receivedCents)
            // 回款可能因历史数据多于申请，展示时不能出现负的待回款。
            .put("outstandingCents", (claimCents - receivedCents).coerceAtLeast(0L))
            .put("markedOnlyCount", markedOnly)
    }

    private fun budget(args: JSONObject, previous: JSONObject?): JSONObject {
        val carry = previous?.takeIf { !args.optBoolean("reset") && it.optString("queryKind") == "budget" }
        val scope = JSONObject(args.toString())
        if (carry != null && PERIOD_KEYS.none(scope::has)) {
            scope.put("from", carry.getString("from")).put("through", carry.getString("through"))
        }
        // 首页只有一项每月沿用的总限额，不能把总限额套到各分类或其他周期。
        val unsupported = "账本目前只支持每月总支出限额，暂不支持这个预算范围"
        if (scope.keys().asSequence().any { it in ARG_KEYS && it !in PERIOD_KEYS && it != "reset" }) {
            return status("unsupported").put("message", unsupported)
        }
        val explicitDates = scope.optString("from").isNotBlank() || scope.optString("through").isNotBlank()
        val period = scope.optString("period", "this_month")
        if (!explicitDates && (scope.has("days") || scope.has("months") || period !in setOf("this_month", "last_month"))) {
            return status("unsupported").put("message", unsupported)
        }
        val (from, through) = resolvePeriod(scope)
        val end = from.with(TemporalAdjusters.lastDayOfMonth())
        val naturalCurrentMonth = !explicitDates && period == "this_month"
        if (from.dayOfMonth != 1 || (through != end && !naturalCurrentMonth)) {
            return status("unsupported").put("message", unsupported)
        }
        val f = Filters(from, end)
        val detail = detailArgs(f).apply { getJSONObject("carry").put("queryKind", "budget") }
        val card = queryJson(f).put("kind", "budget").put("detail", detail)
        val limit = monthlyLimit()
        if (limit > 0) {
            // 选中的整月与首页一致，包括该月已经入账的日期晚于今天的账单。
            val spent = LedgerReadView(store).summary(from.toString().take(7)).getJSONObject("totals").getLong("expense")
            card.put("limit", limit).put("spent", spent).put("remaining", limit - spent)
        }
        return ok(f, card)
    }

    private fun summary(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val metric = args.optString("metric", "both").takeIf { it in setOf("amount", "count", "both") }
            ?: throw IllegalArgumentException("指标只能是金额、笔数或两者")
        val totals = totals(f)
        if (totals.expenseCount + totals.incomeCount == 0) return noMatch(f)
        val card = JSONObject().put("kind", "summary").put("from", f.from.toString()).put("through", f.through.toString())
            .put("filters", f.labels()).put("metric", metric)
            .put("calculatedAt", System.currentTimeMillis())
            .put("totals", JSONObject().put("income", totals.income).put("expense", totals.expense)
                .put("balance", totals.income - totals.expense)
                .put("incomeCount", totals.incomeCount).put("expenseCount", totals.expenseCount))
            .put("detail", detailArgs(f))
        return ok(f, card)
    }

    private fun breakdown(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val groupBy = args.optString("groupBy", "category")
        if (groupBy !in setOf("category", "merchant")) throw IllegalArgumentException("只能按分类或商户分组")
        val limit = args.optInt("limit", 10).also { if (it !in 1..10) throw IllegalArgumentException("分组条数需在 1 到 10 之间") }
        val rows = group(f, groupBy, limit)
        if (rows.length() == 0) return noMatch(f)
        // 方向随卡片下发，前端才能给每一行配对应的分类图标。
        val card = JSONObject().put("kind", "breakdown").put("groupBy", groupBy)
            .put("direction", f.direction)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("filters", f.labels()).put("calculatedAt", System.currentTimeMillis())
            .put("rows", rows).put("detail", detailArgs(f))
        return ok(f, card)
    }

    private fun compare(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        // 普通对比默认也是支出；把默认值写入依据，避免显示金额与打开明细的方向不一致。
        val parsed = filters(args, previous, selection)
        val f = parsed.copy(direction = parsed.direction.ifEmpty { "EXPENSE" })
        val metric = args.optString("metric", "amount")
        if (metric !in setOf("amount", "count")) throw IllegalArgumentException("对比指标只能是金额或笔数")
        val baseline = args.optString("baseline").ifBlank {
            previous?.takeIf { !args.optBoolean("reset") && PERIOD_KEYS.none(args::has) }
                ?.optString("baseline").orEmpty()
        }
        if (baseline == "recent_three_months" &&
            args.optString("baseFrom").isBlank() && args.optString("baseThrough").isBlank()
        ) {
            // 不支持笔数月均时明确告知，避免悄悄改成上月同期。
            if (metric == "count") return status("unsupported")
                .put("message", "前三个月同期月均暂不支持笔数对比，可以改问和上月同期比。")
            val today = today()
            require(!f.reviewOnly && f.from == today.withDayOfMonth(1) && f.through == today) {
                "前三个月同期月均仅适用于本月至今的已入账统计"
            }
            return monthlyReport(f.copy(direction = f.direction.ifEmpty { "EXPENSE" }))
        }
        // 只调整账户等筛选时保留已确认基期；改本期日期或显式基准时再重新解析。
        val baseArgs = JSONObject(args.toString())
        if (!args.optBoolean("reset") && PERIOD_KEYS.none(args::has) && !args.has("baseFrom") && !args.has("baseThrough")) {
            previous?.optString("baseFrom")?.takeIf(String::isNotBlank)?.let { baseArgs.put("baseFrom", it) }
            previous?.optString("baseThrough")?.takeIf(String::isNotBlank)?.let { baseArgs.put("baseThrough", it) }
        }
        val base = basePeriod(baseArgs, f)
        val current = totals(f)
        val baseTotals = totals(f.copy(from = base.first, through = base.second))
        // 基期没有匹配账单时沿用统计页的提示，不编造比例。
        if (baseTotals.expenseCount + baseTotals.incomeCount == 0) {
            return status("no_match").put("message", "对比区间没有可比较的账单")
                .put("query", queryJson(f))
        }
        val key = if (f.direction == "INCOME") "income" else "expense"
        val currentValue = if (metric == "amount") if (key == "income") current.income else current.expense
        else if (key == "income") current.incomeCount.toLong() else current.expenseCount.toLong()
        val baseValue = if (metric == "amount") if (key == "income") baseTotals.income else baseTotals.expense
        else if (key == "income") baseTotals.incomeCount.toLong() else baseTotals.expenseCount.toLong()
        val delta = currentValue - baseValue
        // 仅当基期金额为正且指标为金额时才给百分比；结余、笔数和零基期只给差额。
        // 未指定方向时按支出对比（与上方 key 的默认一致），因此同样允许比例。
        val ratio = if (metric == "amount" && baseValue > 0) delta.toDouble() / baseValue else null
        val trend = when {
            ratio == null -> null
            ratio > 0.005 -> "higher"
            ratio < -0.005 -> "lower"
            else -> "flat"
        }
        // 方向决定「增加是好是坏」，前端据此给差额上色。
        val card = JSONObject().put("kind", "compare").put("metric", metric)
            .put("direction", f.direction)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("baseFrom", base.first.toString()).put("baseThrough", base.second.toString())
            .put("filters", f.labels()).put("calculatedAt", System.currentTimeMillis())
            .put("current", currentValue).put("base", baseValue).put("delta", delta)
            .put("ratio", ratio ?: JSONObject.NULL)
            .put("trend", trend ?: JSONObject.NULL)
            .put("detail", detailArgs(f).apply {
                getJSONObject("carry").put("baseFrom", base.first.toString()).put("baseThrough", base.second.toString())
            })
            .put("baseDetail", detailArgs(f.copy(from = base.first, through = base.second)))
            .put("currentCount", if (key == "income") current.incomeCount else current.expenseCount)
            .put("baseCount", if (key == "income") baseTotals.incomeCount else baseTotals.expenseCount)
        return ok(f, card).also { result ->
            if (trend != null) result.put("trend", trend)
        }
    }

    private fun monthlyReport(f: Filters): JSONObject {
        val current = totals(f)
        val income = f.direction == "INCOME"
        fun amount(totals: Totals) = if (income) totals.income else totals.expense
        val elapsed = ChronoUnit.DAYS.between(f.from, f.through)
        val months = (1L..3L).map { offset ->
            val start = f.from.minusMonths(offset)
            f.copy(from = start, through = minOf(start.plusDays(elapsed), start.plusMonths(1).minusDays(1)))
        }
        // 有入账记录的整月才算有历史；同期或当前筛选没有命中时，金额仍可按零比较。
        val hasHistory = months.all { range ->
            val covered = totals(Filters(range.from, range.from.plusMonths(1).minusDays(1)))
            covered.expenseCount + covered.incomeCount > 0
        }
        val value = amount(current)
        val count = if (income) current.incomeCount else current.expenseCount
        val card = JSONObject().put("kind", "report").put("direction", f.direction)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("current", value).put("count", count).put("filters", f.labels())
            .put("detail", detailArgs(f).apply { getJSONObject("carry").put("baseline", "recent_three_months") })
            .put("calculatedAt", System.currentTimeMillis())
        card.put("basePeriods", JSONArray().apply {
            months.forEach { range ->
                val t = totals(range)
                put(JSONObject().put("from", range.from.toString()).put("through", range.through.toString())
                    .put("amount", amount(t)).put("count", if (income) t.incomeCount else t.expenseCount)
                    .put("detail", detailArgs(range)))
            }
        })
        val rows = JSONArray()
        if (hasHistory) {
            val previous = months.map { amount(totals(it)) }
            val baseTotal = previous.sum()
            val base = (baseTotal / 3.0).roundToLong()
            val delta = (value - baseTotal / 3.0).roundToLong()
            card.put("base", base).put("delta", delta).put("previousDelta", value - previous.first())
            // 比例基于未取整的月均；不足一分的真实差值也不应被显示成持平。
            val ratio = if (baseTotal > 0) (value - baseTotal / 3.0) / (baseTotal / 3.0) else null
            card.put("ratio", ratio ?: JSONObject.NULL)
            // 与对比卡同一阈值；差额取整为 0 时前端仍能按趋势给出涨跌。
            card.put("trend", when {
                ratio == null -> JSONObject.NULL
                ratio > 0.005 -> "higher"
                ratio < -0.005 -> "lower"
                else -> "flat"
            })
            // 每期取完整分类，再按变化量截取前三；按各期金额提前截断会漏掉新增长项。
            val historical = mutableMapOf<String, Long>()
            for (range in months) {
                val groups = group(range, "category")
                for (i in 0 until groups.length()) {
                    val item = groups.getJSONObject(i)
                    val name = item.getString("name")
                    historical[name] = historical.getOrDefault(name, 0L) + item.getLong("amount")
                }
            }
            val groups = group(f, "category")
            (0 until groups.length()).map { groups.getJSONObject(it) }.mapNotNull { item ->
                val name = item.getString("name")
                val change = (item.getLong("amount") - historical.getOrDefault(name, 0L) / 3.0).roundToLong()
                item.put("delta", change).takeIf { change > 0 }
            }.sortedWith(compareByDescending<JSONObject> { it.getLong("delta") }.thenBy { it.getString("name") })
                .take(3).forEach { rows.put(it) }
        }
        return ok(f, card.put("rows", rows))
    }

    /** 按周或按月输出时间序列；缺数据的桶补 0，走势才连续。 */
    private fun trend(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val groupBy = args.optString("groupBy", "month")
        if (groupBy !in setOf("week", "month")) throw IllegalArgumentException("趋势只能按周或按月分组")
        val byBucket = bucketTotals(f, groupBy)
        if (byBucket.isEmpty() && groupBy != "month") return noMatch(f)
        val series = JSONArray()
        for ((start, end) in buckets(f.from, f.through, groupBy)) {
            val totals = byBucket[bucketKey(start, groupBy)]
            // 自然月用于分组，核对单月账单时必须沿用实际起止日及原筛选。
            val actualFrom = if (groupBy == "month") maxOf(start, f.from) else start
            val actualThrough = if (groupBy == "month") minOf(end, f.through) else end
            series.put(JSONObject()
                .put("label", bucketLabel(start, end, groupBy))
                .put("from", actualFrom.toString()).put("through", actualThrough.toString())
                .put("income", totals?.income ?: 0L).put("expense", totals?.expense ?: 0L)
                .put("incomeCount", totals?.incomeCount ?: 0).put("expenseCount", totals?.expenseCount ?: 0)
                .apply {
                    if (groupBy == "month" && f.direction.isNotEmpty()) {
                        put("detail", detailArgs(f.copy(from = actualFrom, through = actualThrough)))
                    }
                })
        }
        val card = JSONObject().put("kind", "trend").put("groupBy", groupBy)
            .put("direction", f.direction)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("filters", f.labels()).put("calculatedAt", System.currentTimeMillis())
            .put("series", series).put("detail", detailArgs(f))
        return ok(f, card)
    }

    private data class BucketTotals(
        var income: Long = 0L,
        var expense: Long = 0L,
        var incomeCount: Int = 0,
        var expenseCount: Int = 0,
    )

    /** 先按账单发生时间取数，再按本地时区归入周/月桶，避免 SQL 时区差异。 */
    private fun bucketTotals(f: Filters, by: String): Map<String, BucketTotals> {
        val amount = ReimbursementStore.statisticalAmountSql()
        val (condition, args) = where(f)
        val result = mutableMapOf<String, BucketTotals>()
        store.readableDatabase.rawQuery(
            "SELECT r.occurred_at,r.direction,COALESCE(SUM($amount),0),COUNT(*) FROM records r " +
                "WHERE $condition GROUP BY r.occurred_at,r.direction",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val date = java.time.Instant.ofEpochMilli(c.getLong(0)).atZone(zone).toLocalDate()
                val totals = result.getOrPut(bucketKey(date, by)) { BucketTotals() }
                if (c.getString(1) == "INCOME") {
                    totals.income += c.getLong(2); totals.incomeCount += c.getInt(3)
                } else {
                    totals.expense += c.getLong(2); totals.expenseCount += c.getInt(3)
                }
            }
        }
        return result
    }

    private fun buckets(from: LocalDate, through: LocalDate, by: String): List<Pair<LocalDate, LocalDate>> {
        val out = mutableListOf<Pair<LocalDate, LocalDate>>()
        var start = if (by == "month") from.withDayOfMonth(1)
        else from.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        while (!start.isAfter(through)) {
            val end = if (by == "month") start.with(TemporalAdjusters.lastDayOfMonth()) else start.plusDays(6)
            out += start to end
            if (out.size > MAX_TREND_BUCKETS) throw IllegalArgumentException("区间太长，请缩短范围或改用按月分组")
            start = if (by == "month") start.plusMonths(1) else start.plusWeeks(1)
        }
        return out
    }

    private fun bucketKey(date: LocalDate, by: String): String =
        if (by == "month") "%04d-%02d".format(date.year, date.monthValue)
        else date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString()

    private fun bucketLabel(start: LocalDate, end: LocalDate, by: String): String =
        if (by == "month") "${start.year}年${start.monthValue}月"
        else "${start.monthValue}/${start.dayOfMonth}-${end.monthValue}/${end.dayOfMonth}"

    private fun list(args: JSONObject, previous: JSONObject?, selection: JSONObject?): JSONObject {
        val f = filters(args, previous, selection)
        val sort = args.optString("sort", "latest")
        if (sort !in setOf("latest", "amount")) throw IllegalArgumentException("排序只能是最近或金额")
        val limit = args.optInt("limit", 20).also { if (it !in 1..20) throw IllegalArgumentException("条数需在 1 到 20 之间") }
        val rows = records(f, sort, limit)
        if (rows.length() == 0) return noMatch(f)
        val card = JSONObject().put("kind", "list").put("sort", sort)
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("filters", f.labels()).put("calculatedAt", System.currentTimeMillis())
            .put("rows", rows).put("detail", detailArgs(f))
        if (!f.reviewOnly) card.put("count", rows.length())
        // 专项明细最多展示 20 条，但待确认笔数不受展示上限影响。
        if (f.reviewOnly || f.refund == "any" || f.reimbursement == "required") {
            val (condition, params) = where(f)
            store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records r WHERE $condition", params.toTypedArray()).use { cursor ->
                if (cursor.moveToFirst()) card.put("matchedCount", cursor.getLong(0))
            }
        }
        return ok(f, card)
    }

    // ---- 条件解析 ----

    /** 失败结果没有卡片，复用本机筛选解析重建范围；只有原问明确的条件可以替换无效值。 */
    internal fun recoveryScope(
        args: JSONObject,
        previous: JSONObject?,
        selection: JSONObject?,
        originalRange: Pair<LocalDate, LocalDate>?,
        originalCategory: String?,
        question: String,
    ): JSONObject? = try {
        detailArgs(filters(args, previous, selection, originalRange, originalCategory, question))
    } catch (error: IllegalArgumentException) {
        // 只移除这次未命中的显式分类；不得把「工资账户」等原问片段重新猜成分类。
        val category = args.optString("category").trim()
        if (category.isEmpty() || !error.message.orEmpty().startsWith("没有找到分类「$category」")) null
        else runCatching {
            JSONObject(args.toString()).also { it.remove("category") }
                .let { detailArgs(filters(it, previous, selection, originalRange)) }
                .put("unresolvedCategory", category)
        }.getOrNull()
    } catch (_: AssistantChoiceException) {
        null
    }

    private fun filters(
        args: JSONObject,
        previous: JSONObject?,
        selection: JSONObject?,
        originalRange: Pair<LocalDate, LocalDate>? = null,
        originalCategory: String? = null,
        question: String = "",
    ): Filters {
        // 追问沿用上一轮条件；只有模型明确说换话题（reset）才清空。
        // 早期实现用「日期不同=新话题」判断，导致「那上个月呢」丢掉餐饮等条件。
        val reset = args.optBoolean("reset", false)
        val merged = if (previous != null && !reset) JSONObject(previous.toString()) else JSONObject()
        // 本轮显式给了周期就以本轮为准，否则上一轮的日期区间会把新周期盖掉。
        // days/months 也算显式周期，换说法时必须一起清掉，否则旧区间优先级更高。
        if (args.has("from") || args.has("through") || args.has("period") || args.has("days") || args.has("months")) {
            merged.remove("from"); merged.remove("through"); merged.remove("period")
            merged.remove("days"); merged.remove("months")
        }
        // 本轮显式参数先落，再由澄清选择覆盖，保证用户点选的候选优先于模型的模糊词。
        for (key in args.keys()) {
            if (key in ARG_KEYS) merged.put(key, args.get(key))
        }
        selection?.optJSONObject("filters")?.let { picked -> pickInto(merged, picked) }
        val range = try {
            resolvePeriod(merged)
        } catch (error: IllegalArgumentException) {
            originalRange ?: throw error
        }
        val direction = when (merged.optString("direction").lowercase()) {
            "", "both" -> ""
            "expense" -> "EXPENSE"
            "income" -> "INCOME"
            else -> throw IllegalArgumentException("收支方向只能是收入或支出")
        }
        val category = merged.optString("category").trim().ifEmpty { originalCategory.orEmpty() }.takeIf { it.isNotEmpty() }?.let { term ->
            try {
                resolveCategory(term, direction)
            } catch (error: IllegalArgumentException) {
                // 用户没说过的错误分类可以纠正；用户原词不能被擅自替换成父分类。
                val named = originalCategory?.takeUnless { term in question } ?: throw error
                resolveCategory(named, direction)
            }
        }
        val reviewOnly = merged.optString("state") == "review"
        val merchant = merged.optString("merchant").trim().takeIf { it.isNotEmpty() }?.let { resolveMerchant(it, reviewOnly) }
        val keyword = merged.optString("keyword").trim().takeIf { it.isNotEmpty() }
            ?.also { if (it.length > 50) throw IllegalArgumentException("关键词过长") }
        val account = merged.optString("account").trim().takeIf { it.isNotEmpty() }?.let { resolveAccount(it) }
        val min = merged.opt("amountMin")?.takeIf { it != JSONObject.NULL }?.let { money(it) }
        val max = merged.opt("amountMax")?.takeIf { it != JSONObject.NULL }?.let { money(it) }
        if (min != null && max != null && min > max) throw IllegalArgumentException("金额下限不能大于上限")
        val tags = merged.optJSONArray("tags")?.let { array ->
            (0 until array.length()).map { array.optString(it).trim() }.filter { it.isNotEmpty() }
                .also { if (it.isNotEmpty()) BillTags.validate(it) }
        }.orEmpty()
        val reimbursement = merged.optString("reimbursement").takeIf { it in setOf("required", "notRequired") } ?: ""
        val refund = merged.optString("refund")
        require(refund in setOf("", "any", "exclude")) { "退款筛选条件无效" }
        // 模型偶尔把单元素数组写成字符串，这里两种形态都接受。
        val exclude = run {
            val raw = merged.opt("exclude")
            val list = when (raw) {
                is JSONArray -> (0 until raw.length()).map { raw.optString(it).trim() }
                is String -> listOf(raw.trim())
                else -> emptyList()
            }.filter { it.isNotEmpty() }
            if (list.size > 5) throw IllegalArgumentException("最多排除 5 个词")
            list.firstOrNull { it.length > 20 }?.let { throw IllegalArgumentException("排除词过长") }
            list
        }
        return Filters(
            from = range.first, through = range.second, direction = direction,
            category = category, merchant = merchant, keyword = keyword,
            accountUid = account?.first, accountName = account?.second,
            amountMin = min, amountMax = max, tags = tags,
            reimbursement = reimbursement, reviewOnly = reviewOnly, refund = refund, exclude = exclude,
        )
    }

    /** 消歧选择直接覆盖同名字段。 */
    private fun pickInto(target: JSONObject, picked: JSONObject) {
        for (key in picked.keys()) target.put(key, picked.get(key))
    }

    internal fun resolvePeriod(args: JSONObject): Pair<LocalDate, LocalDate> {
        val from = args.optString("from").trim()
        val through = args.optString("through").trim()
        if (from.isNotEmpty() || through.isNotEmpty()) {
            val start = parseDate(from)
            var end = parseDate(through)
            if (start == null || end == null) throw IllegalArgumentException("日期格式需为 yyyy-MM-dd（也可省略年份为 MM-dd）")
            // 「12月20日到1月5日」这类跨年区间，结束日补一年。
            if (start > end && MONTH_DAY.matches(through)) end = end.plusYears(1)
            if (start > end) throw IllegalArgumentException("开始日期不能晚于结束日期")
            return start to end
        }
        val today = today()
        // 模型不知道今天是几号，「最近 7 天」「近半年」用数字表达，晚上再落到具体日期。
        val days = args.optInt("days", 0)
        if (days != 0) {
            if (days !in 1..366) throw IllegalArgumentException("最近天数需在 1 到 366 之间")
            return today.minusDays(days - 1L) to today
        }
        val months = args.optInt("months", 0)
        if (months != 0) {
            if (months !in 1..36) throw IllegalArgumentException("最近月数需在 1 到 36 之间")
            return today.minusMonths(months - 1L).withDayOfMonth(1) to today
        }
        return when (args.optString("period", "this_month")) {
            "today" -> today to today
            "yesterday" -> today.minusDays(1) to today.minusDays(1)
            "this_week" -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) to today
            "last_week" -> today.minusWeeks(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).let { it to it.plusDays(6) }
            "this_month" -> today.withDayOfMonth(1) to today
            "last_month" -> today.minusMonths(1).withDayOfMonth(1).let { it to it.with(TemporalAdjusters.lastDayOfMonth()) }
            "this_quarter" -> quarterStart(today) to today
            "last_quarter" -> quarterStart(today).minusMonths(3) to quarterStart(today).minusDays(1)
            "this_year" -> today.withDayOfYear(1) to today
            "last_year" -> today.minusYears(1).withDayOfYear(1).let { it to it.with(TemporalAdjusters.lastDayOfYear()) }
            else -> throw IllegalArgumentException("不支持的统计周期")
        }
    }

    private fun quarterStart(date: LocalDate): LocalDate =
        LocalDate.of(date.year, ((date.monthValue - 1) / 3) * 3 + 1, 1)

    /** 从「月初至今」「本周至今」等日期形状还原自然周期，供没有显式 period 的追问使用。 */
    private fun inheritedNaturalPeriod(f: Filters, today: LocalDate): String = when {
        f.from == today.withDayOfMonth(1) && f.through == today -> "this_month"
        f.from == today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) && f.through == today -> "this_week"
        f.from == quarterStart(today) && f.through == today -> "this_quarter"
        f.from == today.withDayOfYear(1) && f.through == today -> "this_year"
        else -> ""
    }

    /** 对比基期：进行中的周期取等长前段，已结束的自然周期取完整上一周期。 */
    private fun basePeriod(args: JSONObject, f: Filters): Pair<LocalDate, LocalDate> {
        val baseFrom = args.optString("baseFrom").trim()
        val baseThrough = args.optString("baseThrough").trim()
        if (baseFrom.isNotEmpty() || baseThrough.isNotEmpty()) {
            val start = parseDate(baseFrom) ?: throw IllegalArgumentException("对比起始日期格式需为 yyyy-MM-dd")
            val end = parseDate(baseThrough) ?: throw IllegalArgumentException("对比结束日期格式需为 yyyy-MM-dd")
            if (start > end) throw IllegalArgumentException("对比开始日期不能晚于结束日期")
            return start to end
        }
        val today = today()
        val natural = when {
            args.has("from") || args.has("through") || args.optInt("days") != 0 || args.optInt("months") != 0 -> ""
            args.has("period") -> args.optString("period")
            // 追问只继承日期时，按日期形状还原自然周期；否则「和上个月比」会取紧邻的 5 天。
            else -> inheritedNaturalPeriod(f, today)
        }
        val elapsed = ChronoUnit.DAYS.between(f.from, f.through)
        // 截止日期包含当天，上期天数较少时必须截在上期末，避免把本期账单也算进去。
        return when (natural) {
            "this_month" -> f.from.minusMonths(1).let { it to minOf(it.plusDays(elapsed), f.from.minusDays(1)) }
            "last_month" -> f.from.minusMonths(1).let { it to f.from.minusDays(1) }
            "this_week" -> f.from.minusWeeks(1).let { it to it.plusDays(elapsed) }
            "last_week" -> f.from.minusWeeks(1).let { it to f.from.minusDays(1) }
            "this_quarter" -> f.from.minusMonths(3).let { it to minOf(it.plusDays(elapsed), f.from.minusDays(1)) }
            "last_quarter" -> f.from.minusMonths(3).let { it to f.from.minusDays(1) }
            "this_year" -> f.from.minusYears(1).let { it to minOf(it.plusDays(elapsed), f.from.minusDays(1)) }
            "last_year" -> f.from.minusYears(1).let { it to f.from.minusDays(1) }
            // 自定义周期默认对比紧邻的前一段等长区间。
            else -> {
                val days = ChronoUnit.DAYS.between(f.from, f.through)
                val end = f.from.minusDays(1)
                end.minusDays(days) to end
            }
        }.also { if (it.second >= today.plusYears(1)) throw IllegalArgumentException("对比区间超出范围") }
    }

    private fun resolveCategory(name: String, direction: String): String {
        val directions = if (direction.isEmpty()) listOf("EXPENSE", "INCOME") else listOf(direction)
        val known = HashSet<String>()
        for (d in directions) {
            val dir = net.ankio.ledger.core.Direction.valueOf(d)
            known += CategoryCatalog.builtInNames(dir)
            known += CategoryCatalog.topLevelNames(dir)
        }
        // 自定义子类与账单一样按完整路径匹配；裸名称只在下方唯一命中时解析。
        store.customCategories().filter { it.direction.name in directions }.forEach {
            known += if (it.parent == null) it.name else "${it.parent}/${it.name}"
        }
        // 改名后的显示名同样可作为查询词，匹配回原路径。
        store.categoryRenames().forEach { known += it.name }
        val matched = known.firstOrNull { it == name }
            ?: known.filter { it.substringAfterLast('/') == name }.singleOrNull()
            // 未命中时把内置一级分类回给模型，它才能换成真实存在的条件重试；
            // 只列固定内置名，不带自定义分类或账本记录。
            ?: throw IllegalArgumentException(
                "没有找到分类「$name」；可用一级分类：" +
                    directions.flatMap { CategoryCatalog.topLevelNames(net.ankio.ledger.core.Direction.valueOf(it)) }
                        .distinct().joinToString("、"),
            )
        return matched
    }

    private fun resolveMerchant(term: String, reviewOnly: Boolean): String {
        val all = mutableListOf<String>()
        // 待确认账单里的新商户也要能按名称定位，暂删记录不参与消歧。
        store.readableDatabase.rawQuery(
            "SELECT DISTINCT r.merchant FROM records r WHERE r.merchant<>'' AND r.state=? " +
                "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id) " +
                "AND (r.merchant=? OR instr(r.merchant,?)>0) ORDER BY (r.merchant=?) DESC, r.merchant LIMIT 9",
            arrayOf(if (reviewOnly) "REVIEW" else "POSTED", term, term, term),
        ).use { c ->
            while (c.moveToNext()) all += c.getString(0)
        }
        all.firstOrNull { it == term }?.let { return it }
        val hits = all.filter { it.contains(term) }
        return when (hits.size) {
            1 -> hits.first()
            0 -> throw IllegalArgumentException("没有找到商户「$term」")
            else -> throw AssistantChoiceException("merchant", term, hits.take(8))
        }
    }

    /** 返回 (uid, 显示名)：本地筛选用 uid，卡片回显用名字。 */
    private fun resolveAccount(term: String): Pair<String, String> {
        val accounts = store.accounts()
        accounts.firstOrNull { it.name == term }?.let { return it.uid to it.name }
        val hits = accounts.filter { it.name.contains(term) }
        return when (hits.size) {
            1 -> hits.first().uid to hits.first().name
            0 -> throw IllegalArgumentException("没有找到账户「$term」")
            else -> throw AssistantChoiceException("account", term, hits.map { it.name }.take(8))
        }
    }

    // ---- 统计查询（与统计页同一口径） ----

    private data class Totals(val income: Long, val expense: Long, val incomeCount: Int, val expenseCount: Int)

    private fun where(f: Filters): Pair<String, List<String>> {
        val amount = if (f.reviewOnly) "r.amount" else ReimbursementStore.statisticalAmountSql()
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (f.reviewOnly) {
            // 待确认账单使用原始金额，缺金额的记录不命中金额区间。
            clauses += "r.state='REVIEW'"
            clauses += "NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)"
        } else {
            clauses += "r.state='POSTED' AND (r.direction='EXPENSE' OR (r.direction='INCOME' AND $amount>0))"
            clauses += "NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)"
        }
        // 与报销页一致：只有已入账的支出能进入报销清单，即使其他记录也带有该标志。
        when (f.reimbursement) {
            "required" -> clauses += "r.state='POSTED' AND r.direction='EXPENSE' AND r.requires_reimbursement=1"
            "notRequired" -> clauses += "r.requires_reimbursement=0"
        }
        when (f.refund) {
            "any" -> clauses += "r.refund_provider IS NOT NULL"
            "exclude" -> clauses += "r.refund_provider IS NULL"
        }
        clauses += "r.occurred_at>=? AND r.occurred_at<?"
        args += startMillis(f.from).toString()
        args += startMillis(f.through.plusDays(1)).toString()
        if (f.direction.isNotEmpty()) {
            clauses += if (f.direction == "EXPENSE") "(r.direction=? OR r.direction IS NULL)" else "r.direction=?"
            args += f.direction
        }
        f.category?.let {
            clauses += CategoryCatalog.matchesSql("r.category")
            args += it; args += it; args += it
        }
        f.merchant?.let { clauses += "r.merchant=?"; args += it }
        f.keyword?.let {
            // 备注只在这里参与匹配，查询结果里的 note 会在出站前裁掉。
            clauses += "(r.merchant LIKE ? ESCAPE '\\' OR r.category LIKE ? ESCAPE '\\' OR r.note LIKE ? ESCAPE '\\')"
            val like = "%${likeEscape(it)}%"
            args += like; args += like; args += like
        }
        f.accountUid?.let { clauses += "r.account_uid=?"; args += it }
        f.amountMin?.let { clauses += "$amount>=CAST(? AS INTEGER)"; args += it.toString() }
        f.amountMax?.let { clauses += "$amount<=CAST(? AS INTEGER)"; args += it.toString() }
        if (f.tags.isNotEmpty()) {
            for (tag in f.tags) { clauses += "instr(r.tags,?)>0"; args += BillTags.toStorage(listOf(tag)) }
        }
        // 排除词同时匹配商户、分类和备注；分类用包含匹配，一级分类能连带排除子类。
        for (term in f.exclude) {
            clauses += "(COALESCE(r.merchant,'') NOT LIKE ? ESCAPE '\\' AND COALESCE(r.category,'') NOT LIKE ? ESCAPE '\\' AND COALESCE(r.note,'') NOT LIKE ? ESCAPE '\\')"
            val like = "%${likeEscape(term)}%"
            args += like; args += like; args += like
        }
        return clauses.joinToString(" AND ") to args
    }

    private fun totals(f: Filters): Totals {
        val amount = ReimbursementStore.statisticalAmountSql()
        val (condition, args) = where(f)
        var income = 0L; var expense = 0L; var incomeCount = 0; var expenseCount = 0
        store.readableDatabase.rawQuery(
            "SELECT r.direction,COALESCE(SUM($amount),0),COUNT(*) FROM records r WHERE $condition GROUP BY 1",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                if (c.getString(0) == "INCOME") { income = c.getLong(1); incomeCount = c.getInt(2) }
                else { expense = c.getLong(1); expenseCount = c.getInt(2) }
            }
        }
        return Totals(income, expense, incomeCount, expenseCount)
    }

    private fun group(f: Filters, by: String, limit: Int? = null): JSONArray {
        val amount = ReimbursementStore.statisticalAmountSql()
        val (condition, args) = where(f)
        val column = if (by == "merchant") "r.merchant" else CATEGORY_GROUP
        val limitSql = if (limit == null) "" else " LIMIT $limit"
        val rows = JSONArray()
        store.readableDatabase.rawQuery(
            "SELECT $column,COALESCE(SUM($amount),0),COUNT(*) FROM records r WHERE $condition GROUP BY 1 ORDER BY 2 DESC,1$limitSql",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) rows.put(JSONObject().put("name", c.getString(0)).put("amount", c.getLong(1)).put("count", c.getInt(2)))
        }
        return rows
    }

    /** 同一商户至少在三个不同日期有实际支出，才值得询问是否记作习惯。 */
    internal fun frequentMerchant(candidates: List<String>, detail: JSONObject): String? {
        if (candidates.isEmpty()) return null
        // 复用本轮最终条件，包括精确账户 ID；近30天只额外收窄，不扩大本轮范围。
        fun text(key: String) = detail.optString(key).takeIf { !detail.isNull(key) && it.isNotEmpty() }
        fun words(key: String) = detail.getJSONArray(key).let { array ->
            (0 until array.length()).map { array.getString(it) }
        }
        val through = minOf(LocalDate.parse(detail.getString("through")), today())
        val from = maxOf(LocalDate.parse(detail.getString("from")), today().minusDays(29))
        if (from > through || detail.optString("direction") == "INCOME" || detail.optString("state") == "review") return null
        val f = Filters(from, through, direction = "EXPENSE",
            category = text("category"), merchant = text("merchant"), keyword = text("keyword"),
            accountUid = text("accountUid"), amountMin = text("amountMin")?.let(::money),
            amountMax = text("amountMax")?.let(::money), tags = words("tags"),
            reimbursement = detail.getString("reimbursement"), refund = text("refund").orEmpty(), exclude = words("exclude"))
        val (condition, args) = where(f)
        val day = "strftime('%Y-%m-%d',r.occurred_at/1000,'unixepoch','localtime')"
        val placeholders = candidates.joinToString(",") { "?" }
        val amount = ReimbursementStore.statisticalAmountSql()
        return store.readableDatabase.rawQuery(
            "SELECT r.merchant FROM records r WHERE $condition AND $amount>0 AND r.merchant IN ($placeholders) " +
                "GROUP BY r.merchant HAVING COUNT(DISTINCT $day)>=3 ORDER BY COUNT(DISTINCT $day) DESC,r.merchant LIMIT 1",
            (args + candidates).toTypedArray(),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    /** 报告明细与合计共用筛选；点分类只收窄范围，不替换原查询的二级分类。 */
    fun reportRecords(detail: JSONObject, category: String?, beforeAt: Long, beforeId: Long): JSONObject {
        require((beforeAt == 0L && beforeId == 0L) || beforeId > 0)
        val carry = detail.getJSONObject("carry")
        val (from, through) = resolvePeriod(carry)
        val direction = detail.getString("direction")
        require(direction in setOf("EXPENSE", "INCOME"))
        // 使用卡片保存的精确商户和账户 ID，改名后也不会重新做模糊匹配。
        fun text(key: String) = detail.optString(key).takeIf { !detail.isNull(key) && it.isNotEmpty() }
        fun words(key: String) = detail.getJSONArray(key).let { array ->
            (0 until array.length()).map { array.getString(it) }
        }
        val f = Filters(from, through, direction,
            category = text("category"), merchant = text("merchant"), keyword = text("keyword"),
            accountUid = text("accountUid"), amountMin = text("amountMin")?.let(::money),
            amountMax = text("amountMax")?.let(::money), tags = words("tags"),
            reimbursement = detail.getString("reimbursement"), refund = text("refund").orEmpty(), exclude = words("exclude"))
        val limit = 50
        val (condition, filterArgs) = where(f)
        val groupCondition = if (category == null) "" else " AND $CATEGORY_GROUP=?"
        val totalArgs = filterArgs.toMutableList().apply { if (category != null) add(category) }
        var income = 0L; var expense = 0L; var incomeCount = 0; var expenseCount = 0
        val statisticalAmount = ReimbursementStore.statisticalAmountSql()
        store.readableDatabase.rawQuery(
            "SELECT r.direction,COALESCE(SUM($statisticalAmount),0),COUNT(*) FROM records r " +
                "WHERE $condition$groupCondition GROUP BY r.direction", totalArgs.toTypedArray(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(0) == "INCOME") {
                    income = cursor.getLong(1); incomeCount = cursor.getInt(2)
                } else {
                    expense = cursor.getLong(1); expenseCount = cursor.getInt(2)
                }
            }
        }
        val rows = records(f, "latest", limit + 1, category, beforeAt, beforeId)
        val more = rows.length() > limit
        if (more) rows.remove(limit)
        // 明细弹层复用统计页的记录字段，金额沿用报告的统计口径。
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            row.put("statisticalAmountCents", row.remove("amount"))
            row.remove("note")
        }
        val last = rows.optJSONObject(rows.length() - 1)
        val total = if (direction == "INCOME") income to incomeCount else expense to expenseCount
        return JSONObject().put("ok", true).put("records", rows).put("hasMore", more)
            .put("amount", total.first).put("count", total.second)
            .put("nextCursor", if (more && last != null) JSONObject()
                .put("occurredAt", last.getLong("occurredAt")).put("id", last.getLong("id")) else JSONObject.NULL)
    }

    private fun records(f: Filters, sort: String, limit: Int, group: String? = null, beforeAt: Long = 0, beforeId: Long = 0): JSONArray {
        val amount = ReimbursementStore.statisticalAmountSql()
        val (condition, filters) = where(f)
        val args = filters.toMutableList()
        val extra = buildString {
            if (group != null) { append(" AND $CATEGORY_GROUP=?"); args += group }
            if (beforeId != 0L) {
                append(" AND (r.occurred_at<? OR (r.occurred_at=? AND r.id<?))")
                args += listOf(beforeAt.toString(), beforeAt.toString(), beforeId.toString())
            }
        }
        val order = if (sort == "amount") "displayed_amount DESC,r.occurred_at DESC,r.id DESC" else "r.occurred_at DESC,r.id DESC"
        val rows = JSONArray()
        val displayedAmount = if (f.reviewOnly) "r.amount" else amount
        store.readableDatabase.rawQuery(
            "SELECT ${recordColumns(displayedAmount)} FROM records r " +
                "WHERE $condition$extra ORDER BY $order LIMIT $limit",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) rows.put(recordRow(c, f.reviewOnly))
        }
        return rows
    }

    /**
     * 卡片行点选后的只读核对入口：账单 UID 与 ID 必须同时对上。
     * 已删除或标识不符时返回 null —— 调用方只能说明现状，不能改用同一行号另指一笔。
     */
    fun recordByRef(uid: String, id: Long): JSONObject? {
        if (id <= 0L || uid.isBlank()) return null
        // 待确认账单用原始金额，已入账的用统计口径，与明细列表完全一致。
        val amount = "CASE WHEN r.state='REVIEW' THEN r.amount ELSE ${ReimbursementStore.statisticalAmountSql()} END"
        return store.readableDatabase.rawQuery(
            "SELECT ${recordColumns(amount)} FROM records r WHERE r.id=? AND r.uid=? " +
                "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)",
            arrayOf(id.toString(), uid),
        ).use { c -> if (c.moveToNext()) recordRow(c, reviewOnly = c.getString(8) == "REVIEW") else null }
    }

    /** 明细行的列顺序；UID 与 ID 一起取，卡片快照和只读核对才指向同一条记录。 */
    private fun recordColumns(amount: String) = "r.id,r.uid,r.merchant,r.category,r.note,$amount AS displayed_amount," +
        "r.direction,r.occurred_at,r.state,r.refund_amount,r.refund_original,r.refund_mode,r.reason"

    /** 列表行与点选核对共用同一投影，字段含义不会在两处漂移。 */
    private fun recordRow(c: Cursor, reviewOnly: Boolean): JSONObject = JSONObject()
        .put("id", c.getLong(0)).put("uid", c.getString(1))
        .put("merchant", c.getString(2)).put("category", c.getString(3)).put("note", c.getString(4))
        // 首页用未知金额表示尚待核实，不能被统计用的 COALESCE 改成零元。
        .put("amount", if (c.isNull(5)) JSONObject.NULL else c.getLong(5))
        .put("direction", c.getString(6)).put("occurredAt", c.getLong(7)).put("state", c.getString(8))
        .apply {
            if (!c.isNull(9)) put("refunded", c.getLong(9))
            if (!c.isNull(10)) put("originalAmount", c.getLong(10))
            if (reviewOnly) {
                put("refundMode", c.getString(11))
                put("reason", c.getString(12))
            }
        }

    private fun detailArgs(f: Filters): JSONObject = JSONObject()
        .put("from", f.from.toString()).put("through", f.through.toString())
        .put("direction", f.direction).put("category", f.category ?: JSONObject.NULL)
        .put("merchant", f.merchant ?: JSONObject.NULL).put("keyword", f.keyword ?: JSONObject.NULL)
        .put("accountUid", f.accountUid ?: JSONObject.NULL)
        .put("amountMin", f.amountMin ?: JSONObject.NULL).put("amountMax", f.amountMax ?: JSONObject.NULL)
        .put("tags", JSONArray(f.tags)).put("reimbursement", f.reimbursement).put("refund", f.refund)
        .put("exclude", JSONArray(f.exclude))
        .put("state", if (f.reviewOnly) "review" else "posted")
        // 下一轮追问的继承源：只含用户可见条件，不含内部标识。
        .put("carry", JSONObject()
            .put("from", f.from.toString()).put("through", f.through.toString())
            .put("direction", if (f.direction.isEmpty()) "" else f.direction.lowercase())
            .put("category", f.category ?: "").put("merchant", f.merchant ?: "").put("keyword", f.keyword ?: "")
            .put("account", f.accountName ?: "")
            .put("amountMin", f.amountMin ?: JSONObject.NULL)
            .put("amountMax", f.amountMax ?: JSONObject.NULL)
            .put("tags", JSONArray(f.tags)).put("reimbursement", f.reimbursement).put("refund", f.refund)
            .put("exclude", JSONArray(f.exclude))
            .put("state", if (f.reviewOnly) "review" else ""))

    private fun queryJson(f: Filters) = JSONObject().put("from", f.from.toString()).put("through", f.through.toString())

    // ---- 结果包装 ----

    private fun ok(f: Filters, card: JSONObject): JSONObject =
        JSONObject().put("status", "ok").put("query", queryJson(f)).put("card", card)

    private fun noMatch(f: Filters): JSONObject =
        JSONObject().put("status", "no_match").put("message", "这段时间没有符合条件的账单").put("query", queryJson(f))

    private fun status(value: String) = JSONObject().put("status", value)

    // ---- 小工具 ----

    private fun parseDate(text: String): LocalDate? {
        if (DATE.matches(text)) {
            return runCatching { LocalDate.parse(text) }.getOrNull()
                ?.takeIf { !it.isBefore(LocalDate.of(1800, 1, 1)) && !it.isAfter(LocalDate.of(2100, 12, 31)) }
        }
        // 用户常说「5月1日」而不带年份：按最近一次发生推断，晚于今天的算去年。
        if (MONTH_DAY.matches(text)) {
            val today = today()
            val date = runCatching {
                LocalDate.of(today.year, text.substring(0, 2).toInt(), text.substring(3, 5).toInt())
            }.getOrNull() ?: return null
            return if (date.isAfter(today)) date.minusYears(1) else date
        }
        return null
    }

    private fun startMillis(date: LocalDate): Long = date.atStartOfDay(zone).toInstant().toEpochMilli()

    /** 转义 LIKE 的通配符，避免用户输入 % 或 _ 时把整表匹配出来。 */
    private fun likeEscape(text: String): String =
        text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun money(value: Any): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull() ?: throw IllegalArgumentException("金额需为整数分")
        else -> throw IllegalArgumentException("金额需为整数分")
    }.also { if (it < 0) throw IllegalArgumentException("金额不能为负") }

    companion object {
        val ESTIMATE_CHOICES = listOf("按可识别记录估算", "不估算")
        private val CATEGORY_GROUP = "substr(r.category,1,instr(r.category||'/','/')-1)"
        val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")
        val MONTH_DAY = Regex("\\d{2}-\\d{2}")
        // 趋势图最多 60 个桶（约 5 年按月或 14 个月按周），再长就不适合在一屏里看。
        const val MAX_TREND_BUCKETS = 60
        // 白名单键：未知参数一律丢弃，防止模型塞入任意筛选表达式。
        val STATISTICAL_TOOLS = setOf("ledger_summary", "ledger_breakdown", "ledger_compare", "ledger_trend")
        val PERIOD_KEYS = setOf("from", "through", "period", "days", "months")
        val ARG_KEYS = setOf(
            "period", "from", "through", "direction", "category", "merchant", "keyword", "account",
            "amountMin", "amountMax", "tags", "reimbursement", "state", "days", "months", "exclude", "refund",
        )
    }
}

/** 分转元，仅用于卡片条件回显。 */
private fun centsText(cents: Long): String = "%d.%02d".format(cents / 100, cents % 100)

/** 条件有多个匹配时抛出；[field] 是澄清字段，[candidates] 是用户可点的候选。 */
class AssistantChoiceException(
    val field: String,
    val term: String,
    val candidates: List<String>,
) : Exception("「$term」有多个匹配，请选择")
