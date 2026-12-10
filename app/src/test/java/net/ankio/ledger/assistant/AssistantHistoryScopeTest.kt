package net.ankio.ledger.assistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AssistantHistoryScopeTest {
    private val service = "https://old.invalid/v1"
    private fun turn(original: String, scope: String? = service) = JSONObject()
        .put("question", original).put("source", "typed").put("state", "completed").put("status", "ok").put("destination", scope)
        .put("explanation", "旧回答里出现合成商户和 76543.21")
        .put("cards", JSONArray().put(JSONObject().put("note", "虚构备注暗号")))

    @Test fun replayAndCompressionOnlyUseThisDestinationsApprovedQuestionHints() {
        val session = JSONObject().put("turns", JSONArray()
            .put(turn("旧版私人问题", null))
            .put(turn("上周合成商户消费 76543.21 元"))
            .put(turn("2001 年 5 月退款", "https://other.invalid/v1"))
            .put(turn("候选里的私人店名").put("source", "action"))
            .put(turn("上周咖啡 23 元，银行卡号 87654321098", service)))
        val history = AssistantHistory.replay(session, service)
        assertEquals(2, history.size)
        val payload = AssistantHistory.compaction(session, service, minChars = 0)!!.body("fake").toString()
        val sent = history.toString() + payload
        assertTrue(sent.contains("上周"))
        listOf("旧版私人问题", "合成商户", "76543", "23", "2001", "退款", "私人店名", "虚构备注暗号", "旧回答").forEach {
            assertFalse("历史包含不必要字段 $it", sent.contains(it))
        }
        assertNull(AssistantHistory.compaction(session, "https://new.invalid", minChars = 0))
    }

    @Test fun compactionBoundsTheActualPayloadAndAdvancesOnlyIncludedTurns() {
        val turns = JSONArray().apply { repeat(120) { put(turn("上周餐饮".repeat(122))) } }
        val session = JSONObject().put("turns", turns)
        val first = AssistantHistory.compaction(session, service)!!
        val content = first.body("fake").getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(content.length <= 8000)
        assertEquals(first.end, content.lineSequence().count(String::isNotBlank))
        assertTrue(first.end in 1 until 60)
        session.put("summaryDestination", service).put("summaryThrough", first.end).put("summary", "上周餐饮")
        assertEquals(first.end, AssistantHistory.compaction(session, service)!!.start)
    }

    @Test fun legacyAndOtherDestinationSummariesCannotBeReplayed() {
        val session = JSONObject().put("summary", "旧摘要金额 76543.21").put("summaryThrough", 4)
        assertNull(AssistantHistory.summary(session, service))
        session.put("summaryDestination", service)
        assertNotNull(AssistantHistory.summary(session, service))
        assertNull(AssistantHistory.summary(session, "https://other.invalid"))
    }
}
