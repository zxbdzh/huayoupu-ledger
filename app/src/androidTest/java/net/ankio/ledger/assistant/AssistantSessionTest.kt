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
import net.ankio.ledger.data.LedgerAccount
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ui.MainActivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/** 会话持久化、中断恢复与对话授权边界。 */
@RunWith(AndroidJUnit4::class)
class AssistantSessionTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as LedgerApp
    private lateinit var store: AssistantSessionStore
    private val created = mutableListOf<String>()

    @Before fun setUp() {
        store = AssistantSessionStore(context)
        // 记下已有会话，结束后只清理本次新建的。
        store.sessions().forEach { created += it.getString("id") }
    }

    @After fun tearDown() {
        val keep = created.toSet()
        store.sessions().forEach { if (it.getString("id") !in keep) store.delete(it.getString("id")) }
    }

    @Test fun turnLifecycleAndRecovery() {
        val session = store.create()
        val id = session.getString("id")
        val index = store.startTurn(id, "这个月外卖花了多少")
        assertEquals(0, index)
        // 运行中未完成，重启后应恢复为已中断。
        store.recoverInterrupted()
        val recovered = store.load(id)!!
        val turn = recovered.getJSONArray("turns").getJSONObject(0)
        assertEquals("interrupted", turn.getString("state"))
        // 标题取首条问题，便于识别会话。
        assertEquals("这个月外卖花了多少", recovered.getString("title"))

        store.finishTurn(id, 0, JSONObject()
            .put("question", "这个月外卖花了多少").put("state", "completed").put("status", "ok")
            .put("cards", org.json.JSONArray()).put("createdAt", System.currentTimeMillis()))
        assertEquals("completed", store.load(id)!!.getJSONArray("turns").getJSONObject(0).getString("state"))
    }

    /** 手动改名覆盖自动标题，并同步出现在会话列表里。 */
    @Test fun renameReplacesAutoTitle() {
        val session = store.create()
        val id = session.getString("id")
        store.startTurn(id, "这个月外卖花了多少")
        assertTrue(store.rename(id, "外卖排查"))
        assertEquals("外卖排查", store.load(id)!!.getString("title"))
        assertEquals("外卖排查", store.sessions().first { it.getString("id") == id }.getString("title"))
        // 标题按抽屉宽度截断，未知会话不新增文件。
        assertTrue(store.rename(id, "长".repeat(40)))
        assertEquals(24, store.load(id)!!.getString("title").length)
        assertFalse(store.rename("missing-id", "x"))
    }

    @Test fun deleteRemovesSessionFile() {
        val session = store.create()
        val id = session.getString("id")
        store.startTurn(id, "hello")
        store.delete(id)
        assertNull(store.load(id))
        assertFalse(store.sessions().any { it.getString("id") == id })
    }

    @Test fun clearRemovesEverything() {
        val session = store.create()
        store.startTurn(session.getString("id"), "hello")
        store.clear()
        assertTrue(store.sessions().isEmpty())
        created.clear()
    }

    /** 旧版本或不认识的会话文件按不存在处理，不误读半份结构。 */
    @Test fun unknownVersionIsIgnored() {
        val session = store.create()
        val id = session.getString("id")
        val file = java.io.File(java.io.File(context.filesDir, "assistant"), "$id.json")
        file.writeText(JSONObject(session.toString()).put("version", 99).toString())
        // 新实例没有缓存，才真正读到磁盘上的旧版本文件。
        assertNull(AssistantSessionStore(context).load(id))
        file.delete()
    }

    /** 旧调用不升级授权，验权必须使用本轮实际要发送的快照。 */
    @Test fun consentIsBoundToDestination() {
        val assistant = app.assistant.settings
        val saved = assistant.config()
        val address = "https://old.example.invalid/v1"
        try {
            assistant.save(true, true, "text-model", address)
            val legacy = assistant.config()
            assertTrue(legacy.chatConsent)
            assertFalse(legacy.summaryConsent)
            assertFalse(assistant.allows(legacy, address, "synthetic-key"))

            assistant.save(true, true, "text-model", address, summaryConsent = true)
            val approved = assistant.config()
            assertTrue(assistant.allows(approved, address, "synthetic-key"))
            assertFalse(assistant.allows(approved, "https://new.example.invalid/v1", "synthetic-key"))
            assertFalse(assistant.allows(approved, address, null))
        } finally {
            assistant.save(saved.enabled, saved.chatConsent, saved.model, saved.consentBaseUrl, saved.summaryConsent)
        }
    }

    /** 用合成地址和设置验证页面；不提交任何查账问题，也不访问模型服务。 */
    @Test fun consentUiRequiresSummaryAndRejectsAStaleAddress() {
        val vision = app.visionSettings
        val assistant = app.assistant.settings
        val savedVision = vision.config()
        val savedAssistant = assistant.config()
        val oldAddress = "https://old.example.invalid/v1"
        val newAddress = "https://new.example.invalid/v1"
        try {
            vision.save(false, false, "custom", oldAddress, "vision-model", 0,
                if (savedVision.hasApiKey) null else "synthetic-key")
            assistant.save(true, true, "text-model", oldAddress)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-setup').hidden")
                assertEquals("true", web.value("document.getElementById('asst-consent').checked"))
                assertEquals("false", web.value("document.getElementById('asst-summary-consent').checked"))
                assertEquals("true", web.value("document.getElementById('asst-question').disabled"))
                assertTrue(web.text("document.getElementById('asst-service-address').textContent").contains(oldAddress))
                val disclosure = web.text("document.getElementById('asst-disclosure').textContent")
                assertTrue(disclosure.contains("匿名分组"))
                assertTrue(disclosure.contains("逐笔记录"))
                web.run("document.getElementById('asst-save').click()")
                // 未完整授权也要允许保存，撤销才会生效；缺少摘要授权仍禁止实际发送。
                assertFalse(assistant.config().summaryConsent)
                assertFalse(assistant.allows(vision))
                assertEquals("true", web.value("document.getElementById('asst-question').disabled"))

                // 通过原生桥换地址，保留当前页面中用户看到的旧地址和未提交的勾选。
                web.run("document.getElementById('asst-summary-consent').checked=true")
                fun changeAddress(baseUrl: String) {
                    val payload = JSONObject().put("provider", "custom").put("baseUrl", baseUrl)
                    assertEquals("true", web.value("JSON.parse(LedgerNative.saveVisionAi(${JSONObject.quote(payload.toString())})).ok"))
                }
                changeAddress(newAddress)
                web.run("document.getElementById('asst-save').click()")
                assertTrue(web.text("document.getElementById('asst-test-result').textContent").contains("服务地址已变更"))
                assertTrue(web.text("document.getElementById('asst-service-address').textContent").contains(newAddress))
                assertEquals("false", web.value("document.getElementById('asst-consent').checked || document.getElementById('asst-summary-consent').checked"))
                assertFalse(assistant.allows(vision))

                web.run("document.getElementById('asst-consent').checked=true;" +
                    "document.getElementById('asst-summary-consent').checked=true;document.getElementById('asst-save').click()")
                web.await("document.getElementById('asst-setup').hidden && !document.getElementById('asst-question').disabled")
                assertEquals(newAddress, assistant.config().consentBaseUrl)
                assertTrue(assistant.config().summaryConsent)

                web.run("document.getElementById('asst-settings').click()")
                web.await("!document.getElementById('asst-setup').hidden")
                changeAddress(oldAddress)
                changeAddress(newAddress)
                assertFalse(assistant.allows(vision))
            }
        } finally {
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.save(savedAssistant.enabled, savedAssistant.chatConsent, savedAssistant.model,
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent)
        }
    }

    /** 同意只属于当前会话最后一轮：忽略、拒绝、换话题及新聊天都不产生持续授权。 */
    @Test fun adviceConsentIsBoundToLatestTurnAndSession() {
        val assistant = app.assistant
        val vision = app.visionSettings
        val savedVision = vision.config()
        val savedAssistant = assistant.settings.config()
        val savedTransport = assistant.transport
        val ids = mutableListOf<String>()
        var requests = 0
        val evidence = JSONObject("""{"kind":"compare","metric":"amount","direction":"EXPENSE","from":"2026-11-01","through":"2026-11-30","baseFrom":"2026-10-01","baseThrough":"2026-10-31","current":3000,"base":1000,"delta":2000}""")
        fun session(): String = assistant.sessions.create().getString("id").also(ids::add)
        fun offer(id: String) {
            val index = assistant.sessions.startTurn(id, "两期支出变化")
            assistant.sessions.finishTurn(id, index, JSONObject().put("state", "completed").put("status", "ok")
                .put("question", "两期支出变化").put("explanation", "支出增加20元")
                .put("choice", JSONObject().put("field", "advice").put("candidates", org.json.JSONArray(listOf("想听建议", "只看事实")))
                    .put("evidence", evidence)))
        }
        fun waitForTurn(id: String): JSONObject {
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                val turns = assistant.sessions.load(id)!!.getJSONArray("turns")
                val last = turns.getJSONObject(turns.length() - 1)
                if (last.optString("state") != "running") return last
                Thread.sleep(30)
            }
            throw AssertionError("本机建议轮次没有完成")
        }
        try {
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0, if (savedVision.hasApiKey) null else "synthetic-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests++
                    return JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", "收到"))))
                }
            }
            val untouched = session().also(::offer)
            val declined = session().also(::offer)
            val accepted = session().also(::offer)
            val waiting = assistant.sessions.load(untouched)!!.getJSONArray("turns")
            assertEquals(1, waiting.length())
            assertEquals("支出增加20元", waiting.getJSONObject(0).getString("explanation"))
            assertEquals(0, requests)
            assertNull(assistant.ask(declined, "不用了"))
            val refusal = waitForTurn(declined).getString("explanation")
            assertEquals("好，那就先看到这儿。", refusal)
            assertTrue(assistant.sessions.load(declined)!!.getJSONArray("turns").getJSONObject(0)
                .getString("explanation").contains("支出增加20元"))
            assertNotNull(assistant.choose(declined, "advice", "想听建议"))
            assertNull(assistant.choose(accepted, "advice", "想听建议", 0))
            val advice = waitForTurn(accepted).getString("explanation")
            assertTrue(advice.contains("一次性"))
            assertTrue(advice.contains("20.00"))
            assertFalse(advice.contains("30.00"))
            assertEquals(0, requests)
            val delayed = session().also(::offer)
            offer(delayed)
            assertNotNull(assistant.choose(delayed, "advice", "想听建议", 0))
            assertEquals(2, assistant.sessions.load(delayed)!!.getJSONArray("turns").length())
            assertNull(assistant.choose(delayed, "advice", "只看事实", 1))
            waitForTurn(delayed)
            val changed = session().also(::offer)
            assertNull(assistant.ask(changed, "你好"))
            waitForTurn(changed)
            assertNotNull(assistant.choose(changed, "advice", "想听建议"))
            assertNotNull(assistant.choose(session(), "advice", "想听建议"))
            assertEquals(1, requests)
        } finally {
            assistant.cancel()
            assistant.transport = savedTransport
            ids.forEach(assistant.sessions::delete)
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(savedAssistant.enabled, savedAssistant.chatConsent, savedAssistant.model,
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent)
        }
    }

    @Test fun typedComparisonChoiceKeepsTheOriginalQuestionForAccountClarification() {
        val assistant = app.assistant
        val vision = app.visionSettings
        val savedVision = vision.config()
        val savedAssistant = assistant.settings.config()
        val savedTransport = assistant.transport
        val sessionId = assistant.sessions.create().getString("id")
        val first = app.store.saveAccount(LedgerAccount(name = "合成工资甲", amountCents = 100_000))
        val second = app.store.saveAccount(LedgerAccount(name = "合成工资乙", amountCents = 100_000))
        val today = LocalDate.now()
        val month = today.withDayOfMonth(1)
        val lastMonth = month.minusMonths(1)
        val lastMonthEnd = month.minusDays(1)
        val baseThrough = lastMonth.withDayOfMonth(minOf(today.dayOfMonth, lastMonthEnd.dayOfMonth))
        val ids = mutableListOf<Long>()
        val category = "交通/打车租车"
        fun seed(date: LocalDate, amount: Long, account: LedgerAccount) {
            val at = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "assistant-session-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, "合成打车账单", category, at, null, true, "", true),
                state = RecordState.POSTED,
            ), selectedAccountUid = account.uid, accountSelectionSpecified = true).id
        }
        fun turn(index: Int): JSONObject {
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                val result = assistant.sessions.load(sessionId)?.getJSONArray("turns")?.optJSONObject(index)
                if (result != null && result.optString("state") != "running" && !assistant.isRunning) return result
                Thread.sleep(30)
            }
            throw AssertionError("澄清轮次没有完成")
        }
        try {
            seed(month, 3000, first)
            seed(lastMonth, 1000, first)
            seed(lastMonth, 7000, second)
            // 上月已覆盖全月时没有同期外日期，仍用账户与基期断言校验实际查询。
            if (baseThrough < lastMonthEnd) seed(lastMonthEnd, 9000, first)
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0, if (savedVision.hasApiKey) null else "synthetic-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    val messages = body.getJSONArray("messages")
                    val last = messages.getJSONObject(messages.length() - 1)
                    val message = JSONObject().put("role", "assistant")
                    if (last.optString("role") == "user") {
                        // 故意让模型给出错误基准，本机必须沿用用户已确认的上月同期。
                        val args = JSONObject().put("period", "this_month").put("baseline", "recent_three_months")
                            .put("account", "合成工资").put("category", category).toString()
                        message.put("tool_calls", org.json.JSONArray().put(JSONObject().put("id", "call_1")
                            .put("type", "function").put("function", JSONObject().put("name", "ledger_compare").put("arguments", args))))
                    } else message.put("content", "已查")
                    return JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", message)))
                }
            }
            assertNull(assistant.ask(sessionId, "最近工资账户的打车花得多吗"))
            assertEquals("comparison", turn(0).getJSONObject("choice").getString("field"))
            assertNull(assistant.ask(sessionId, "和上月比"))
            assertEquals("account", turn(1).getJSONObject("choice").getString("field"))
            assertNull(assistant.choose(sessionId, "account", first.name, 1))
            val resolved = turn(2)
            assertEquals("ok", resolved.getString("status"))
            assertEquals("最近工资账户的打车花得多吗", resolved.getString("question"))
            val card = resolved.getJSONArray("cards").getJSONObject(0)
            assertEquals("compare", card.getString("kind"))
            assertEquals(lastMonth.toString(), card.getString("baseFrom"))
            assertEquals(baseThrough.toString(), card.getString("baseThrough"))
            assertEquals(3000L, card.getLong("current"))
            assertEquals(1000L, card.getLong("base"))
        } finally {
            assistant.cancel()
            assistant.transport = savedTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            app.store.deleteAccount(first.id)
            app.store.deleteAccount(second.id)
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl, savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(savedAssistant.enabled, savedAssistant.chatConsent, savedAssistant.model,
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent)
        }
    }

    /** 未授权时 ask 直接返回错误，不会构造任何出站请求。 */
    @Test fun askRejectedWithoutConsent() {
        val assistant = AssistantSettings(context)
        val saved = assistant.config()
        try {
            assistant.save(false, false, "text-model", "")
            val session = store.create()
            val error = app.assistant.ask(session.getString("id"), "这个月花了多少")
            assertNotNull(error)
            assertTrue(error!!.contains("开启账本助手"))
        } finally {
            assistant.save(saved.enabled, saved.chatConsent, saved.model, saved.consentBaseUrl, saved.summaryConsent)
        }
    }
}
