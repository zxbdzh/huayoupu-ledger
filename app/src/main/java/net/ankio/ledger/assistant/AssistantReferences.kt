package net.ankio.ledger.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 只读阶段一：本机快照指代、下钻与日期续问。
 *
 * 只读本会话里**已经展示过**的卡片快照：分类名、范围和行都取展示时的值，
 * 具体账单再用 UID 与 ID 双校验。整条流程不访问模型，
 * 商户名、记录标识和金额都留在本机（返回的 explanation 只写入会话文件）。
 * 返回 null 表示这一问不归本机处理，调用方继续走原有运行循环。
 */
object AssistantReferences {

    /** 生产入口；[session] 由调用方自己加载，因此换会话不会继承任何引用。 */
    fun run(
        service: AssistantQueryService,
        session: JSONObject,
        question: String,
        picked: JSONObject? = null,
    ): JSONObject? = run(ServiceReader(service), session, question, picked)

    /**
     * 点选一行的只读核对入口，供界面点击时使用：
     * 返回当前账单 ID；索引无效、旧卡没有账单标识、原账单已删除或标识不符时返回 null。
     */
    fun recordForRow(
        service: AssistantQueryService,
        session: JSONObject,
        turn: Int,
        card: Int,
        row: Int,
    ): Long? = recordForRow(ServiceReader(service), session, turn, card, row)

    /** 快照行的最小校验：turn / card / row 都是 0 起的索引，越界即 null。 */
    internal fun snapshotRow(session: JSONObject, turn: Int, card: Int, row: Int): JSONObject? =
        session.optJSONArray("turns")?.let { cardAt(it, turn, card) }?.optJSONArray("rows")?.optJSONObject(row)

    /**
     * 测试与生产共用的只读查询来源。生产实现直接落到 [AssistantQueryService]，
     * 测试用固定快照替换，三名问链路就不必连数据库。
     */
    internal interface Reader {
        fun list(args: JSONObject): JSONObject
        fun record(uid: String, id: Long): JSONObject?
        fun period(name: String): Pair<LocalDate, LocalDate>
    }

    private class ServiceReader(private val service: AssistantQueryService) : Reader {
        override fun list(args: JSONObject): JSONObject = service.execute("ledger_list", args)

        override fun record(uid: String, id: Long): JSONObject? = service.recordByRef(uid, id)

        override fun period(name: String): Pair<LocalDate, LocalDate> =
            service.resolvePeriod(JSONObject().put("period", name))
    }

    internal fun run(
        reader: Reader,
        session: JSONObject,
        question: String,
        picked: JSONObject? = null,
    ): JSONObject? {
        val turns = session.optJSONArray("turns") ?: return null
        val text = normalize(question)
        // 明确点选优先于文字推断；点选可以来自更早的轮次。
        if (picked != null) return fromPick(reader, turns, text, picked)
        val period = periodSwitch(text)
        // 只换周期但拿不到上一条明细范围时返回 null，交回原有追问继承。
        if (period != null) return switchPeriod(reader, turns, text, period)
        return drill(reader, turns, text)
    }

    internal fun recordForRow(reader: Reader, session: JSONObject, turn: Int, card: Int, row: Int): Long? {
        val rowJson = snapshotRow(session, turn, card, row) ?: return null
        val uid = rowJson.optString("uid").takeIf { it.isNotBlank() && !rowJson.isNull("uid") } ?: return null
        val id = rowJson.optLong("id", 0L)
        if (id <= 0) return null
        return reader.record(uid, id)?.optLong("id", 0L)?.takeIf { it > 0 }
    }

    // ---- 语义识别 ----

    /** 末尾语气和问号只会干扰匹配，先剥掉。 */
    private fun normalize(question: String): String =
        question.trim().trimEnd('。', '，', ',', '！', '!', '？', '?', '~', '～', ' ')

    /** 只换统计周期的说法；带其他内容的问句不接管，交回模型。 */
    private fun periodSwitch(text: String): String? {
        if (text.isEmpty()) return null
        val word = PERIODS.keys.firstOrNull { text.contains(it) } ?: return null
        val quoted = Regex.escape(word)
        val swapped = Regex("^(?:那就|那|再|还是)?\\s*(?:换成|换到|改看|改查|改成|改|换|看|查)\\s*$quoted\\s*(?:吧|呢|了)?$")
        val alone = Regex("^$quoted\\s*(?:吧|呢|了)?$")
        return if (swapped.matches(text) || alone.matches(text)) PERIODS[word] else null
    }

    /** 分类/商户下钻：既要有明确指代（那一类、那家店），也要有数量或行号。 */
    private fun drill(reader: Reader, turns: JSONArray, text: String): JSONObject? {
        val size = sizeOf(text)
        val recordIndex = recordIndexOf(text)
        val group = groupOf(text)
        val ordinal = groupOrdinal(text)
        val bare = bareOrdinal(text)
        return when {
            group == "category" && (size != null || ordinal != null) ->
                drillGroup(reader, turns, text, "category", size ?: DEFAULT_GROUP_LIMIT, ordinal)
            recordIndex != null -> focusRow(reader, turns, text, recordIndex)
            group == "merchant" -> drillGroup(reader, turns, text, "merchant", size ?: DEFAULT_MERCHANT_LIMIT, ordinal)
            // 「第二个」没有说是哪类：按最近一张有行的卡取，同一轮多张都合适就问。
            bare != null -> focusBare(reader, turns, text, bare)
            // 只点了「那一类」却没说要几笔：口径会变，交给模型反问。
            else -> null
        }
    }

    /** 独立问句里的「哪家店」「商户有哪些」不是指代，只有明确指向才接管。 */
    private fun groupOf(text: String): String = when {
        GROUP_WORDS.containsMatchIn(text) -> "category"
        MERCHANT_REF.containsMatchIn(text) -> "merchant"
        else -> ""
    }

    private fun sizeOf(text: String): Int? {
        val match = SIZE_BEFORE.find(text) ?: SIZE_AFTER.find(text) ?: return null
        return num(match.groupValues[1])?.takeIf { it in 1..MAX_LIMIT }
    }

    private fun recordIndexOf(text: String): Int? =
        ROW_INDEX.find(text)?.groupValues?.get(1)?.let(::num)?.takeIf { it >= 1 }

    /** 「第二类/第二家」的行号：必须按原行取，不能悄悄落回第一行。 */
    private fun groupOrdinal(text: String): Int? =
        GROUP_ORDINAL.find(text)?.groupValues?.get(1)?.let(::num)?.takeIf { it >= 1 }

    /** 「第二个」没带名词，按最近一张有行的卡解析。 */
    private fun bareOrdinal(text: String): Int? =
        BARE_ORDINAL.find(text)?.groupValues?.get(1)?.let(::num)?.takeIf { it >= 1 }

    private fun amountWord(text: String): Boolean = listOf("最大", "最高", "最贵").any(text::contains)

    private fun num(text: String): Int? {
        text.toIntOrNull()?.let { return it }
        val digits = mapOf(
            '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        if (text == "十") return 10
        if (text.startsWith("十")) return 10 + (digits[text.getOrNull(1) ?: return null] ?: return null)
        if (text.endsWith("十")) return (digits[text.first()] ?: return null) * 10
        if ('十' in text) {
            val parts = text.split('十')
            return (digits[parts[0].firstOrNull()] ?: 1) * 10 + (parts.getOrNull(1)?.firstOrNull()?.let { digits[it] } ?: 0)
        }
        return if (text.length == 1) digits[text[0]] else null
    }

    // ---- 下钻 ----

    /** 从排行卡的一行继续查明细：分类取快照行名，范围、方向和其余筛选沿用原卡。 */
    private fun drillGroup(
        reader: Reader,
        turns: JSONArray,
        text: String,
        groupBy: String,
        size: Int,
        ordinal: Int?,
    ): JSONObject {
        val cards = newestCards(turns) { it.optString("kind") == "breakdown" && it.optString("groupBy") == groupBy }
        if (cards.isEmpty()) {
            return message(
                "needs_clarification",
                if (groupBy == "category") "上一轮没有可以沿用的分类排行。先问问「上周哪一类花得最多」吧。"
                else "上一轮没有可以沿用的商户排行。先问问「上周哪些店花得多」吧。",
            )
        }
        val rowsByCard = cards.map { it to (it.json.optJSONArray("rows") ?: JSONArray()) }
        val options = when {
            // 行号最明确：按原行取，越界就报错，不能悄悄换成别的行。
            ordinal != null -> rowsByCard.mapNotNull { (found, rows) ->
                val index = ordinal - 1
                rows.optJSONObject(index)?.let { Option(found, index, optionLabel(found.json, it), it) }
            }
            // 其次看问题里是否点到了某个名称。
            else -> rowsByCard.flatMap { (found, rows) ->
                (0 until rows.length()).mapNotNull { index ->
                    rows.optJSONObject(index)
                        ?.takeIf { it.optString("name").length >= 2 && text.contains(it.optString("name")) }
                        ?.let { Option(found, index, optionLabel(found.json, it), it) }
                }
            }
        }
        val chosen = when {
            options.size > 1 -> return choice(options, text)
            options.size == 1 -> options.single()
            ordinal != null -> return message("no_match", "上一张排行没有第 $ordinal 项，没法按它继续查。")
            // 「那一类/那家店」这类明确指代才用榜首那一行。
            else -> rowsByCard.filter { (_, rows) -> rows.length() > 0 }
                .map { (found, rows) -> Option(found, 0, optionLabel(found.json, rows.getJSONObject(0)), rows.getJSONObject(0)) }
                .let {
                    when {
                        it.size > 1 -> return choice(it, text)
                        it.size == 1 -> it.single()
                        else -> return message("no_match", "这张排行卡片是空的。")
                    }
                }
        }
        return followGroup(
            reader, chosen.found.json, groupBy, chosen.json, size,
            groupBy == "category" || amountWord(text),
        )
    }

    /** 用排行行名在快照范围里取明细；结果卡片和 carry 一起给出，下一问可以直接换范围。 */
    private fun followGroup(
        reader: Reader,
        card: JSONObject,
        groupBy: String,
        row: JSONObject,
        size: Int,
        byAmount: Boolean,
    ): JSONObject {
        val scope = scopeOf(card)
        val name = row.optString("name")
        if (name.isBlank()) return message("no_match", "这一行没有名称，没法按它继续查。")
        val limit = size.coerceIn(1, MAX_LIMIT)
        val sort = if (byAmount) "amount" else "latest"
        val args = argsOf(scope)
            .put("from", scope.optString("from")).put("through", scope.optString("through"))
            .put("sort", sort).put("limit", limit)
        if (groupBy == "category") args.put("category", name) else args.put("merchant", name)
        val result = reader.list(args)
        if (result.optString("status") != "ok") return passthrough(result)
        val listCard = result.getJSONObject("card")
        val carry = JSONObject(scope.toString())
            .put("from", listCard.optString("from")).put("through", listCard.optString("through"))
            .put("sort", sort).put("limit", limit).put("referenceKind", "list")
        if (groupBy == "category") carry.put("category", name) else carry.put("merchant", name)
        val explanation = explain(listCard, carry)
        return JSONObject().put("status", "ok")
            .put("explanation", explanation)
            .put("cards", JSONArray().put(inlineRecords(listCard, explanation)))
            .put("carry", carry)
    }

    /** 「第二笔」：沿用最近一张明细卡的行号；同一轮有多张明细都合适就先问。 */
    private fun focusRow(reader: Reader, turns: JSONArray, text: String, index: Int): JSONObject {
        val cards = newestCards(turns) { it.optString("kind") == "list" }
        if (cards.isEmpty()) {
            return message("needs_clarification", "上一轮没有可以沿用的明细，先查一次明细再点第几笔吧。")
        }
        val options = cards.mapNotNull { found ->
            found.json.optJSONArray("rows")?.optJSONObject(index - 1)
                ?.let { Option(found, index - 1, optionLabel(found.json, it), it) }
        }
        if (options.isEmpty()) {
            val listed = cards.first().json.optJSONArray("rows")?.length() ?: 0
            return message("needs_clarification", "上一张明细只列了 $listed 笔，看不出第 $index 笔是哪一条。")
        }
        if (options.size > 1) return choice(options, text)
        return focusRecord(reader, options.single().json)
    }

    /** 「第二个」没说是分类还是账单：取最近一张有行的卡，同一轮多张都合适就问。 */
    private fun focusBare(reader: Reader, turns: JSONArray, text: String, ordinal: Int): JSONObject {
        val cards = newestCards(turns) { (it.optJSONArray("rows")?.length() ?: 0) > 0 }
        if (cards.isEmpty()) return message("needs_clarification", "上一轮没有可以沿用的卡片，先说一句想看什么吧。")
        val options = cards.mapNotNull { found ->
            found.json.optJSONArray("rows")?.optJSONObject(ordinal - 1)
                ?.let { Option(found, ordinal - 1, optionLabel(found.json, it), it) }
        }
        if (options.isEmpty()) return message("needs_clarification", "上一张卡片没有第 $ordinal 项。")
        if (options.size > 1) return choice(options, text)
        val option = options.single()
        return when (option.found.json.optString("kind")) {
            "list" -> focusRecord(reader, option.json)
            "breakdown" -> {
                val groupBy = option.found.json.optString("groupBy").takeIf { it in setOf("category", "merchant") }
                    ?: return message("invalid_filter", "这张排行卡片不能按行继续查看。")
                followGroup(
                    reader, option.found.json, groupBy, option.json,
                    sizeOf(text) ?: DEFAULT_MERCHANT_LIMIT,
                    groupBy == "category" || amountWord(text),
                )
            }
            else -> message("invalid_filter", "这张卡片不能按行继续查看。")
        }
    }

    /**
     * 具体一笔的只读核对：UID 与 ID 必须同时对上。
     * 已删除或标识不符时说明现状，绝不用同一行号另指一笔。
     */
    private fun focusRecord(reader: Reader, row: JSONObject): JSONObject {
        val uid = row.optString("uid").takeIf { it.isNotBlank() && !row.isNull("uid") }
        val id = row.optLong("id", 0L)
        // 旧版本卡片没有账单标识，双校验做不了就不指。
        if (uid == null || id <= 0) {
            return message("no_match", "这张卡片保存时没有账单标识，没法确认是哪一笔。重新查一次明细后再点选就可以了。")
        }
        val current = reader.record(uid, id)
            ?: return message("no_match", "这笔原账单已经删除或标识对不上，没有再指向别的账单。")
        val changes = buildList {
            if (!row.isNull("amount") && !current.isNull("amount") && row.optLong("amount", -1L) != current.optLong("amount", -2L)) {
                add("原账单金额已变更：当时 ¥${money(row.optLong("amount"))}，现在 ¥${money(current.optLong("amount"))}")
            }
            val before = row.optString("state")
            val now = current.optString("state")
            if (before.isNotBlank() && now.isNotBlank() && before != now) {
                add("账单状态已变为${if (now == "REVIEW") "待确认" else "已入账"}")
            }
        }
        val boundary = if (changes.isEmpty()) "" else changes.joinToString("；") + "。"
        val name = current.optString("merchant").ifBlank { "未填写商户" }
        val amount = if (current.isNull("amount")) "金额待核实" else "¥${money(current.optLong("amount"))}"
        // 变动提示必须留在正文里：界面只重画账单行，不会替用户比对当时和现在的值。
        val explanation = "$boundary${day(current.optLong("occurredAt"))} $name $amount，已按原账单核对。"
        return JSONObject().put("status", "ok")
            .put("explanation", explanation)
            .put("cards", JSONArray().put(inlineRecords(recordCard(current), explanation)))
            .put("carry", recordCarry(current))
    }

    /** 明确点选的行：索引先校验，再由卡片类型决定下钻还是核对账单。 */
    private fun fromPick(reader: Reader, turns: JSONArray, text: String, picked: JSONObject): JSONObject {
        val turn = picked.optInt("turn", -1)
        val card = picked.optInt("card", -1)
        val row = picked.optInt("row", -1)
        val cardJson = cardAt(turns, turn, card)
            ?: return message("invalid_filter", "这条引用已经失效，请重新点选一行。")
        val rowJson = cardJson.optJSONArray("rows")?.optJSONObject(row)
            ?: return message("invalid_filter", "这一行已经不在原卡片里，请重新点选。")
        return when (cardJson.optString("kind")) {
            "list" -> focusRecord(reader, rowJson)
            "breakdown" -> {
                val groupBy = cardJson.optString("groupBy").takeIf { it in setOf("category", "merchant") }
                    ?: return message("invalid_filter", "这张排行卡片不能按行继续查看。")
                followGroup(
                    reader, cardJson, groupBy, rowJson,
                    sizeOf(text) ?: DEFAULT_MERCHANT_LIMIT,
                    groupBy == "category" || amountWord(text),
                )
            }
            else -> message("invalid_filter", "这张卡片不能按行继续查看。")
        }
    }

    // ---- 只换周期 ----

    /** 换周期只替换日期，分类、方向、排序和条数沿用上一问留下的 carry。 */
    private fun switchPeriod(reader: Reader, turns: JSONArray, text: String, period: String): JSONObject? {
        val previous = lastQueryTurn(turns)
        val carry = previous?.let(::carryOf)
            ?: return message("needs_clarification", "想换成哪段时间的哪一类账单？先说一句想看什么，我再按新时间重查。")
        val listCard = previous?.let(::lastListCard)
        // 拿不到原问的排序或条数就不接管，交回原有追问继承，避免换周期时口径漂移。
        val sort = carry.optString("sort").ifBlank { listCard?.optString("sort").orEmpty() }
            .takeIf { it == "amount" || it == "latest" }
            ?: return null
        val limit = carry.optInt("limit", 0).takeIf { it > 0 }
            ?: listCard?.optJSONArray("rows")?.length()?.takeIf { it > 0 }
            ?: return null
        val (from, through) = reader.period(period)
        val args = argsOf(carry)
            .put("from", from.toString()).put("through", through.toString())
            .put("sort", sort).put("limit", limit.coerceIn(1, MAX_LIMIT))
        val result = reader.list(args)
        if (result.optString("status") != "ok") return passthrough(result)
        val card = result.getJSONObject("card")
        val next = JSONObject(carry.toString())
            .put("from", card.optString("from")).put("through", card.optString("through"))
            .put("sort", sort).put("limit", limit)
        val periodText = PERIODS.entries.first { it.value == period }.key
        val explanation = explain(card, next, periodText)
        return JSONObject().put("status", "ok")
            .put("explanation", explanation)
            .put("cards", JSONArray().put(inlineRecords(card, explanation)))
            .put("carry", next)
    }

    // ---- 会话快照 ----

    private class Found(val turn: Int, val card: Int, val json: JSONObject)

    /** 一个可选项：指向某轮某卡某行，标签只在本机展示。 */
    private class Option(val found: Found, val row: Int, val label: String, val json: JSONObject)

    private fun cardAt(turns: JSONArray, turn: Int, card: Int): JSONObject? {
        if (turn < 0 || card < 0) return null
        return turns.optJSONObject(turn)?.takeIf { it.optString("state") == "completed" }?.optJSONArray("cards")?.optJSONObject(card)
    }

    /** 最近一轮里语义匹配的全部卡片；同一轮有多张都合适时由调用方发起选择。 */
    private fun newestCards(turns: JSONArray, match: (JSONObject) -> Boolean): List<Found> {
        for (t in turns.length() - 1 downTo 0) {
            val turn = turns.optJSONObject(t) ?: continue
            if (turn.optString("state") != "completed") continue
            val cards = turn.optJSONArray("cards") ?: continue
            val hits = (0 until cards.length()).mapNotNull { c ->
                cards.optJSONObject(c)?.takeIf(match)?.let { Found(t, c, it) }
            }
            if (hits.isNotEmpty()) return hits
        }
        return emptyList()
    }

    /** 选项标签只用卡片里已有的事实，方便用户认出是哪一个。 */
    private fun optionLabel(card: JSONObject, row: JSONObject): String = if (card.optString("kind") == "list") {
        "${row.optString("merchant").ifBlank { "未填写商户" }} · ${day(row.optLong("occurredAt"))}"
    } else {
        val name = row.optString("name")
        val count = row.optLong("count", 0L)
        if (count > 0) "$name（$count 笔）" else name
    }

    /** 卡片展示时的范围与筛选；旧卡没有 detail.carry 时退回卡片自身的日期和方向。 */
    private fun scopeOf(card: JSONObject): JSONObject {
        val carry = card.optJSONObject("detail")?.optJSONObject("carry")
        return JSONObject().apply {
            put("from", carry?.optString("from").orEmpty().ifBlank { card.optString("from") })
            put("through", carry?.optString("through").orEmpty().ifBlank { card.optString("through") })
            put("direction", carry?.optString("direction").orEmpty().ifBlank { card.optString("direction") })
            for (key in CARRY_KEYS) {
                if (carry != null && carry.has(key) && !carry.isNull(key)) put(key, carry.get(key))
            }
        }
    }

    /** 把快照范围还原成工具参数；只走白名单键，未知字段不会进入查询。 */
    private fun argsOf(scope: JSONObject): JSONObject = JSONObject().apply {
        put("from", scope.optString("from"))
        put("through", scope.optString("through"))
        val direction = scope.optString("direction")
        if (direction.isNotBlank()) put("direction", direction)
        for (key in CARRY_KEYS) if (scope.has(key) && !scope.isNull(key)) put(key, scope.get(key))
    }

    /** 最近一轮带查询条件的已完成轮次；继承条件和被引用的卡片必须来自同一轮。 */
    private fun lastQueryTurn(turns: JSONArray): JSONObject? {
        for (i in turns.length() - 1 downTo 0) {
            val turn = turns.optJSONObject(i) ?: continue
            if (turn.optString("state") != "completed") continue
            if (carryOf(turn) != null) return turn
        }
        return null
    }

    /** 轮次里存的 carry；旧会话没有该字段时回退到卡片里的 carry，与 Controller 的规则一致。 */
    private fun carryOf(turn: JSONObject): JSONObject? {
        turn.optJSONObject("carry")?.takeIf { it.length() > 0 }?.let { return JSONObject(it.toString()) }
        val cards = turn.optJSONArray("cards") ?: return null
        for (i in cards.length() - 1 downTo 0) {
            cards.optJSONObject(i)?.optJSONObject("detail")?.optJSONObject("carry")
                ?.let { return JSONObject(it.toString()) }
        }
        return null
    }

    private fun lastListCard(turn: JSONObject): JSONObject? {
        val cards = turn.optJSONArray("cards") ?: return null
        for (i in cards.length() - 1 downTo 0) {
            cards.optJSONObject(i)?.takeIf { it.optString("kind") == "list" }?.let { return it }
        }
        return null
    }

    // ---- 结果包装 ----

    private fun message(status: String, text: String): JSONObject = JSONObject()
        .put("status", status).put("explanation", text)
        .put("cards", JSONArray()).put("carry", JSONObject.NULL)

    /** 本机查询的失败原因直接带给用户，不换成笼统文案。 */
    private fun passthrough(result: JSONObject): JSONObject = JSONObject()
        .put("status", result.optString("status").takeIf { it in STATUSES } ?: "unavailable")
        .put("explanation", result.optString("message").ifBlank { "这段时间没有符合条件的账单。" })
        .put("cards", JSONArray()).put("carry", JSONObject.NULL)

    /**
     * 多个同样合理的对象：给出带名称的选项和 `refs`（与 candidates 一一对应的 picked），
     * 并回带原问题；用户选中后由调用方按 `refs[i]` 继续。
     */
    private fun choice(options: List<Option>, question: String): JSONObject {
        val candidates = JSONArray()
        val refs = JSONArray()
        for ((index, option) in options.withIndex()) {
            val card = option.found.json
            val range = listOf(card.optString("from"), card.optString("through")).filter(String::isNotBlank).distinct().joinToString(" 至 ")
            candidates.put("${index + 1}. ${option.label}" + if (range.isBlank()) "" else " · $range")
            refs.put(JSONObject().put("turn", option.found.turn).put("card", option.found.card).put("row", option.row))
        }
        return JSONObject().put("status", "needs_clarification")
            .put("explanation", "这一句提到了不止一个对象，选一个我就按原范围继续。")
            .put("cards", JSONArray())
            .put("choice", JSONObject().put("field", "reference")
                .put("candidates", candidates).put("refs", refs).put("question", question))
            .put("carry", JSONObject.NULL)
    }

    /** 点选到的这一笔自成一行的明细卡，点开依据和继续追问都用这份范围。 */
    private fun recordCard(row: JSONObject): JSONObject {
        val carry = recordCarry(row)
        return JSONObject().put("kind", "list").put("sort", "latest")
            .put("from", carry.getString("from")).put("through", carry.getString("through"))
            .put("filters", JSONArray().put(JSONObject().put("label", "账单")
                .put("value", row.optString("merchant").ifBlank { "未填写商户" })))
            .put("calculatedAt", System.currentTimeMillis())
            .put("rows", JSONArray().put(JSONObject(row.toString())))
            .put("count", 1)
            .put("detail", recordDetail(row, carry))
    }

    /** 明细弹层复用统计页字段；分类取一级分类，才能在报告里按同一口径筛选。 */
    private fun recordDetail(row: JSONObject, carry: JSONObject): JSONObject = JSONObject()
        .put("from", carry.getString("from")).put("through", carry.getString("through"))
        .put("direction", row.optString("direction").takeIf { it in setOf("EXPENSE", "INCOME") } ?: "EXPENSE")
        .put("category", row.optString("category").substringBefore('/').takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        .put("merchant", row.optString("merchant").takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        .put("keyword", JSONObject.NULL).put("accountUid", JSONObject.NULL)
        .put("amountMin", JSONObject.NULL).put("amountMax", JSONObject.NULL)
        .put("tags", JSONArray()).put("reimbursement", "").put("refund", "")
        .put("exclude", JSONArray())
        .put("state", if (row.optString("state") == "REVIEW") "review" else "posted")
        .put("carry", carry)

    private fun recordCarry(row: JSONObject): JSONObject {
        val millis = row.optLong("occurredAt", 0L)
        val date = if (millis > 0) Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate().toString() else ""
        return JSONObject().put("from", date).put("through", date)
            .put("direction", row.optString("direction").lowercase())
            .put("category", row.optString("category")).put("merchant", row.optString("merchant"))
            .put("keyword", "").put("account", "")
            .put("amountMin", JSONObject.NULL).put("amountMax", JSONObject.NULL)
            .put("tags", JSONArray()).put("reimbursement", "").put("refund", "").put("exclude", JSONArray())
            .put("state", if (row.optString("state") == "REVIEW") "review" else "")
            .put("sort", "latest").put("limit", 1).put("referenceKind", "record")
    }

    /**
     * 正文只给一句结论；逐笔金额、商户和日期由界面把账单行直接排出来，日期范围在明细块里。
     * 这里仍只写本机查到的行（不合计、不再外发）：正文进会话文件，卡片才进页面。
     */
    private fun explain(card: JSONObject, carry: JSONObject, newPeriod: String = ""): String {
        val rows = card.optJSONArray("rows") ?: JSONArray()
        val listed = rows.length()
        if (listed == 0) return "这段时间没有符合条件的账单。"
        // 方向优先取快照里生效的筛选，旧卡没有 carry.direction 时退回卡片自身的收支方向。
        val direction = carry.optString("direction").ifBlank { card.optString("direction") }.lowercase()
        // 名称只取快照里展示过的分类末级或商户名，不新造说法。
        val scope = when {
            carry.optString("category").isNotBlank() -> "「${carry.getString("category").substringAfterLast('/')}」里，"
            carry.optString("merchant").isNotBlank() -> "在「${carry.getString("merchant")}」，"
            else -> ""
        }
        val count = when (listed) {
            1 -> "这一笔"
            2 -> "这两笔"
            else -> "这几笔"
        }
        // 未填写金额与真实的 0 元分开算：两者都不能当作「花得最少」。
        val amounts = (0 until listed).map { rows.getJSONObject(it).opt("amount") as? Number }
        val known = amounts.mapNotNull { it?.toLong() }
        // 收支方向必须说清楚：收入说「进账」，支出说「花」，两者都查时只说金额。
        val rank = when (direction) {
            "income" -> "进账最多"
            "expense" -> "花得最多"
            else -> "金额最多"
        }
        val asked = carry.optInt("limit", listed)
        val lead = when {
            known.isEmpty() -> "${scope}${count}金额还没填上"
            known.all { it == 0L } -> "${scope}${if (listed == known.size) count else "填了金额的账单"}记成了 0 元"
            listed == 1 && asked > 1 -> "${scope}只查到这一笔"
            card.optString("sort") != "amount" -> "${scope}最近的是$count"
            newPeriod.isNotEmpty() -> "${newPeriod}${scope.removeSuffix("，")}${rank}的是$count"
            else -> "${scope}${count}$rank"
        }
        val refunded = carry.optString("refund") == "any" || (0 until listed).any { rows.getJSONObject(it).has("refunded") }
        val notes = buildList {
            // 少于要看的条数时点明样本，避免把这几笔当完整范围。
            if (listed > 1 && asked > listed) add("只查到 $listed 笔")
            val unknown = listed - known.size
            if (unknown > 0 && known.isNotEmpty()) add("其中 $unknown 笔金额待核实")
            if (refunded) add("含退款账单")
        }
        return lead + if (notes.isEmpty()) "。" else "（${notes.joinToString("，")}）。"
    }

    /**
     * 短正文的明细卡带上固定的本机展示标记，页面据此把账单行直接排出来；
     * 旧卡片和行标识不全的卡片保持原样，仍按整卡展示、点开再核对。
     */
    private fun inlineRecords(card: JSONObject, explanation: String): JSONObject {
        val rows = card.optJSONArray("rows") ?: return card
        val usable = rows.length() in 1..MAX_LIMIT && (0 until rows.length()).all { index ->
            val row = rows.optJSONObject(index) ?: return@all false
            row.optLong("id", 0L) > 0L && !row.isNull("uid") && row.optString("uid").isNotBlank()
        }
        // 只给单行短说明打标；长正文由整卡承载，避免界面里出现两段重复说明。
        if (usable && explanation.isNotBlank() && explanation.length <= SHORT_EXPLANATION_MAX &&
            '\n' !in explanation
        ) card.put("presentation", "inlineRecords")
        return card
    }

    /** 分转元，仅用于本机正文。 */
    private fun money(cents: Long): String {
        val absolute = kotlin.math.abs(cents)
        return "${if (cents < 0) "−" else ""}%d.%02d".format(absolute / 100, absolute % 100)
    }

    private fun day(millis: Long): String {
        if (millis <= 0) return ""
        val date = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()
        return "${date.monthValue}月${date.dayOfMonth}日"
    }

    // 明细最多 20 条，与 ledger_list 的 limit 上限一致。
    private const val MAX_LIMIT = 20
    // 「那家店」没说要几笔时的默认条数。
    private const val DEFAULT_MERCHANT_LIMIT = 5
    // 「那一类」没说要几笔时仍按金额取前几笔。
    private const val DEFAULT_GROUP_LIMIT = 5
    // 内联明细卡要求正文是短结论，超过这个长度就仍按整卡展示。
    private const val SHORT_EXPLANATION_MAX = 80

    private val STATUSES = setOf("ok", "no_match", "invalid_filter", "needs_clarification", "unsupported", "unavailable")

    /** 与详情卡 carry 一致的键；只从这里取条件，避免任意字段进入查询。 */
    private val CARRY_KEYS = listOf(
        "category", "merchant", "keyword", "account", "amountMin", "amountMax",
        "tags", "reimbursement", "refund", "exclude", "state",
    )

    /** 按长度从长到短匹配，避免「上月」「本月」先命中。 */
    private val PERIODS = linkedMapOf(
        "上个月" to "last_month", "这个月" to "this_month", "这季度" to "this_quarter",
        "本季度" to "this_quarter", "上季度" to "last_quarter", "昨天" to "yesterday",
        "上周" to "last_week", "本周" to "this_week", "这周" to "this_week",
        "上月" to "last_month", "本月" to "this_month", "今天" to "today",
        "今年" to "this_year", "去年" to "last_year",
    )

    private val GROUP_WORDS = Regex(
        "(?:那|这|该|哪)(?:一)?(?:类|项|个大类|个分类)" +
            "|第\\s*(?:[0-9]{1,3}|[一二三四五六七八九十]{1,3})\\s*(?:类|名|项)" +
            "|排行第一|排名第一|第一大类",
    )

    /** 只有明确的指代才算引用；「最近常去的商户」「哪家店花最多」是独立问句。 */
    private val MERCHANT_REF = Regex(
        "(?:那|这|该|前)(?:一)?(?:家|个)?(?:店|商户|商家)" +
            "|(?:那|这|该|前)(?:一)?家" +
            "|第\\s*(?:[0-9]{1,3}|[一二三四五六七八九十]{1,3})\\s*(?:家|店)" +
            "|(?:刚才|上面|前面|刚说)的?(?:那家|那个)?(?:商户|商家|店)",
    )

    /** 「第二类/第二家/第二项」的行号；必须按原行取，不能落回第一行。 */
    private val GROUP_ORDINAL = Regex("第\\s*([0-9]{1,3}|[一二三四五六七八九十]{1,3})\\s*(?:类|名|项|家|店)")

    /** 不带名词的「第二个」。 */
    private val BARE_ORDINAL = Regex("第\\s*([0-9]{1,2}|[一二三四五六七八九十]{1,3})\\s*个")

    private val SIZE_BEFORE = Regex(
        "(?:金额最大|金额最高|最大|最高|最贵)的?(?:那|这)?\\s*([0-9]{1,3}|[一两二三四五六七八九十]{1,3})\\s*(?:笔|条)",
    )

    private val SIZE_AFTER = Regex(
        "([0-9]{1,3}|[一两二三四五六七八九十]{1,3})\\s*(?:笔|条)\\s*(?:里)?(?:金额最大|金额最高|最大|最高|最贵)",
    )

    private val ROW_INDEX = Regex("第\\s*([0-9]{1,2}|[一二三四五六七八九十]{1,3})\\s*(?:笔|条|行)")
}
