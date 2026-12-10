package net.ankio.ledger.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 会话、轮次和本地卡片快照的本机存储。整份会话一个 JSON 文件，
 * 版本号便于以后迁移；删除会话时卡片与回放上下文一并删除。
 */
class AssistantSessionStore(context: Context) {
    private val directory = File(context.applicationContext.filesDir, "assistant").apply { mkdirs() }
    // 并发读写下的小缓存，避免每次列表都解析全部文件。
    private val cache = ConcurrentHashMap<String, JSONObject>()

    fun sessions(): List<JSONObject> = directory.listFiles { file -> file.extension == "json" }
        .orEmpty()
        .mapNotNull { file -> read(file.nameWithoutExtension) }
        .sortedByDescending { it.optLong("updatedAt", 0) }
        .map { session ->
            JSONObject()
                .put("id", session.getString("id"))
                .put("title", session.optString("title"))
                .put("createdAt", session.optLong("createdAt"))
                .put("updatedAt", session.optLong("updatedAt"))
                .put("running", session.optJSONArray("turns")?.let { turns ->
                    (0 until turns.length()).any { turns.optJSONObject(it)?.optString("state") == "running" }
                } ?: false)
        }

    @Synchronized fun create(title: String = ""): JSONObject {
        val now = System.currentTimeMillis()
        val session = JSONObject()
            .put("version", VERSION)
            .put("id", UUID.randomUUID().toString())
            .put("title", title.take(TITLE_MAX))
            .put("createdAt", now)
            .put("updatedAt", now)
            .put("turns", JSONArray())
        write(session)
        return session
    }

    fun load(id: String): JSONObject? = read(id)

    /** 运行中轮次先落盘，进程被杀后可恢复为「已中断」。 */
    @Synchronized fun startTurn(id: String, question: String): Int {
        val session = read(id) ?: return -1
        val turns = session.getJSONArray("turns")
        val index = turns.length()
        turns.put(JSONObject()
            .put("question", question)
            .put("state", "running")
            .put("createdAt", System.currentTimeMillis()))
        if (session.optString("title").isBlank()) session.put("title", question.take(TITLE_MAX))
        session.put("updatedAt", System.currentTimeMillis())
        write(session)
        return index
    }

    @Synchronized fun finishTurn(id: String, index: Int, turn: JSONObject) {
        val session = read(id) ?: return
        val turns = session.getJSONArray("turns")
        if (index !in 0 until turns.length()) return
        turns.put(index, turn)
        session.put("updatedAt", System.currentTimeMillis())
        write(session)
    }

    /** 工具一返回就把卡片写进运行中的轮次，解释还在生成时卡片已经可见。 */
    @Synchronized fun cardsTurn(id: String, index: Int, cards: JSONArray) {
        val session = read(id) ?: return
        val turn = session.getJSONArray("turns").optJSONObject(index) ?: return
        if (turn.optString("state") != "running") return
        turn.put("cards", cards)
        session.put("updatedAt", System.currentTimeMillis())
        write(session)
    }

    /** 流式文本先写进当前运行中的轮次，页面轮询时就能逐字出现。 */
    @Synchronized fun streamTurn(id: String, index: Int, explanation: String) {        val session = read(id) ?: return
        val turn = session.getJSONArray("turns").optJSONObject(index) ?: return
        // 已结束或已中断的轮次不再接受晚到的增量。
        if (turn.optString("state") != "running") return
        turn.put("explanation", explanation)
        session.put("updatedAt", System.currentTimeMillis())
        write(session)
    }

    /** 会话摘要：已摘要的旧轮次不再逐条回放，只保留这段要点。 */
    @Synchronized fun setSummary(id: String, summary: String, through: Int, destination: String, expectedThrough: Int) {
        val session = read(id) ?: return
        val previous = if (session.optString("summaryDestination") == destination) session.optInt("summaryThrough") else 0
        if (previous != expectedThrough) return
        session.put("summaryDestination", destination)
        session.put("summary", summary)
        session.put("summaryThrough", through)
        session.put("updatedAt", System.currentTimeMillis())
        write(session)
    }

    /** 用户手动改名；空标题由调用方拦截，过长的按抽屉宽度截断。 */
    @Synchronized fun rename(id: String, title: String): Boolean {
        val session = read(id) ?: return false
        session.put("title", title.trim().take(TITLE_MAX))
        session.put("updatedAt", System.currentTimeMillis())
        write(session)
        return true
    }

    @Synchronized fun delete(id: String) {
        cache.remove(id)
        file(id).delete()
    }

    /** 清空全部会话，卡片与回放上下文在同一个文件里一起删除。 */
    @Synchronized fun clear() {
        cache.clear()
        directory.listFiles()?.forEach { it.delete() }
    }

    /** 上次进程在运行中被终止：按轮次标记为已中断，用户可手动重试。 */
    @Synchronized fun recoverInterrupted() {
        for (file in directory.listFiles { f -> f.extension == "json" }.orEmpty()) {
            val session = read(file.nameWithoutExtension) ?: continue
            val turns = session.optJSONArray("turns") ?: continue
            var changed = false
            for (i in 0 until turns.length()) {
                val turn = turns.optJSONObject(i) ?: continue
                if (turn.optString("state") == "running") {
                    turn.put("state", "interrupted")
                    changed = true
                }
            }
            if (changed) write(session)
        }
    }

    private fun file(id: String): File {
        require(SAFE_ID.matches(id)) { "会话标识无效" }
        return File(directory, "$id.json")
    }

    private fun read(id: String): JSONObject? {
        cache[id]?.takeIf { it.optInt("version", 0) == VERSION }?.let { return JSONObject(it.toString()) }
        val file = runCatching { file(id) }.getOrNull() ?: return null
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText()) }
            .getOrNull()
            ?.takeIf { it.optInt("version", 0) == VERSION }
            ?.also { cache[id] = JSONObject(it.toString()) }
            ?: null
    }

    private fun write(session: JSONObject) {
        val id = session.getString("id")
        val file = file(id)
        // 先写临时文件再改名，避免写入中断留下半份 JSON。
        val temp = File(directory, "$id.tmp")
        temp.writeText(session.toString())
        if (!temp.renameTo(file)) {
            file.writeText(session.toString())
            temp.delete()
        }
        cache[id] = JSONObject(session.toString())
    }

    private companion object {
        const val VERSION = 1
        // 抽屉列表一行大约放得下 20 个汉字，留一点余量后靠省略号收尾。
        const val TITLE_MAX = 24
        val SAFE_ID = Regex("[A-Za-z0-9-]{8,64}")
    }
}
