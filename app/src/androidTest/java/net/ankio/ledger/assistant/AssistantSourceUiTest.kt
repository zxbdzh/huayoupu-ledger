package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.WebUiProbe
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class AssistantSourceUiTest {
    /** 只有输入框发送算用户手输原文；例句、卡片追问和重试都必须按生成来源记录。 */
    @Test
    fun typedAndGeneratedQuestionsKeepTheirSource() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val priorSessions = assistant.sessions.sessions().map { it.getString("id") }.toSet()
        val session = assistant.sessions.create("来源验收").getString("id")
        try {
            // 受控传输：只有「离线重试这一问」失败，其余请求都直接给出文字。
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    val messages = body.getJSONArray("messages")
                    // 取最后一条 user 消息，判断这一问是否需要模拟断网。
                    val question = (messages.length() - 1 downTo 0).asSequence()
                        .mapNotNull { messages.getJSONObject(it).takeIf { message -> message.optString("role") == "user" } }
                        .map { message -> message.optString("content") }
                        .firstOrNull().orEmpty()
                    if (question.contains("离线重试这一问")) throw java.io.IOException("synthetic offline")
                    return JSONObject().put("choices", JSONArray().put(
                        JSONObject().put("message", JSONObject().put("content", "好的。"))))
                }
            }
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0,
                if (priorVision.hasApiKey) null else "synthetic-test-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                fun turnAt(index: Int): JSONObject =
                    requireNotNull(assistant.sessions.load(session)).getJSONArray("turns").getJSONObject(index)

                // 首页复盘例句渲染出来后点选：不是用户手输原文。
                web.await("document.querySelector('.asst-empty .asst-identity img')?.naturalWidth > 0")
                assertEquals("小谱", web.text("document.querySelector('.asst-empty .asst-identity').textContent"))
                val suggestion = web.text("document.querySelector('.asst-empty [data-q]').textContent")
                web.run("document.querySelector('.asst-empty [data-q]').click()")
                web.await("document.querySelectorAll('.asst-turn').length===1 && !document.getElementById('asst-send').disabled", 20_000)
                val generated = turnAt(0)
                assertEquals(suggestion, generated.optString("question"))
                assertEquals("首页例句应标记为生成问句", "action", generated.optString("source"))

                // 输入框发送才是这一轮的用户手输原文。
                web.run("document.getElementById('asst-question').value='本月花了多少';document.getElementById('asst-send').click()")
                web.await("document.querySelectorAll('.asst-turn').length===2 && !document.getElementById('asst-send').disabled", 20_000)
                assertEquals("手输问句才是本轮原文", "typed", turnAt(1).optString("source"))

                // 失败轮的重试沿用旧问句，但不能把旧文字伪装成这一轮手输。
                web.run("document.getElementById('asst-question').value='离线重试这一问';document.getElementById('asst-send').click()")
                web.await("document.querySelectorAll('.asst-turn').length===3 && document.querySelector('[data-retry-turn]') && !document.getElementById('asst-send').disabled", 20_000)
                assertEquals("failed", turnAt(2).optString("state"))
                web.run("document.querySelector('[data-retry-turn]').click()")
                web.await("document.querySelectorAll('.asst-turn').length===4 && !document.getElementById('asst-send').disabled", 20_000)
                val retried = turnAt(3)
                assertEquals("离线重试这一问", retried.optString("question"))
                assertEquals("重试旧问句必须按生成来源记录", "action", retried.optString("source"))
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.sessions().map { it.getString("id") }.filterNot { it in priorSessions }
                .forEach(assistant.sessions::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (!priorVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, summaryConsent = priorAssistant.summaryConsent,
                rawQuestionConsent = priorAssistant.rawQuestionConsent)
            app.changed()
        }
    }

    /**
     * 卡行选择与打开原账单都按原始 turn.cards/rows 下标工作；
     * 报告卡夹在中间时不能把明细行错指到别的卡，删除后的旧卡也不得悄悄指向新记录。
     */
    @Test
    fun cardRowsPickContinueAndOpenOriginalRecordWithStaleGuard() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorSessions = assistant.sessions.sessions().map { it.getString("id") }.toSet()
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("旧卡验收").getString("id")
        val tag = "旧卡验收${System.nanoTime().toString().takeLast(8)}"
        val at = LocalDate.of(2024, 3, 15).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val savedRecord = app.store.saveEdited(LedgerRecord(
            capture = Capture(Source.MANUAL, "assistant-source-ui-test", "", at),
            bill = ParsedBill(4500, Direction.EXPENSE, "合成旧卡商户", "餐饮", at, null, true, "", true),
            state = RecordState.POSTED, tags = listOf(tag),
        ))
        // 卡行同时保存 uid 与 id，原生层核对时才不会把旧行指向别的一笔。
        val recordId = savedRecord.id
        ids += recordId
        try {
            // 卡片顺序：排行(0)、报告(1)、明细(2)。页面按类型重排后，明细仍必须是原始下标 2。
            val breakdown = JSONObject().put("kind", "breakdown").put("groupBy", "category")
                .put("direction", "EXPENSE").put("from", "2024-03-01").put("through", "2024-03-31")
                .put("filters", JSONArray().put(JSONObject().put("label", "日期").put("value", "2024-03-01 至 2024-03-31")))
                .put("rows", JSONArray().put(JSONObject().put("name", "餐饮").put("amount", 4500).put("count", 1)))
                .put("detail", JSONObject().put("from", "2024-03-01").put("through", "2024-03-31").put("direction", "EXPENSE"))
            val report = JSONObject().put("kind", "report").put("direction", "EXPENSE")
                .put("from", "2024-03-01").put("through", "2024-03-31")
                .put("current", 4500).put("count", 1).put("base", JSONObject.NULL)
                .put("filters", JSONArray()).put("rows", JSONArray())
                .put("detail", JSONObject().put("from", "2024-03-01").put("through", "2024-03-31").put("direction", "EXPENSE"))
            val list = JSONObject().put("kind", "list").put("sort", "latest")
                .put("from", "2024-03-01").put("through", "2024-03-31")
                .put("filters", JSONArray().put(JSONObject().put("label", "日期").put("value", "2024-03-01 至 2024-03-31")))
                .put("rows", JSONArray().put(JSONObject().put("id", recordId).put("uid", savedRecord.uid).put("merchant", "合成旧卡商户")
                    .put("category", "餐饮").put("amount", 4500).put("direction", "EXPENSE").put("occurredAt", at)))
                .put("detail", JSONObject().put("from", "2024-03-01").put("through", "2024-03-31").put("direction", "EXPENSE"))
            val index = assistant.sessions.startTurn(session, "旧卡演示")
            assistant.sessions.finishTurn(session, index, JSONObject()
                .put("question", "旧卡演示").put("state", "completed").put("status", "ok")
                .put("explanation", "下面是旧卡。")
                .put("cards", JSONArray().put(breakdown).put(report).put(list))
                .put("tools", JSONArray())
                .put("createdAt", System.currentTimeMillis()))
            assistant.showSession(session)
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0,
                if (priorVision.hasApiKey) null else "synthetic-test-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("document.querySelector('.asst-stats-toggle')")
                web.run("document.querySelector('.asst-stats-toggle').click()")
                web.await("!document.querySelector('.asst-stats-body').hidden")
                val pick = "document.querySelectorAll('.asst-stats-body .asst-row-pick')"
                assertEquals("排行卡与明细卡各一行可选", "2", web.value("$pick.length"))
                // 屏幕使用短按钮。生成的问题仍带原卡的范围，或明确指向当轮的排行。
                val follow = "document.querySelectorAll('.asst-follow [data-q]')"
                assertEquals("看看最多的两笔", web.text("$follow[0].textContent"))
                assertEquals("那一类最大的两笔呢？", web.text("$follow[0].dataset.q"))
                assertEquals("2024年3月支出按商户排行", web.text("$follow[1].dataset.q"))
                assertTrue(web.value("$pick[0].getAttribute('aria-label')").contains("餐饮"))
                web.run("$pick[0].click()")
                web.await("$pick[0].getAttribute('aria-pressed')==='true'")
                assertTrue(web.text("document.querySelector('.toast').textContent").contains("已选中"))
                // 明细卡的原始下标是 2；若页面错用过滤后下标，原生校验会拒绝这次选择。
                web.run("$pick[1].click()")
                web.await("$pick[1].getAttribute('aria-pressed')==='true' && $pick[0].getAttribute('aria-pressed')==='false'")
                // 原始账单仍需本机核对，打开的是这一行对应的记录。
                web.run("document.querySelector('.asst-row-open').click()")
                web.await("recordPanelOpen")
                assertEquals("合成旧卡商户", web.text("document.getElementById('merchant').value"))
                web.run("cancelEditor()")
                web.await("!recordPanelOpen")
                // 删除原账单后，旧卡行不得按新行号打开别的记录。
                app.store.delete(recordId)
                web.run("document.querySelector('.asst-row-open').click()")
                web.await("document.querySelector('.toast').textContent.includes('已变化')")
                assertEquals("false", web.value("recordPanelOpen"))
            }
        } finally {
            assistant.cancel()
            assistant.sessions.sessions().map { it.getString("id") }.filterNot { it in priorSessions }
                .forEach(assistant.sessions::delete)
            ids.forEach { id -> if (app.store.get(id) != null) app.store.delete(id) }
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (!priorVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, summaryConsent = priorAssistant.summaryConsent,
                rawQuestionConsent = priorAssistant.rawQuestionConsent)
            app.changed()
        }
    }
}
