package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.CatchUpPlan
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.RecurrenceFrequency
import net.ankio.ledger.core.RecurrenceRule
import net.ankio.ledger.core.RecurringCatchUp
import net.ankio.ledger.core.Source
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** 一条周期规则。日期存 YYYY-MM-DD 文本，避免时区换算带来的漂移。 */
data class RecurringRuleRecord(
    val id: Long = 0,
    val uid: String = UUID.randomUUID().toString(),
    val merchant: String,
    val category: String,
    val direction: Direction,
    val amountCents: Long,
    val note: String = "",
    val accountUid: String? = null,
    val frequency: RecurrenceFrequency,
    val intervalCount: Int = 1,
    val dayOfMonth: Int? = null,
    val dayOfWeek: Int? = null,
    val startsOn: LocalDate,
    val endsOn: LocalDate? = null,
    val lastGeneratedOn: LocalDate? = null,
    val isActive: Boolean = true,
) {
    fun validate() {
        require(merchant.isNotBlank() && merchant.length <= 40) { "商户名称需为 1 至 40 个字符" }
        require(category.isNotBlank() && category.length <= 80) { "请选择分类" }
        require(amountCents in 1..net.ankio.ledger.core.Money.MAX_CENTS) { "金额无效" }
        require(note.length <= 500) { "备注最多 500 个字符" }
        require(intervalCount >= 1) { "间隔至少为 1 个周期" }
        require(endsOn == null || !endsOn.isBefore(startsOn)) { "结束日期不能早于开始日期" }
        require(frequency != RecurrenceFrequency.MONTHLY || dayOfMonth != null) { "请选择每月几号" }
        require(frequency != RecurrenceFrequency.WEEKLY || dayOfWeek != null) { "请选择每周哪一天" }
        require(dayOfMonth == null || dayOfMonth in 1..31) { "每月几号无效" }
        require(dayOfWeek == null || dayOfWeek in 0..6) { "星期无效" }
    }

    fun schedule(): RecurrenceRule =
        RecurrenceRule(frequency, intervalCount, startsOn, endsOn, dayOfMonth, dayOfWeek)
}

/**
 * 周期规则的存储与补记。
 *
 * 补记可重入：真正的防线是 records 上的 (recurring_rule_id, occurred_at) 唯一索引，
 * 水位线只用来少扫些日期。
 */
class RecurringStore(private val store: LedgerStore) {

    /** 补记用的来源标识，账单详情里据此显示「周期记账」。 */
    private val origin = "周期记账"

    @Synchronized
    fun rules(): List<RecurringRuleRecord> = store.readableDatabase.rawQuery(
        "SELECT $COLUMNS FROM recurring_rules ORDER BY is_active DESC, starts_on, id", null,
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toRule()) } }

    @Synchronized
    fun active(): List<RecurringRuleRecord> = rules().filter { it.isActive }

    @Synchronized
    fun save(rule: RecurringRuleRecord): RecurringRuleRecord {
        rule.validate()
        val db = store.writableDatabase
        if (rule.id == 0L) {
            val id = db.insertOrThrow("recurring_rules", null, rule.toValues())
            return requireNotNull(find(id)) { "周期规则保存失败，请重试" }
        }
        // 编辑时保留原来的 uid 与补记进度：改金额或分类不该让补过的日期再补一遍。
        val existing = requireNotNull(find(rule.id)) { "周期规则已不存在，请刷新后重试" }
        val values = rule.copy(uid = existing.uid, lastGeneratedOn = existing.lastGeneratedOn).toValues()
        val changed = db.update("recurring_rules", values, "id=?", arrayOf(rule.id.toString()))
        require(changed == 1) { "周期规则已不存在，请刷新后重试" }
        return requireNotNull(find(rule.id)) { "周期规则读取失败" }
    }

    @Synchronized
    fun find(id: Long): RecurringRuleRecord? = store.readableDatabase.rawQuery(
        "SELECT $COLUMNS FROM recurring_rules WHERE id=?", arrayOf(id.toString()),
    ).use { if (it.moveToFirst()) it.toRule() else null }

    fun setActive(id: Long, active: Boolean) {
        store.writableDatabase.update(
            "recurring_rules",
            ContentValues().apply { put("is_active", if (active) 1 else 0) },
            "id=?",
            arrayOf(id.toString()),
        )
    }

    /**
     * 删除规则但保留它生成的账单。
     *
     * 规则只是模板，已经补出来的账是真实发生过的记录，不能跟着消失；
     * 把来源置空后，这些账单就退化成普通手工账单。
     */
    @Synchronized
    fun delete(id: Long) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            db.update("records", ContentValues().apply { putNull("recurring_rule_id") },
                "recurring_rule_id=?", arrayOf(id.toString()))
            db.delete("recurring_rules", "id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 补记到今天，返回本次写入的笔数。
     *
     * 每条规则一次最多写 [RecurringCatchUp.MAX_ROWS_PER_RUN] 笔，剩下的等下次进入应用再说，
     * 避免长期没打开时一次补出上千笔卡住界面。
     */
    @Synchronized
    fun catchUp(today: LocalDate = LocalDate.now()): Int {
        var written = 0
        for (rule in active()) {
            val plan = RecurringCatchUp.plan(rule.schedule(), rule.lastGeneratedOn, today) ?: continue
            written += write(rule, plan)
        }
        return written
    }

    private fun write(rule: RecurringRuleRecord, plan: CatchUpPlan): Int {
        val db = store.writableDatabase
        val zone = ZoneId.systemDefault()
        var written = 0

        db.beginTransaction()
        try {
            for (date in plan.dates) {
                val at = date.atTime(GENERATED_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
                val record = LedgerRecord(
                    capture = Capture(Source.MANUAL, origin, "", at),
                    bill = ParsedBill(
                        amountCents = rule.amountCents,
                        direction = rule.direction,
                        merchant = rule.merchant,
                        category = rule.category,
                        occurredAt = at,
                        transactionId = null,
                        reliable = true,
                        reason = "",
                    ),
                    state = RecordState.POSTED,
                    note = rule.note,
                    accountUid = rule.accountUid,
                )
                val values = store.recordValues(record).apply { put("recurring_rule_id", rule.id) }
                // 唯一索引挡住同一天的第二笔；返回 -1 说明这天已经生成过。
                val id = db.insertWithOnConflict("records", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                if (id == -1L) continue
                AccountPostings.synchronize(db, id)
                written++
            }
            db.update(
                "recurring_rules",
                ContentValues().apply {
                    put("last_generated_on", plan.watermark.toString())
                    if (plan.finished) put("is_active", 0)
                },
                "id=?",
                arrayOf(rule.id.toString()),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return written
    }

    private fun RecurringRuleRecord.toValues() = ContentValues().apply {
        put("uid", uid)
        put("merchant", merchant)
        put("category", category)
        put("direction", direction.name)
        put("amount", amountCents)
        put("note", note)
        put("account_uid", accountUid)
        put("frequency", frequency.name)
        put("interval_count", intervalCount)
        put("day_of_month", dayOfMonth)
        put("day_of_week", dayOfWeek)
        put("starts_on", startsOn.toString())
        put("ends_on", endsOn?.toString())
        put("last_generated_on", lastGeneratedOn?.toString())
        put("is_active", if (isActive) 1 else 0)
        if (id == 0L) put("created_at", System.currentTimeMillis())
    }

    private fun android.database.Cursor.toRule() = RecurringRuleRecord(
        id = getLong(0),
        uid = getString(1),
        merchant = getString(2),
        category = getString(3),
        direction = Direction.valueOf(getString(4)),
        amountCents = getLong(5),
        note = getString(6),
        accountUid = if (isNull(7)) null else getString(7),
        frequency = RecurrenceFrequency.valueOf(getString(8)),
        intervalCount = getInt(9),
        dayOfMonth = if (isNull(10)) null else getInt(10),
        dayOfWeek = if (isNull(11)) null else getInt(11),
        startsOn = LocalDate.parse(getString(12)),
        endsOn = if (isNull(13)) null else LocalDate.parse(getString(13)),
        lastGeneratedOn = if (isNull(14)) null else LocalDate.parse(getString(14)),
        isActive = getInt(15) == 1,
    )

    companion object {
        /**
         * 补记固定落在中午。
         *
         * 同一天的两次补记会得到完全相同的 occurred_at，唯一索引才拦得住；
         * 用当日零点在账单列表里显示成 00:00，像一笔没时间的账。
         */
        private const val GENERATED_HOUR = 12

        private const val COLUMNS =
            "id,uid,merchant,category,direction,amount,note,account_uid,frequency," +
                "interval_count,day_of_month,day_of_week,starts_on,ends_on,last_generated_on,is_active"

        /** 建表与补列；可重复执行，供新建库与升级共用。 */
        fun create(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS recurring_rules (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, uid TEXT NOT NULL UNIQUE,
                    merchant TEXT NOT NULL, category TEXT NOT NULL,
                    direction TEXT NOT NULL CHECK(direction IN ('EXPENSE','INCOME')),
                    amount INTEGER NOT NULL CHECK(amount > 0),
                    note TEXT NOT NULL DEFAULT '', account_uid TEXT,
                    frequency TEXT NOT NULL CHECK(frequency IN ('DAILY','WEEKLY','MONTHLY','YEARLY')),
                    interval_count INTEGER NOT NULL DEFAULT 1 CHECK(interval_count >= 1),
                    day_of_month INTEGER CHECK(day_of_month BETWEEN 1 AND 31),
                    day_of_week INTEGER CHECK(day_of_week BETWEEN 0 AND 6),
                    starts_on TEXT NOT NULL, ends_on TEXT, last_generated_on TEXT,
                    is_active INTEGER NOT NULL DEFAULT 1 CHECK(is_active IN (0,1)),
                    created_at INTEGER NOT NULL)""",
            )
            val hasRuleColumn = db.rawQuery("PRAGMA table_info(records)", null).use { cursor ->
                var found = false
                while (cursor.moveToNext()) if (cursor.getString(1) == "recurring_rule_id") found = true
                found
            }
            if (!hasRuleColumn) db.execSQL("ALTER TABLE records ADD COLUMN recurring_rule_id INTEGER")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS records_recurring_unique " +
                    "ON records(recurring_rule_id,occurred_at) WHERE recurring_rule_id IS NOT NULL",
            )
        }
    }
}
