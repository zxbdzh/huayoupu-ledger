package net.ankio.ledger.data

import net.ankio.ledger.core.ConsumerIndices
import net.ankio.ledger.core.ConsumerIndicesCalculator
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.IndexReading
import net.ankio.ledger.core.StreakCalculator
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar

/** Small read models: no OCR bodies or image blobs cross the bridge in a list request. */
class LedgerReadView(private val store:LedgerStore) {
    data class Window(val start:Long,val end:Long,val previous:Long)
    fun window(month:String):Window {
        require(Regex("(?:20[0-9]{2}|2100)-(?:0[1-9]|1[0-2])").matches(month))
        val c=Calendar.getInstance().apply { clear();set(month.take(4).toInt(),month.takeLast(2).toInt()-1,1) }
        val start=c.timeInMillis;c.add(Calendar.MONTH,1);val end=c.timeInMillis
        c.add(Calendar.MONTH,-2);return Window(start,end,c.timeInMillis)
    }
    private fun reimbursementWhere(value:String):String=when(value) {
        ""->"";"required"->" AND r.requires_reimbursement=1";"notRequired"->" AND r.requires_reimbursement=0"
        else->throw IllegalArgumentException("报销条件无效")
    }
    fun records(month:String,search:String="",offset:Int=0,limit:Int=200,direction:String="",category:String="",beforeAt:Long?=null,beforeId:Long?=null,tag:String="",reimbursement:String="",statistical:Boolean=false):JSONObject =
        readRecords(window(month), search, offset, limit, direction, category.takeIf { it.isNotBlank() }, beforeAt, beforeId, tag, reimbursement, statistical)

    fun statisticsRecords(from: String, through: String, direction: String, category: String?, beforeAt: Long?, beforeId: Long?, reimbursement: String): JSONObject =
        readRecords(statisticsWindow(from, through), "", 0, 200, direction, category, beforeAt, beforeId, "", reimbursement, true)

    private fun statisticsWindow(from: String, through: String): Window {
        val first = LocalDate.parse(from)
        val last = LocalDate.parse(through)
        require(first >= LocalDate.of(1800, 1, 1) && last <= LocalDate.of(2100, 12, 31) && first <= last)
        val zone = ZoneId.systemDefault()
        // 界面包含结束日，查询用次日零点作为上界，避免跨夏令时漏单。
        return Window(first.atStartOfDay(zone).toInstant().toEpochMilli(), last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), 0)
    }

    private fun readRecords(w: Window, search:String, offset:Int, limit:Int, direction:String, category:String?, beforeAt:Long?, beforeId:Long?, tag:String, reimbursement:String, statistical:Boolean):JSONObject {
        require(search.length<=200 && offset in 0..1_000_000 && limit in 1..200)
        require((beforeAt==null)==(beforeId==null))
        if(beforeAt!=null)require(beforeAt>0 && beforeId!!>0 && offset==0)
        require(direction.isEmpty()||direction in Direction.entries.map { it.name })
        if(tag.isNotEmpty())BillTags.validate(listOf(tag))
        val where=StringBuilder("NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)")
        val args=mutableListOf<String>()
        if (statistical) where.append(" AND ${statisticalPredicate(ReimbursementStore.statisticalAmountSql())}")
        where.append(reimbursementWhere(reimbursement))
        if(search.isBlank()) { where.append(" AND r.occurred_at>=? AND r.occurred_at<?");args+=w.start.toString();args+=w.end.toString() }
        else {
            // 新旧名称都可搜到；命中一级改名时包含其下的二级账单。
            val renamed = "EXISTS (SELECT 1 FROM category_names n WHERE n.direction=r.direction AND ${CategoryCatalog.matchesSql("r.category", "n.path")} AND n.name LIKE ? ESCAPE '\\')"
            where.append(" AND (r.merchant LIKE ? ESCAPE '\\' OR r.category LIKE ? ESCAPE '\\' OR $renamed OR r.note LIKE ? ESCAPE '\\' OR r.transaction_id LIKE ? ESCAPE '\\' OR CASE r.source WHEN 'OCR' THEN '摇一摇' WHEN 'IMAGE' THEN '图片导入' WHEN 'MANUAL' THEN '手动' WHEN 'SMS' THEN '自动 · 短信' WHEN 'NOTIFICATION' THEN '自动 · 通知' END LIKE ? ESCAPE '\\')")
            val term="%"+search.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";repeat(6){args+=term}
        }
        if(direction.isNotBlank()) { where.append(if(direction=="EXPENSE")" AND (r.direction=? OR r.direction IS NULL)" else " AND r.direction=?");args+=direction }
        if(tag.isNotEmpty()) { where.append(" AND r.state='POSTED' AND instr(r.tags,?)>0");args+=BillTags.toStorage(listOf(tag)) }
        // null 表示不按分类筛选；传一级时同时包含它的二级，传“一级/二级”时精确命中。
        if(category!=null) {
            where.append(" AND ${CategoryCatalog.matchesSql("r.category")} AND r.state='POSTED'")
            args+=category;args+=category;args+=category
        }

        if(beforeAt!=null) {
            where.append(" AND (r.occurred_at<? OR (r.occurred_at=? AND r.id<?))")
            args+=beforeAt.toString();args+=beforeAt.toString();args+=beforeId.toString()
        }
        val rows=JSONArray()
        store.readableDatabase.rawQuery("""SELECT r.id,r.uid,r.merchant,r.category,r.note,r.amount,r.direction,r.occurred_at,r.state,r.source,
            r.reason,r.duplicate_id,r.refund_provider,r.refund_original,r.refund_amount,r.refund_mode,r.refund_id,
            i.merchant_key,length(a.image), (SELECT MAX(sequence) FROM capture_history h WHERE h.record_id=r.id),r.transaction_id,
            CASE WHEN lower(r.origin) LIKE '%com.tencent.mm%' OR r.origin IN ('微信','微信支付') THEN 'wechat'
                WHEN lower(r.origin) LIKE '%com.eg.android.alipaygphone%' OR r.origin='支付宝' THEN 'alipay'
                WHEN r.source IN ('IMAGE','OCR') AND instr(r.raw_text,'微信')>0 AND instr(r.raw_text,'支付宝')=0 THEN 'wechat'
                WHEN r.source IN ('IMAGE','OCR') AND instr(r.raw_text,'支付宝')>0 AND instr(r.raw_text,'微信')=0 THEN 'alipay' END,r.tags,r.requires_reimbursement,${ReimbursementStore.repaymentAmountSql()},r.origin
            FROM records r LEFT JOIN merchant_icons i ON i.record_id=r.id LEFT JOIN merchant_icon_assets a ON a.merchant_key=i.merchant_key
            WHERE $where ORDER BY r.occurred_at DESC,r.id DESC LIMIT ${limit+1} OFFSET $offset""",args.toTypedArray()).use { c ->
            while(c.moveToNext())rows.put(JSONObject().apply {
                put("id",c.getLong(0));put("uid",c.getString(1));put("merchant",c.getString(2));put("category",c.getString(3));put("note",c.getString(4))
                put("amountCents",if(c.isNull(5))JSONObject.NULL else c.getLong(5));put("direction",if(c.isNull(6))JSONObject.NULL else c.getString(6))
                put("occurredAt",c.getLong(7));put("state",c.getString(8));put("source",c.getString(9));put("reason",c.getString(10))
                put("duplicateId",if(c.isNull(11))JSONObject.NULL else c.getLong(11))
                put("refund",if(c.isNull(12))JSONObject.NULL else JSONObject().put("provider",c.getString(12)).put("originalAmountCents",c.getLong(13))
                    .put("refundedCents",c.getLong(14)).put("mode",c.getString(15)).put("refundId",if(c.isNull(16))JSONObject.NULL else c.getString(16)))
                put("hasMerchantIcon",!c.isNull(18));put("merchantIconKey",if(c.isNull(18))JSONObject.NULL else c.getString(17));put("merchantIconRevision",c.getInt(18))
                put("historyRevision",c.getInt(19).toString());put("hasScreenshot",false);put("captureMode","");put("iconStatus",if(!c.isNull(18))"cached" else "")
                put("transactionId",if(c.isNull(20))JSONObject.NULL else c.getString(20))
                put("paymentProvider",if(c.isNull(21))JSONObject.NULL else c.getString(21));put("tags",JSONArray(BillTags.fromStorage(c.getString(22))))
                put("requiresReimbursement",c.getInt(23)==1)
                put("reimbursementReceivedCents",c.getLong(24));put("isReimbursementRepayment",c.getLong(24)>0)
                // 周期记账补出来的账来源仍是 MANUAL，靠 origin 让界面显示成「周期」。
                put("origin",c.getString(25))
                put("statisticalAmountCents",if(c.isNull(5))JSONObject.NULL else c.getLong(5)-c.getLong(24))
            })
        }
        val more=rows.length()>limit;if(more)rows.remove(rows.length()-1)
        val last=rows.optJSONObject(rows.length()-1)
        return JSONObject().put("records",rows).put("hasMore",more).put("offset",offset).put("limit",limit)
            .put("nextCursor",if(more && last!=null)JSONObject().put("occurredAt",last.getLong("occurredAt")).put("id",last.getLong("id")) else JSONObject.NULL)
    }
    private fun statisticalPredicate(amount: String) =
        "r.state='POSTED' AND (r.direction='EXPENSE' OR (r.direction='INCOME' AND $amount>0))"

    fun statistics(from: String, through: String, monthly: Boolean, reimbursement: String, monthlyBudgetCents: Long? = null): JSONObject {
        val window = statisticsWindow(from, through)
        val amount = ReimbursementStore.statisticalAmountSql()
        val where = "${statisticalPredicate(amount)} AND r.occurred_at>=? AND r.occurred_at<? " +
            "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)${reimbursementWhere(reimbursement)}"
        val args = arrayOf(window.start.toString(), window.end.toString())
        val totals = JSONObject().put("income", 0).put("expense", 0).put("incomeCount", 0).put("expenseCount", 0)
        val subcategories = JSONArray()
        // direction to 一级 -> [金额, 笔数]；一级排行由完整分类聚合而来，保持同一统计口径。
        val parentTotals = LinkedHashMap<Pair<String, String>, LongArray>()

        store.readableDatabase.rawQuery(
            "SELECT r.direction,r.category,SUM($amount),COUNT(*) FROM records r WHERE $where GROUP BY 1,2 ORDER BY 3 DESC,2", args,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val direction = cursor.getString(0)
                val name = cursor.getString(1)

                val key = if (direction == "INCOME") "income" else "expense"
                val value = cursor.getLong(2)
                val count = cursor.getInt(3)
                totals.put(key, totals.getLong(key) + value).put(key + "Count", totals.getInt(key + "Count") + count)
                val parent = name.substringBefore('/')
                subcategories.put(JSONObject().put("direction", direction).put("name", name)
                    .put("parent", parent).put("amount", value).put("count", count))
                val agg = parentTotals.getOrPut(direction to parent) { LongArray(2) }
                agg[0] += value; agg[1] += count
            }
        }
        val categories = JSONArray()
        parentTotals.entries.sortedByDescending { it.value[0] }.forEach { (key, agg) ->
            categories.put(JSONObject().put("direction", key.first).put("name", key.second)
                .put("amount", agg[0]).put("count", agg[1].toInt()))
        }

        val format = if (monthly) "%Y-%m" else "%Y-%m-%d"
        val buckets = JSONArray()
        store.readableDatabase.rawQuery(
            "SELECT strftime('$format',r.occurred_at/1000,'unixepoch','localtime'),r.direction,SUM($amount),COUNT(*) " +
                "FROM records r WHERE $where GROUP BY 1,2 ORDER BY 1", args,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                buckets.put(JSONObject().put("key", cursor.getString(0)).put("direction", cursor.getString(1))
                    .put("amount", cursor.getLong(2)).put("count", cursor.getInt(3)))
            }
        }
        // 单笔排行按净额倒序，与统计口径一致（含退款抵扣与报销到账）；两个方向各取 6 笔。
        val top = JSONArray()
        for (direction in listOf("EXPENSE", "INCOME")) {
            store.readableDatabase.rawQuery(
                "SELECT r.id,r.merchant,r.category,r.note,$amount,r.occurred_at FROM records r " +
                    "WHERE $where AND r.direction=? ORDER BY 5 DESC,r.occurred_at DESC,r.id DESC LIMIT 6",
                args + direction,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    top.put(
                        JSONObject().put("id", cursor.getLong(0)).put("merchant", cursor.getString(1))
                            .put("category", cursor.getString(2)).put("note", cursor.getString(3))
                            .put("amount", cursor.getLong(4)).put("occurredAt", cursor.getLong(5))
                            .put("direction", direction),
                    )
                }
            }
        }
        // 消费指数要用的三项输入不在区间聚合里：小额支出、净资产、月均支出。
        // 同一次调用算完，避免前端为一张卡片再发一轮请求。
        val indices = ConsumerIndicesCalculator.compute(
            ConsumerIndicesCalculator.Input(
                expenseCents = totals.getLong("expense"),
                smallExpenseCents = smallExpenseCents(where, args),
                // 一级分类排行已经按统计口径聚合过，这里只挑支出方向。
                expenseByCategory = parentTotals.entries
                    .filter { it.key.first == Direction.EXPENSE.name }
                    .associate { it.key.second to it.value[0] },
                netWorthCents = netWorthCents(),
                monthlyBudgetCents = monthlyBudgetCents?.takeIf { it > 0 },
                fallbackMonthlyExpenseCents = recentMonthlyAverageExpenseCents(),
            ),
        )
        return JSONObject().put("totals", totals).put("categories", categories).put("subcategories", subcategories).put("buckets", buckets).put("top", top)
            .put("indices", indices.json().apply {
                // 印章与点评跟着指数一起下发，前端不用再判一次优先级链。
                val verdict = ConsumerIndicesCalculator.verdict(indices)
                put("seal", verdict?.seal ?: JSONObject.NULL)
                put("comment", verdict?.comment ?: JSONObject.NULL)
            })

    }

    /** 单笔不超过拿铁阈值的支出合计，用与统计一致的净额口径。 */
    private fun smallExpenseCents(where: String, args: Array<String>): Long {
        // 阈值是编译期常量，直接拼进 SQL；占位符只留给用户输入，
        // 否则在既有 where 后面追加参数时容易把阈值绑成时间上界。
        val amount = ReimbursementStore.statisticalAmountSql()
        val threshold = ConsumerIndicesCalculator.LATTE_MAX_CENTS
        return store.readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(CASE WHEN $amount BETWEEN 1 AND $threshold THEN $amount ELSE 0 END),0) " +
                "FROM records r WHERE $where AND r.direction='EXPENSE'",
            args,
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
    }

    /** 净资产：只算计入资产的账户，信用卡欠款（LIABILITY）会拉低可支撑的月数。 */
    private fun netWorthCents(): Long =
        store.readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(CASE type WHEN 'ASSET' THEN amount ELSE -amount END),0) " +
                "FROM accounts WHERE included_in_assets=1",
            emptyArray(),
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    /**
     * 生存月数的分母：最近 3 个完整自然月的月均支出。
     * 只对有账目的月份求平均，新账本不会因为除以 3 而显得过于宽裕。
     */
    private fun recentMonthlyAverageExpenseCents(): Long? {
        val amount = ReimbursementStore.statisticalAmountSql()
        val months = (1..3).map { LocalDate.now().minusMonths(it.toLong()).toString().take(7) }
        val month = "strftime('%Y-%m',r.occurred_at/1000,'unixepoch','localtime')"
        val sums = mutableListOf<Long>()
        store.readableDatabase.rawQuery(
            "SELECT SUM($amount) FROM records r WHERE ${statisticalPredicate(amount)} " +
                "AND r.direction='EXPENSE' " +
                "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id) " +
                "AND $month IN (${months.joinToString(",") { "?" }}) GROUP BY $month",
            months.toTypedArray(),
        ).use { cursor -> while (cursor.moveToNext()) sums += cursor.getLong(0) }
        return if (sums.isEmpty()) null else sums.sum() / sums.size
    }

    private fun IndexReading.json(): JSONObject = JSONObject()
        .put("value", value ?: JSONObject.NULL)
        .put("text", text)
        .put("label", label ?: JSONObject.NULL)
        .put("bar", bar ?: JSONObject.NULL)

    private fun ConsumerIndices.json(): JSONObject = JSONObject()
        .put("engel", engel.json())
        .put("hedonism", hedonism.json())
        .put("latte", latte.json())
        .put("survival", survival.json())

    fun summary(month:String,reimbursement:String=""):JSONObject {
        val w=window(month);val result=JSONObject().put("month",month)
        val scope=reimbursementWhere(reimbursement)
        val amount=ReimbursementStore.statisticalAmountSql()
        val statisticalScope=" AND (r.direction!='INCOME' OR $amount>0)"
        fun totals(start:Long,end:Long):JSONObject {
            val total=JSONObject().put("expense",0).put("income",0).put("expenseCount",0).put("incomeCount",0)
            store.readableDatabase.rawQuery("SELECT direction,COALESCE(SUM($amount),0),COUNT(*) FROM records r WHERE state='POSTED' AND occurred_at>=? AND occurred_at<? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)$scope$statisticalScope GROUP BY direction",arrayOf(start.toString(),end.toString())).use { c ->
                while(c.moveToNext()){val key=if(c.getString(0)=="INCOME")"income" else "expense";total.put(key,c.getLong(1));total.put(key+"Count",c.getInt(2))}
            };return total
        }
        result.put("totals",totals(w.start,w.end));result.put("previous",totals(w.previous,w.start))
        val subcategories=JSONArray();val parents=LinkedHashMap<Pair<String,String>,LongArray>()
        store.readableDatabase.rawQuery("SELECT direction,category,SUM($amount),COUNT(*) FROM records r WHERE state='POSTED' AND occurred_at>=? AND occurred_at<? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)$scope$statisticalScope GROUP BY direction,category ORDER BY SUM($amount) DESC",arrayOf(w.start.toString(),w.end.toString())).use { c ->
            while(c.moveToNext()){
                val direction=c.getString(0);val name=c.getString(1);val value=c.getLong(2);val count=c.getInt(3)
                val parent=name.substringBefore('/')
                subcategories.put(JSONObject().put("direction",direction).put("name",name).put("parent",parent).put("amount",value).put("count",count))
                val agg=parents.getOrPut(direction to parent){LongArray(2)};agg[0]+=value;agg[1]+=count
            }
        }
        val categories=JSONArray();parents.entries.sortedByDescending{it.value[0]}.forEach { (key,agg)->
            categories.put(JSONObject().put("direction",key.first).put("name",key.second).put("amount",agg[0]).put("count",agg[1].toInt()))
        }
        result.put("categories",categories);result.put("subcategories",subcategories)
        val days=JSONArray();store.readableDatabase.rawQuery("SELECT strftime('%d',occurred_at/1000,'unixepoch','localtime'),direction,SUM($amount) FROM records r WHERE state='POSTED' AND occurred_at>=? AND occurred_at<? AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)$scope$statisticalScope GROUP BY 1,2 ORDER BY 1",arrayOf(w.start.toString(),w.end.toString())).use { c ->
            while(c.moveToNext())days.put(JSONObject().put("day",c.getString(0).toInt()).put("direction",c.getString(1)).put("amount",c.getLong(2)))
        };result.put("days",days)
        result.put("postedCount",store.readableDatabase.rawQuery("SELECT COUNT(*) FROM records r WHERE state='POSTED' AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)$scope",null).use { it.moveToFirst();it.getInt(0) })
        result.put("streak", streak(month))
        return result
    }

    /** 当月连续记账：从 1 号到今天，逐日判断是否已经入过账。 */
    internal fun streak(month: String): JSONObject {
        val today = LocalDate.now()
        val first = LocalDate.parse("$month-01")
        val monthEnd = first.plusMonths(1).minusDays(1)
        if (first.isAfter(today)) return JSONObject().put("recorded", 0).put("current", 0).put("longest", 0)
        // 当月只数到今天，已经过完的月份按整月算。
        val last = if (monthEnd.isAfter(today)) today else monthEnd

        val zone = ZoneId.systemDefault()
        val start = first.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val recorded = mutableSetOf<String>()
        store.readableDatabase.rawQuery(
            "SELECT DISTINCT strftime('%Y-%m-%d',occurred_at/1000,'unixepoch','localtime') FROM records r " +
                "WHERE state='POSTED' AND occurred_at>=? AND occurred_at<? " +
                "AND NOT EXISTS(SELECT 1 FROM record_deletions d WHERE d.record_id=r.id)",
            arrayOf(start.toString(), end.toString()),
        ).use { cursor -> while (cursor.moveToNext()) cursor.getString(0)?.let(recorded::add) }

        val days = (0..java.time.temporal.ChronoUnit.DAYS.between(first, last).toInt())
            .map { first.plusDays(it.toLong()).toString() in recorded }
        val streaks = StreakCalculator.compute(days)
        return JSONObject()
            .put("recorded", streaks.recorded)
            .put("current", streaks.current)
            .put("longest", streaks.longest)
    }
}
