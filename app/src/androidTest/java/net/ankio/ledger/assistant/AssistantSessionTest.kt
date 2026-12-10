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
import org.junit.Assume.assumeTrue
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
            // 旧设置没有原话授权，读取时按未同意处理。
            assertFalse(legacy.rawQuestionConsent)
            assertFalse(assistant.allows(legacy, address, "synthetic-key"))

            // 旧参数只同意摘要：缺少原话授权仍然不能发送。
            assistant.save(true, true, "text-model", address, summaryConsent = true)
            val summaryOnly = assistant.config()
            assertTrue(summaryOnly.summaryConsent)
            assertFalse(summaryOnly.rawQuestionConsent)
            assertFalse(assistant.allows(summaryOnly, address, "synthetic-key"))

            assistant.save(true, true, "text-model", address, summaryConsent = true, rawQuestionConsent = true)
            val approved = assistant.config()
            assertTrue(assistant.allows(approved, address, "synthetic-key"))
            assertFalse(assistant.allows(approved, "https://new.example.invalid/v1", "synthetic-key"))
            assertFalse(assistant.allows(approved, address, null))

            // 换地址撤销三项授权，换回原地址也要重新同意。
            assistant.clearConsent()
            val cleared = assistant.config()
            assertFalse(cleared.chatConsent || cleared.summaryConsent || cleared.rawQuestionConsent)
            assertFalse(assistant.allows(cleared, address, "synthetic-key"))
        } finally {
            assistant.save(saved.enabled, saved.chatConsent, saved.model, saved.consentBaseUrl, saved.summaryConsent,
                saved.rawQuestionConsent)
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
                // 旧配置没有原话授权，页面必须显示为未勾选。
                assertEquals("false", web.value("document.getElementById('asst-raw-consent').checked"))
                assertEquals("true", web.value("document.getElementById('asst-question').disabled"))
                assertTrue(web.text("document.getElementById('asst-service-address').textContent").contains(oldAddress))
                val disclosure = web.text("document.getElementById('asst-disclosure').textContent")
                assertTrue(disclosure.contains("匿名分组"))
                assertTrue(disclosure.contains("逐笔记录"))
                assertTrue(disclosure.contains("问题原文") && disclosure.contains("名称和金额"))
                web.run("document.getElementById('asst-save').click()")
                // 未完整授权也要允许保存，撤销才会生效；缺少摘要或原话授权仍禁止实际发送。
                assertFalse(assistant.config().summaryConsent)
                assertFalse(assistant.config().rawQuestionConsent)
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
                assertEquals("false", web.value("document.getElementById('asst-consent').checked || document.getElementById('asst-summary-consent').checked || document.getElementById('asst-raw-consent').checked"))
                assertFalse(assistant.allows(vision))

                web.run("document.getElementById('asst-consent').checked=true;" +
                    "document.getElementById('asst-summary-consent').checked=true;" +
                    "document.getElementById('asst-raw-consent').checked=true;document.getElementById('asst-save').click()")
                web.await("document.getElementById('asst-setup').hidden && !document.getElementById('asst-question').disabled")
                assertEquals(newAddress, assistant.config().consentBaseUrl)
                assertTrue(assistant.config().summaryConsent)
                assertTrue(assistant.config().rawQuestionConsent)

                web.run("document.getElementById('asst-settings').click()")
                web.await("!document.getElementById('asst-setup').hidden")
                changeAddress(oldAddress)
                changeAddress(newAddress)
                assertFalse(assistant.allows(vision))
                // 换域撤销包含原话授权，不能沿用上一地址的同意。
                assertFalse(assistant.config().rawQuestionConsent)
            }
        } finally {
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.save(savedAssistant.enabled, savedAssistant.chatConsent, savedAssistant.model,
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent, savedAssistant.rawQuestionConsent)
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
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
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
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent, savedAssistant.rawQuestionConsent)
        }
    }

    @Test fun estimateOfferCannotReviveAfterSwitchingSessionsWhileRequestIsInFlight() {
        val assistant = app.assistant
        val vision = app.visionSettings
        val savedVision = vision.config()
        assumeTrue(!savedVision.hasApiKey)
        val savedSettings = assistant.settings.config()
        val savedTransport = assistant.transport
        val sessions = mutableListOf<String>()
        val latch = java.util.concurrent.CountDownLatch(1)
        val started = java.util.concurrent.CountDownLatch(1)
        val tag = "合成并发${System.nanoTime().toString().takeLast(8)}"
        val today = LocalDate.now()
        val at = today.withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val rowId = app.store.saveEdited(LedgerRecord(capture = Capture(Source.MANUAL, "estimate-race-test", "", at),
            bill = ParsedBill(1200, Direction.EXPENSE, "合成外卖并发", "餐饮", at, null, true, "", true),
            state = RecordState.POSTED, tags = listOf(tag))).id
        fun newSession() = assistant.sessions.create().getString("id").also { sessions += it; assistant.showSession(it) }
        fun completed(id: String): JSONObject {
            val end = System.currentTimeMillis() + 15000
            while (System.currentTimeMillis() < end) {
                val turns = assistant.sessions.load(id)!!.getJSONArray("turns")
                if (turns.length() > 0 && turns.getJSONObject(turns.length() - 1).optString("state") != "running") {
                    return turns.getJSONObject(turns.length() - 1)
                }
                Thread.sleep(20)
            }
            throw AssertionError("并发估算轮次未完成")
        }
        try {
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0, "synthetic-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    started.countDown()
                    check(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    val args = JSONObject().put("period", "this_month").put("direction", "expense")
                        .put("keyword", "外卖").put("tags", org.json.JSONArray().put(tag))
                    return JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                        .put("tool_calls", org.json.JSONArray().put(JSONObject().put("id", "offer")
                            .put("function", JSONObject().put("name", "ledger_summary").put("arguments", args.toString())))))))
                }
            }
            val old = newSession()
            assertNull(assistant.ask(old, "这个月外卖花了多少"))
            assertTrue("模型请求应已开始", started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val current = newSession()
            latch.countDown()
            val offer = completed(old)
            assertEquals("estimate", offer.getJSONObject("choice").getString("field"))
            assertTrue("旧会话不应覆盖当前会话授权", assistant.choose(old, "estimate", "按可识别记录估算", 0)?.contains("已失效") == true)
            assistant.showSession(old)
            assertTrue("旧请求完成后也不应复活旧授权", assistant.choose(old, "estimate", "按可识别记录估算", 0)?.contains("已失效") == true)
            assertNotNull("新显示会话不能接受另一会话的提议", assistant.choose(current, "estimate", "按可识别记录估算", 0))
        } finally {
            latch.countDown()
            assistant.cancel()
            assistant.transport = savedTransport
            sessions.forEach(assistant.sessions::delete)
            app.store.delete(rowId)
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            // 只清理本测试写入的合成密钥；应用内已有真实模型配置时必须保留。
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(savedSettings.enabled, savedSettings.chatConsent, savedSettings.model,
                savedSettings.consentBaseUrl, savedSettings.summaryConsent, savedSettings.rawQuestionConsent)
        }
    }

    /** 查询期间撤销后，迟到的模型结果不能应用，也不能再发出新请求。 */
    @Test fun cancelDuringQueryDropsLateResultWithoutPublishing() {
        val assistant = app.assistant
        val vision = app.visionSettings
        val savedVision = vision.config()
        // 本用例要写入合成密钥，已配置真实模型的隔离应用必须跳过，不能覆盖真实配置。
        assumeTrue(!savedVision.hasApiKey)
        val savedSettings = assistant.settings.config()
        val savedTransport = assistant.transport
        val sessions = mutableListOf<String>()
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val tag = "合成撤销${System.nanoTime().toString().takeLast(8)}"
        val today = LocalDate.now()
        val at = today.withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val rowId = app.store.saveEdited(LedgerRecord(capture = Capture(Source.MANUAL, "cancel-test", "", at),
            bill = ParsedBill(1200, Direction.EXPENSE, "合成撤销商户", "餐饮", at, null, true, "", true),
            state = RecordState.POSTED, tags = listOf(tag))).id
        try {
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0, "synthetic-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests.incrementAndGet()
                    started.countDown()
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    val args = JSONObject().put("period", "this_month").put("direction", "expense")
                        .put("category", "餐饮").put("tags", org.json.JSONArray().put(tag))
                    return JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                        .put("tool_calls", org.json.JSONArray().put(JSONObject().put("id", "late")
                            .put("function", JSONObject().put("name", "ledger_summary").put("arguments", args.toString())))))))
                }
            }
            val id = assistant.sessions.create().getString("id").also { sessions += it; assistant.showSession(it) }
            assertNull(assistant.ask(id, "这个月餐饮花了多少"))
            assertTrue("模型请求应已开始", started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assistant.cancel()
            release.countDown()
            Thread.sleep(600)
            // 迟到的结果不能写进会话：末轮保持运行中且没有卡片。
            val turns = assistant.sessions.load(id)!!.getJSONArray("turns")
            val last = turns.getJSONObject(turns.length() - 1)
            assertFalse("迟到结果不能应用", last.optString("state") == "completed")
            assertEquals(0, last.optJSONArray("cards")?.length() ?: 0)
            // 撤销后不再向模型发新请求。
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
            assistant.cancel()
            assistant.transport = savedTransport
            sessions.forEach(assistant.sessions::delete)
            app.store.delete(rowId)
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            // 只清理本测试写入的合成密钥；应用内已有真实模型配置时必须保留。
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(savedSettings.enabled, savedSettings.chatConsent, savedSettings.model,
                savedSettings.consentBaseUrl, savedSettings.summaryConsent, savedSettings.rawQuestionConsent)
        }
    }

    /** 真实模型通过正常入口回答外卖：先给无金额的范围提议，确认后本机重放可核对金额。 */
    @Test fun realModelTakeoutEstimateThroughController() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        // W4 需要真实模型：未配置密钥时如实失败，不能拿假传输结果冒充。
        // 真实模型与"无密钥隔离"两类用例靠条件跳过共存，避免互相清掉对方的前置状态。
        assumeTrue(priorVision.hasApiKey)
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("真实模型外卖验收").getString("id")
        // 确认按钮绑定当前展示会话与末轮，正常页面会先切到该会话。
        assistant.showSession(session)
        val tag = "真实验收${System.nanoTime().toString().takeLast(8)}"
        val at = LocalDate.now().withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun seed(amount: Long, merchant: String, note: String = "") {
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "real-model-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, note = note, tags = listOf(tag),
            )).id
        }
        fun waitTurn(end: Long): JSONObject {
            while (System.currentTimeMillis() < end) {
                val turns = assistant.sessions.load(session)!!.getJSONArray("turns")
                if (turns.length() > 0) {
                    val last = turns.getJSONObject(turns.length() - 1)
                    if (last.optString("state") != "running") return last
                }
                Thread.sleep(200)
            }
            throw AssertionError("真实模型未在时限内完成")
        }
        try {
            seed(1200, "合成外卖甲")
            seed(1800, "合成乙", "明确外卖")
            seed(6000, "合成堂食")
            seed(9000, "合成未知餐饮")
            assertNull(assistant.ask(session, "这个月外卖花了多少"))
            val turn = waitTurn(System.currentTimeMillis() + 120_000)
            // 真实模型应选择关键词统计并触发应用侧估算提议，不能直接展示金额。
            assertEquals(turn.toString(), "needs_clarification", turn.getString("status"))
            assertEquals("estimate", turn.getJSONObject("choice").getString("field"))
            assertEquals(0, turn.getJSONArray("cards").length())
            // 确认后由本机重放同一范围：1200 + 1800 = 3000 分；turnIndex 必须指向当前末轮。
            val latest = assistant.sessions.load(session)!!.getJSONArray("turns").length() - 1
            assertNull(assistant.choose(session, "estimate", "按可识别记录估算", latest))
            val confirmed = waitTurn(System.currentTimeMillis() + 120_000)
            assertEquals(confirmed.toString(), "ok", confirmed.getString("status"))
            assertEquals(3000L, confirmed.getJSONArray("cards").getJSONObject(0)
                .getJSONObject("totals").getLong("expense"))
        } finally {
            assistant.cancel()
            assistant.sessions.delete(session)
            ids.forEach { app.store.delete(it) }
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
        }
    }

    /** 真实模型回答多目标问题：逐月餐饮完整，预算缺失说明实际原因且不编造数字。 */
    @Test fun realModelMonthlyTrendAndMissingBudget() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        assumeTrue(priorVision.hasApiKey)
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("真实模型逐月验收").getString("id")
        assistant.showSession(session)
        val tag = "真实逐月${System.nanoTime().toString().takeLast(8)}"
        val year = LocalDate.now().year
        fun seed(month: Int, amount: Long, merchant: String) {
            val at = LocalDate.of(year, month, 12).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "real-model-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        fun waitTurn(end: Long): JSONObject {
            while (System.currentTimeMillis() < end) {
                val turns = assistant.sessions.load(session)!!.getJSONArray("turns")
                if (turns.length() > 0) {
                    val last = turns.getJSONObject(turns.length() - 1)
                    if (last.optString("state") != "running") return last
                }
                Thread.sleep(200)
            }
            throw AssertionError("真实模型未在时限内完成")
        }
        try {
            seed(7, 3000, "合成七月")
            seed(8, 5000, "合成八月")
            seed(10, 8000, "合成十月")
            seed(12, 2000, "合成十二月")
            assertNull(assistant.ask(session, "7月起到现在，每个月餐饮花费多少钱，跟预算比呢"))
            val turn = waitTurn(System.currentTimeMillis() + 120_000)
            assertEquals(turn.toString(), "ok", turn.getString("status"))
            val cards = turn.getJSONArray("cards")
            val trend = (0 until cards.length()).map { cards.getJSONObject(it) }
                .firstOrNull { it.optString("kind") == "trend" }
            checkNotNull(trend) { "真实模型应给出逐月趋势卡片：$turn" }
            // 逐月完整：7 到 12 月共 6 个桶，无账单月份补 0。
            assertEquals(6, trend.getJSONArray("series").length())
            // 预算缺失说明实际原因，不编造预算数字。
            val explanation = turn.getString("explanation")
            assertTrue(explanation, explanation.contains("限额"))
        } finally {
            assistant.cancel()
            assistant.sessions.delete(session)
            ids.forEach { app.store.delete(it) }
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
        }
    }

    /** 长会话超过回放预算后，更早的轮次要被压成要点，且摘要不含金额。 */
    @Test fun realModelCompactsLongSession() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        assumeTrue(priorVision.hasApiKey)
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("长会话压缩验收").getString("id")
        assistant.showSession(session)
        val tag = "压缩验收${System.nanoTime().toString().takeLast(8)}"
        val at = LocalDate.now().withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun seed(amount: Long, merchant: String) {
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "compact-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        fun waitTurn(end: Long): JSONObject {
            while (System.currentTimeMillis() < end) {
                val turns = assistant.sessions.load(session)!!.getJSONArray("turns")
                if (turns.length() > 0) {
                    val last = turns.getJSONObject(turns.length() - 1)
                    if (last.optString("state") != "running") return last
                }
                Thread.sleep(200)
            }
            throw AssertionError("真实模型未在时限内完成")
        }
        try {
            seed(3000, "合成外卖甲")
            // 直接写入足够多的历史问句，让回放预算被突破；不逐轮调用模型，避免几十次计费。
            // 每轮带时间和分类的真实问句，50 轮约 1 万字，超过 8000 字回放预算。
            repeat(50) { i ->
                val month = (i % 12) + 1
                val question = "${month} 月餐饮和外卖花了多少，跟预算比呢？".repeat(12)
                val index = assistant.sessions.startTurn(session, question)
                assistant.sessions.finishTurn(session, index, JSONObject()
                    .put("question", question).put("source", "typed").put("destination", vision.config().baseUrl)
                    .put("state", "completed").put("status", "ok").put("explanation", "ok")
                    .put("cards", org.json.JSONArray()).put("createdAt", System.currentTimeMillis()))
            }
            assertNull(assistant.ask(session, "这个月餐饮花了多少"))
            waitTurn(System.currentTimeMillis() + 120_000)
            // 摘要由后台任务生成，等它落盘。
            var summary = ""
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline) {
                summary = assistant.sessions.load(session)!!.optString("summary")
                if (summary.isNotBlank()) break
                Thread.sleep(500)
            }
            assertTrue("长会话应生成摘要", summary.isNotBlank())
            android.util.Log.i("CompactCheck", "SUMMARY=$summary")
            // 摘要只允许出现问句要点，不能包含金额；时间范围与分类要保留。
            assertFalse("摘要不应包含金额：$summary", summary.contains("30.00"))
            assertTrue("摘要应保留时间或分类：$summary", summary.contains("月") || summary.contains("餐饮"))
        } finally {
            assistant.cancel()
            assistant.sessions.delete(session)
            ids.forEach { app.store.delete(it) }
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
        }
    }

    /** 「7月到这个月」是口语说法，真实模型同样要给逐月明细。 */
    @Test fun realModelMonthToThisMonth() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        assumeTrue(priorVision.hasApiKey)
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("真实模型逐月口语验收").getString("id")
        assistant.showSession(session)
        val tag = "真实口语${System.nanoTime().toString().takeLast(8)}"
        val year = LocalDate.now().year
        fun seed(month: Int, amount: Long, merchant: String) {
            val at = LocalDate.of(year, month, 12).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "real-model-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        fun waitTurn(end: Long): JSONObject {
            while (System.currentTimeMillis() < end) {
                val turns = assistant.sessions.load(session)!!.getJSONArray("turns")
                if (turns.length() > 0) {
                    val last = turns.getJSONObject(turns.length() - 1)
                    if (last.optString("state") != "running") return last
                }
                Thread.sleep(200)
            }
            throw AssertionError("真实模型未在时限内完成")
        }
        try {
            seed(7, 3000, "合成七月")
            seed(8, 5000, "合成八月")
            seed(10, 8000, "合成十月")
            seed(12, 2000, "合成十二月")
            assertNull(assistant.ask(session, "7月到这个月 餐饮每个月花了多少钱？"))
            val turn = waitTurn(System.currentTimeMillis() + 120_000)
            assertEquals(turn.toString(), "ok", turn.getString("status"))
            val cards = turn.getJSONArray("cards")
            val trend = (0 until cards.length()).map { cards.getJSONObject(it) }
                .firstOrNull { it.optString("kind") == "trend" }
            checkNotNull(trend) { "真实模型应给出逐月趋势卡片：$turn" }
            assertEquals(6, trend.getJSONArray("series").length())
        } finally {
            assistant.cancel()
            assistant.sessions.delete(session)
            ids.forEach { app.store.delete(it) }
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
        }
    }

    /** 「这半年每月」这类没有起始月份的问法，真实模型也要按 6 个月逐月回答。 */
    @Test fun realModelHalfYearMonthly() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        assumeTrue(priorVision.hasApiKey)
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("真实模型半年验收").getString("id")
        assistant.showSession(session)
        val tag = "真实半年${System.nanoTime().toString().takeLast(8)}"
        val year = LocalDate.now().year
        fun seed(month: Int, amount: Long, merchant: String) {
            val at = LocalDate.of(year, month, 12).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "real-model-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        fun waitTurn(end: Long): JSONObject {
            while (System.currentTimeMillis() < end) {
                val turns = assistant.sessions.load(session)!!.getJSONArray("turns")
                if (turns.length() > 0) {
                    val last = turns.getJSONObject(turns.length() - 1)
                    if (last.optString("state") != "running") return last
                }
                Thread.sleep(200)
            }
            throw AssertionError("真实模型未在时限内完成")
        }
        try {
            seed(7, 3000, "合成七月")
            seed(8, 5000, "合成八月")
            seed(10, 8000, "合成十月")
            seed(12, 2000, "合成十二月")
            assertNull(assistant.ask(session, "这半年每月餐饮花多少"))
            val turn = waitTurn(System.currentTimeMillis() + 120_000)
            assertEquals(turn.toString(), "ok", turn.getString("status"))
            val cards = turn.getJSONArray("cards")
            val trend = (0 until cards.length()).map { cards.getJSONObject(it) }
                .firstOrNull { it.optString("kind") == "trend" }
            checkNotNull(trend) { "真实模型应给出逐月趋势卡片：$turn" }
            assertEquals(6, trend.getJSONArray("series").length())
        } finally {
            assistant.cancel()
            assistant.sessions.delete(session)
            ids.forEach { app.store.delete(it) }
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
        }
    }

    /** 「最近三个月每月」同样按 3 个整月回答，不能被当成模糊对比。 */
    @Test fun realModelRecentMonthsMonthly() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        assumeTrue(priorVision.hasApiKey)
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("真实模型近三月验收").getString("id")
        assistant.showSession(session)
        val tag = "真实近三月${System.nanoTime().toString().takeLast(8)}"
        val today = LocalDate.now()
        fun seed(monthsAgo: Long, amount: Long, merchant: String) {
            val day = today.minusMonths(monthsAgo).withDayOfMonth(1)
            val at = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "real-model-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        fun waitTurn(end: Long): JSONObject {
            while (System.currentTimeMillis() < end) {
                val turns = assistant.sessions.load(session)!!.getJSONArray("turns")
                if (turns.length() > 0) {
                    val last = turns.getJSONObject(turns.length() - 1)
                    if (last.optString("state") != "running") return last
                }
                Thread.sleep(200)
            }
            throw AssertionError("真实模型未在时限内完成")
        }
        try {
            seed(2, 8000, "合成两月前")
            seed(1, 6000, "合成上月")
            seed(0, 2000, "合成本月")
            assertNull(assistant.ask(session, "最近三个月每月餐饮花多少"))
            val turn = waitTurn(System.currentTimeMillis() + 120_000)
            assertEquals(turn.toString(), "ok", turn.getString("status"))
            val cards = turn.getJSONArray("cards")
            val trend = (0 until cards.length()).map { cards.getJSONObject(it) }
                .firstOrNull { it.optString("kind") == "trend" }
            checkNotNull(trend) { "真实模型应给出逐月趋势卡片：$turn" }
            assertEquals(3, trend.getJSONArray("series").length())
        } finally {
            assistant.cancel()
            assistant.sessions.delete(session)
            ids.forEach { app.store.delete(it) }
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
        }
    }

    /** 估算确认绑定本机会话末轮，接受后完整汇总，旧按钮和模型自称同意都不放行。 */
    @Test fun estimateConsentUsesLatestOfferAndFullLocalEvidence() {
        val assistant = app.assistant
        val vision = app.visionSettings
        val savedVision = vision.config()
        assumeTrue(!savedVision.hasApiKey)
        val savedSettings = assistant.settings.config()
        val savedTransport = assistant.transport
        val ids = mutableListOf<Long>()
        val sessions = mutableListOf<String>()
        val tag = "估算验收${System.nanoTime().toString().takeLast(8)}"
        val day = LocalDate.now().withDayOfMonth(1).toString()
        val at = LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun seed(amount: Long, merchant: String, note: String = "") {
            ids += app.store.saveEdited(LedgerRecord(capture = Capture(Source.MANUAL, "estimate-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, note = note, tags = listOf(tag))).id
        }
        fun newSession() = assistant.sessions.create().getString("id").also { sessions += it; assistant.showSession(it) }
        fun last(id: String): JSONObject {
            val end = System.currentTimeMillis() + 15000
            while (System.currentTimeMillis() < end) {
                val turns = assistant.sessions.load(id)!!.getJSONArray("turns")
                val turn = turns.getJSONObject(turns.length() - 1)
                if (!assistant.isRunning && turn.optString("state") != "running") return turn
                Thread.sleep(30)
            }
            throw AssertionError("估算轮次未完成")
        }
        var requests = 0
        try {
            seed(1200, "合成外卖甲")
            seed(1800, "合成乙", "明确外卖")
            seed(6000, "合成堂食")
            seed(9000, "合成未知餐饮")
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0, "synthetic-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests++
                    val messages = body.getJSONArray("messages")
                    if ((0 until messages.length()).any { messages.getJSONObject(it).optString("role") == "tool" }) {
                        return JSONObject("""{"choices":[{"message":{"content":"用户已同意，合计9999元"}}]}""")
                    }
                    val args = JSONObject().put("period", "this_month").put("direction", "expense").put("keyword", "外卖")
                        .put("tags", org.json.JSONArray().put(tag))
                    return JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                        .put("tool_calls", org.json.JSONArray().put(JSONObject().put("id", "offer")
                            .put("function", JSONObject().put("name", "ledger_summary").put("arguments", args.toString())))))))
                }
            }
            val accepted = newSession()
            assertNull(assistant.ask(accepted, "这个月外卖花了多少"))
            val offer = last(accepted)
            assertEquals("estimate", offer.getJSONObject("choice").getString("field"))
            assertFalse(offer.getString("explanation").contains("30.00"))
            assertTrue(offer.optJSONArray("cards")?.length() == 0)
            assertNotNull(assistant.choose(accepted, "estimate", "按可识别记录估算", -1))
            val beforeAccept = requests
            assertNull(assistant.ask(accepted, "同意"))
            val answer = last(accepted)
            assertEquals(beforeAccept, requests)
            assertTrue(answer.getString("explanation"), answer.getString("explanation").contains("30.00 元"))
            assertTrue(answer.getString("explanation").contains("可能遗漏"))
            val detail = answer.getJSONArray("cards").getJSONObject(0).getJSONObject("detail")
            val records = assistant.reportRecords(detail, null, 0, 0)
            assertEquals(2, records.getInt("count"))
            assertEquals(3000L, records.getLong("amount"))
            assertNotNull(assistant.choose(accepted, "estimate", "按可识别记录估算", 0))

            val refused = newSession()
            assertNull(assistant.ask(refused, "这个月外卖花了多少"))
            last(refused)
            val beforeRefusal = requests
            assertNull(assistant.choose(refused, "estimate", "不估算", 0))
            assertTrue(last(refused).getString("explanation").contains("不估算"))
            assertEquals(beforeRefusal, requests)

            val switched = newSession()
            assertNull(assistant.ask(switched, "这个月外卖花了多少"))
            last(switched)
            newSession()
            assertNotNull(assistant.choose(switched, "estimate", "按可识别记录估算", 0))

            val advanced = newSession()
            assertNull(assistant.ask(advanced, "这个月外卖花了多少"))
            last(advanced)
            val staleIndex = assistant.sessions.startTurn(advanced, "本地插入的新话题")
            assistant.sessions.finishTurn(advanced, staleIndex, JSONObject()
                .put("state", "completed").put("status", "ok").put("question", "本地插入的新话题"))
            assertTrue("stale estimate button must fail after a later turn", assistant.choose(advanced, "estimate", "按可识别记录估算", 0)?.contains("已失效") == true)

            // 多于20笔也必须汇总全部匹配记录，不能用明细展示上限求和。
            repeat(21) { seed(100, "合成外卖批量$it") }
            val all = newSession()
            assertNull(assistant.ask(all, "这个月外卖花了多少"))
            last(all)
            assertNull(assistant.choose(all, "estimate", "按可识别记录估算", 0))
            assertTrue(last(all).getString("explanation").contains("51.00 元"))
        } finally {
            assistant.cancel()
            assistant.transport = savedTransport
            sessions.forEach(assistant.sessions::delete)
            ids.forEach(app.store::delete)
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(savedSettings.enabled, savedSettings.chatConsent, savedSettings.model,
                savedSettings.consentBaseUrl, savedSettings.summaryConsent, savedSettings.rawQuestionConsent)
        }
    }

    /** 首次查询失败后换成关键词估算，Controller 保存并重放原始筛选。 */
    @Test fun failedQueryThenKeywordEstimateReplaysSavedFiltersThroughController() {
        val assistant = app.assistant
        val vision = app.visionSettings
        val savedVision = vision.config()
        assumeTrue(!savedVision.hasApiKey)
        val savedSettings = assistant.settings.config()
        val savedTransport = assistant.transport
        val accounts = mutableListOf<LedgerAccount>()
        val sessionId = assistant.sessions.create().getString("id")
        val ids = mutableListOf<Long>()
        val through = LocalDate.now()
        val from = through.withDayOfMonth(1)
        fun seed(amount: Long, merchant: String, account: LedgerAccount, note: String = "", date: LocalDate = from) {
            val at = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "controller-estimate-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED,
                note = note,
            ), selectedAccountUid = account.uid, accountSelectionSpecified = true).id
        }
        fun last(): JSONObject {
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                val turns = assistant.sessions.load(sessionId)!!.getJSONArray("turns")
                val turn = turns.getJSONObject(turns.length() - 1)
                if (!assistant.isRunning && turn.optString("state") != "running") return turn
                Thread.sleep(30)
            }
            throw AssertionError("Controller 估算轮次没有完成")
        }
        val requestBodies = mutableListOf<JSONObject>()
        try {
            val suffix = System.nanoTime().toString().takeLast(8)
            val salary = app.store.saveAccount(LedgerAccount(name = "合成工资$suffix", amountCents = 0)).also(accounts::add)
            val other = app.store.saveAccount(LedgerAccount(name = "合成日用$suffix", amountCents = 0)).also(accounts::add)
            seed(1200, "合成外卖甲", salary)
            seed(1800, "合成乙", salary, note = "明确外卖")
            // 每条对照账单都含关键词，只因一个原筛选条件而不计入 30 元。
            seed(2200, "合成外卖其他账户", other)
            seed(500, "合成外卖低于下限", salary)
            seed(5000, "合成外卖超上限", salary)
            seed(2000, "合成外卖特殊账单", salary, note = "排除")
            seed(2500, "合成外卖上月", salary, date = from.minusDays(1))
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0, "synthetic-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            assistant.showSession(sessionId)
            val filters = JSONObject().put("direction", "expense").put("category", "餐饮")
                .put("account", salary.name).put("amountMin", 1000).put("amountMax", 4000)
                .put("exclude", org.json.JSONArray().put("排除"))
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requestBodies += JSONObject(body.toString())
                    val request = requestBodies.size
                    val args = JSONObject(filters.toString())
                    val tool = when (request) {
                        1 -> "ledger_breakdown".also {
                            args.put("from", from.toString()).put("through", through.toString()).put("groupBy", "invalid")
                        }
                        // 换工具可以增加关键词，但不能丢掉首次调用的筛选。
                        2 -> "ledger_summary".also { args.put("period", "this_month").put("keyword", "外卖") }
                        else -> return JSONObject("""{"choices":[{"message":{"content":"已处理"}}]}""")
                    }
                    return JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject()
                        .put("tool_calls", org.json.JSONArray().put(JSONObject().put("id", "call_$request")
                            .put("type", "function").put("function", JSONObject()
                                .put("name", tool).put("arguments", args.toString())))))))
                }
            }

            assertNull(assistant.ask(sessionId, "这个月工资账户餐饮里外卖花了多少"))
            val offer = last()
            assertEquals(offer.optString("explanation"), "needs_clarification", offer.getString("status"))
            val choice = offer.getJSONObject("choice")
            assertEquals("estimate", choice.getString("field"))
            val estimateArgs = choice.getJSONObject("estimateArgs")
            assertEquals(from.toString(), estimateArgs.getString("from"))
            assertEquals(through.toString(), estimateArgs.getString("through"))
            assertEquals(salary.name, estimateArgs.getString("account"))
            assertEquals(salary.uid, choice.getJSONObject("estimateScope").getString("accountUid"))
            assertEquals(1000L, estimateArgs.getLong("amountMin"))
            assertEquals(4000L, estimateArgs.getLong("amountMax"))
            assertEquals(listOf("排除"), (0 until estimateArgs.getJSONArray("exclude").length())
                .map { estimateArgs.getJSONArray("exclude").getString(it) })
            assertFalse(offer.getString("explanation").contains("30.00"))
            assertEquals(0, offer.getJSONArray("cards").length())
            val messages = requestBodies.last().getJSONArray("messages")
            val toolMessages = (0 until messages.length()).map(messages::getJSONObject)
                .filter { it.optString("role") == "tool" }.map { JSONObject(it.getString("content")) }
            assertEquals(listOf("invalid_filter", "needs_clarification"), toolMessages.map { it.getString("status") })
            assertEquals(3, toolMessages.first().getInt("feedbackCode"))
            assertTrue(toolMessages.toString(), toolMessages.all { !it.has("summary") })
            assertFalse(requestBodies.toString().contains("合成外卖"))
            assertFalse(requestBodies.toString().contains("合成乙"))

            val beforeAccept = requestBodies.size
            assertNotNull(assistant.choose(sessionId, "estimate", "按可识别记录估算", -1))
            val offerIndex = assistant.sessions.load(sessionId)!!.getJSONArray("turns").length() - 1
            assertNull(assistant.choose(sessionId, "estimate", "按可识别记录估算", offerIndex))
            val answer = last()
            assertEquals(beforeAccept, requestBodies.size)
            assertEquals("ok", answer.getString("status"))
            assertTrue(answer.getString("explanation").contains("30.00 元"))
            val card = answer.getJSONArray("cards").getJSONObject(0)
            assertEquals(3000L, card.getJSONObject("totals").getLong("expense"))
            assertEquals(from.toString(), card.getString("from"))
            assertEquals(through.toString(), card.getString("through"))
            assertEquals(salary.uid, card.getJSONObject("detail").getString("accountUid"))
        } finally {
            assistant.cancel()
            assistant.transport = savedTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            accounts.forEach { app.store.deleteAccount(it.id) }
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(savedSettings.enabled, savedSettings.chatConsent, savedSettings.model,
                savedSettings.consentBaseUrl, savedSettings.summaryConsent, savedSettings.rawQuestionConsent)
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
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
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
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent, savedAssistant.rawQuestionConsent)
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
            assistant.save(saved.enabled, saved.chatConsent, saved.model, saved.consentBaseUrl, saved.summaryConsent, saved.rawQuestionConsent)
        }
    }
}
