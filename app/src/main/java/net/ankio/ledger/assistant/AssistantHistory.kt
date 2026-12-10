package net.ankio.ledger.assistant

import org.json.JSONArray
import org.json.JSONObject

/** 历史只提供理解追问需要的线索。本轮原话授权不延续到回放、自动摘要或新服务商。 */
internal object AssistantHistory {
    private const val CHAR_BUDGET = 8000
    private val statuses = setOf("ok", "failed", "unsupported", "no_match", "needs_clarification", "invalid_filter", "unavailable")

    fun summary(session: JSONObject, destination: String): String? =
        session.optString("summary").takeIf { it.isNotBlank() && session.optString("summaryDestination") == destination }

    private fun through(session: JSONObject, destination: String): Int =
        if (summary(session, destination) == null) 0 else session.optInt("summaryThrough").coerceAtLeast(0)

    private fun question(turn: JSONObject?, destination: String): String? = turn?.takeIf {
        it.optString("source") == "typed" && it.optString("destination") == destination &&
            it.optString("state") == "completed"
    }?.optString("question")?.takeIf { it.isNotBlank() }

    /** 遮盖标记仅在原运行中可还原，跨轮用普通占位文字，绝不持久化可逆映射。 */
    private fun safeHint(redaction: AssistantRedaction, text: String): String =
        privateMarker.replace(redaction.mask(redaction.maskHistory(text)), "［已省略］")

    private val privateMarker = Regex("\\[\\[private_[A-Za-z0-9_]+]]")

    fun replay(session: JSONObject, destination: String): List<Pair<String, String>> {
        val turns = session.optJSONArray("turns") ?: return emptyList()
        val kept = ArrayDeque<Pair<String, String>>()
        var used = 0
        AssistantRedaction().use { redaction ->
            for (i in turns.length() - 1 downTo through(session, destination)) {
                val turn = turns.optJSONObject(i) ?: continue
                val q = question(turn, destination) ?: continue
                used += q.length
                if (used > CHAR_BUDGET) break
                val status = turn.optString("status").takeIf { it in statuses } ?: "ok"
                kept.addFirst(safeHint(redaction, q) to status)
            }
        }
        return kept.toList()
    }

    class Batch(val start: Int, val end: Int, private val hints: String) {
        fun body(model: String) = JSONObject().put("model", model).put("temperature", 0).put("messages", JSONArray()
            .put(JSONObject().put("role", "system").put("content", "把查账线索压成三条以内，保留相对时间和口径，勿猜测被省略的内容。"))
            .put(JSONObject().put("role", "user").put("content", hints))).also(AssistantOutbound::validate)
    }

    fun compaction(session: JSONObject, destination: String, minChars: Int = CHAR_BUDGET): Batch? {
        val turns = session.optJSONArray("turns") ?: return null
        val start = through(session, destination)
        val pending = (start until turns.length()).mapNotNull { i ->
            question(turns.optJSONObject(i), destination)?.let { i to it }
        }
        if (pending.isEmpty() || pending.sumOf { it.second.length } <= minChars) return null
        val batch = pending.take(maxOf(1, pending.size / 2))
        val hints = AssistantRedaction().use { redaction -> buildString {
            summary(session, destination)?.let { appendLine(safeHint(redaction, it)) }
            batch.forEach { (_, text) -> appendLine(safeHint(redaction, text)) }
        } }
        // 索引按原始回合计数；其他服务商、卡片动作和中断轮次可能夹在中间。
        return Batch(start, batch.last().first + 1, hints)
    }

    fun sanitizeSummary(text: String): String = AssistantRedaction().use { safeHint(it, text.take(600)) }
}
