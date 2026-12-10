package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.core.*
import net.ankio.ledger.data.LedgerRecord
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

/** 用手机实际会话、账本和发送入口跑同一段对话，模型端完全由本测试替代。 */
@RunWith(AndroidJUnit4::class)
class PhaseOneChatIntegrationTest {
    private fun at(day: String): Long =
        LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun waitForIdle(assistant: AssistantController) {
        val end = android.os.SystemClock.elapsedRealtime() + 10_000
        while (assistant.isRunning && android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(30)
        assertFalse("助手仍在执行上一问", assistant.isRunning)
    }

    @Test fun compactedHistoryUsesOnlyApprovedHintsAtTheActualTransport() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val prior = vision.config()
        val config = assistant.settings.config()
        val priorTransport = assistant.transport
        val destination = "https://compact.invalid/v1"
        val session = assistant.sessions.create("合成摘要验收").getString("id")
        val requests = CopyOnWriteArrayList<JSONObject>()
        try {
            vision.save(false, false, "custom", destination, "test", 0, if (prior.hasApiKey) null else "synthetic-test-key")
            assistant.settings.save(true, true, "test", destination, true, true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests += JSONObject(body.toString())
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", "上周餐饮"))))
                }
            }
            repeat(52) { i ->
                val q = "上周餐饮，合成暗号 87654.32 元。".repeat(12)
                val n = assistant.sessions.startTurn(session, q)
                assistant.sessions.finishTurn(session, n, JSONObject().put("question", q).put("status", "ok")
                    .put("state", "completed").put("source", if (i == 0) "action" else "typed")
                    .put("destination", if (i == 1) "https://other.invalid" else destination)
                    .put("explanation", "旧回答回显明细").put("cards", JSONArray().put(JSONObject().put("note", "合成原始备注"))))
            }
            assertNull(assistant.ask(session, "谢谢"))
            val end = android.os.SystemClock.elapsedRealtime() + 10_000
            while (assistant.sessions.load(session)?.optString("summaryDestination") != destination &&
                android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(30)
            assertEquals(destination, assistant.sessions.load(session)!!.optString("summaryDestination"))
            val body = requests.single().toString()
            assertTrue(body.contains("上周"))
            for (secret in listOf("合成暗号", "87654", "旧回答回显明细", "合成原始备注")) assertFalse(body.contains(secret))
        } finally {
            assistant.cancel(); assistant.sessions.delete(session); assistant.transport = priorTransport
            vision.save(prior.enabled, prior.consent, prior.provider, prior.baseUrl, prior.model, prior.retries, null)
            if (!prior.hasApiKey) vision.clearApiKey()
            assistant.settings.save(config.enabled, config.chatConsent, config.model, config.consentBaseUrl, config.summaryConsent, config.rawQuestionConsent)
        }
    }

    /** 退款先问口径：两种算法并排给按钮，金额仍由本机算。 */
    @Test fun refundQuestionOffersTwoTimeBasesThenAnswersLocally() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val oldVision = vision.config()
        val oldConfig = assistant.settings.config()
        val oldTransport = assistant.transport
        val requests = CopyOnWriteArrayList<JSONObject>()
        val session = assistant.sessions.create("退款口径验收").getString("id")
        val url = "https://refund.invalid/v1"
        val payment = ParsedBill(10000, Direction.EXPENSE, "合成退款商户", "餐饮", at("2026-11-02"), "SYNTH-REFUND-1", true, "", true)
        val capture = Capture(Source.OCR, "shake:com.tencent.mm", "合成付款页面", at("2026-11-02"))
        val created = mutableListOf<Long>()
        try {
            created += (app.store.ingest(capture, payment) as net.ankio.ledger.data.IngestResult.Saved).record.id
            app.store.ingest(capture.copy(text = "合成退款页", receivedAt = at("2026-11-05")),
                payment.copy(amountCents = 8000, refund = net.ankio.ledger.core.RefundInfo("wechat", 10000, 2000)))
            assistant.showSession(session)
            vision.save(false, false, "custom", url, "test", 0, if (oldVision.hasApiKey) null else "synthetic-test-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests += JSONObject(body.toString())
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", "好的。"))))
                }
            }
            assertNull(assistant.ask(session, "上个月退了多少钱"))
            waitForIdle(assistant)
            val turn = assistant.sessions.load(session)!!.getJSONArray("turns").let { it.getJSONObject(it.length() - 1) }
            assertEquals("needs_clarification", turn.optString("status"))
            assertEquals("refundKind", turn.getJSONObject("choice").optString("field"))
            assertEquals("不重算金额也不问模型", 0, requests.size)
            ActivityScenario.launch(net.ankio.ledger.ui.MainActivity::class.java).use { scenario ->
                val web = net.ankio.ledger.WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("document.querySelector('[data-choice-field=refundKind]')")
                assertEquals("2", web.value("document.querySelectorAll('[data-choice-field=refundKind]').length"))
                if (InstrumentationRegistry.getArguments().getString("phaseOneScreenshot") != "true") return@use
                // 主题可能残留上一轮，截图前显式指定，避免深浅对照失真。
                val dark = InstrumentationRegistry.getArguments().getString("darkChat") == "true"
                web.run("document.documentElement.dataset.theme='${if (dark) "dark" else "light"}'")
                android.os.SystemClock.sleep(650)
                web.run("window.phaseOnePaint=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.phaseOnePaint=true))")
                web.await("window.phaseOnePaint")
                val copied = java.util.concurrent.CountDownLatch(1)
                var status = -1
                lateinit var bitmap: android.graphics.Bitmap
                scenario.onActivity { activity ->
                    val view = activity.window.decorView
                    bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                    android.view.PixelCopy.request(activity.window, bitmap, { result -> status = result; copied.countDown() },
                        android.os.Handler(android.os.Looper.getMainLooper()))
                }
                try {
                    assertTrue(copied.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(android.view.PixelCopy.SUCCESS, status)
                    java.io.File(app.getExternalFilesDir(null), "phase-one-refund.png").outputStream().use {
                        assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
            }
        } finally {
            assistant.cancel(); assistant.transport = oldTransport
            assistant.sessions.delete(session)
            app.store.all().filter { it.capture.receivedAt == at("2026-11-02") && it.bill.merchant == "合成退款商户" }
                .forEach { app.store.delete(it.id) }
            created.forEach { if (app.store.get(it) != null) app.store.delete(it) }
            vision.save(oldVision.enabled, oldVision.consent, oldVision.provider, oldVision.baseUrl, oldVision.model, oldVision.retries, null)
            if (!oldVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(oldConfig.enabled, oldConfig.chatConsent, oldConfig.model, oldConfig.consentBaseUrl,
                oldConfig.summaryConsent, oldConfig.rawQuestionConsent)
        }
    }

    /** 按次证据：只发勾选字段，且只作用于这一问；下一问不重发。 */
    @Test fun selectedEvidenceSendsOnlyCheckedFieldsForOneTurn() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val oldVision = vision.config()
        val oldConfig = assistant.settings.config()
        val oldTransport = assistant.transport
        val requests = CopyOnWriteArrayList<JSONObject>()
        val session = assistant.sessions.create("证据授权验收").getString("id")
        val url = "https://evidence.invalid/v1"
        try {
            val at = at("2026-11-30")
            val row = JSONObject().put("id", 1L).put("uid", "11111111-1111-4111-8111-111111111111")
                .put("merchant", "合成茶馆甲").put("category", "餐饮").put("amount", 9000L)
                .put("direction", "EXPENSE").put("occurredAt", at).put("state", "POSTED")
            val card = JSONObject().put("kind", "list").put("sort", "amount").put("presentation", "inlineRecords")
                .put("from", "2026-11-30").put("through", "2026-12-06")
                .put("filters", JSONArray()).put("rows", JSONArray().put(row))
            val index = assistant.sessions.startTurn(session, "上周哪类花得最多？")
            assistant.sessions.finishTurn(session, index, JSONObject().put("question", "上周哪类花得最多？")
                .put("state", "completed").put("status", "ok").put("explanation", "餐饮最多。")
                .put("cards", JSONArray().put(card)).put("createdAt", System.currentTimeMillis()))
            assistant.showSession(session)
            vision.save(false, false, "custom", url, "test", 0, if (oldVision.hasApiKey) null else "synthetic-test-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests += JSONObject(body.toString())
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", "好。"))))
                }
            }
            // 只勾日期和金额：商户与分类必须留在手机。
            assertNull(assistant.askWithEvidence(session, "这笔为什么这么贵？", 0, 0, 0, setOf("date", "amount")))
            waitForIdle(assistant)
            val sent = requests.single().toString()
            assertTrue(sent, sent.contains("2026-11-30"))
            assertTrue(sent, sent.contains("90.00"))
            assertFalse("未勾选的商户不能出站", sent.contains("合成茶馆甲"))
            // 系统提示里本来就有分类示例词，只检查证据那条消息本身。
            val messages = requests.single().getJSONArray("messages")
            val evidence = (0 until messages.length()).map { messages.getJSONObject(it) }
                .single { it.optString("role") == "user" && it.optString("content").contains("用户勾选允许发送的账单") }
            val evidenceText = evidence.getString("content")
            assertTrue(evidenceText, evidenceText.contains("日期 2026-11-30"))
            assertTrue(evidenceText, evidenceText.contains("金额 90.00 元"))
            assertFalse("未勾选的分类不能进证据", evidenceText.contains("分类"))
            assertFalse("未勾选的商户不能进证据", evidenceText.contains("商户"))

            // 下一问不带证据。
            requests.clear()
            assertNull(assistant.ask(session, "那上个月呢"))
            waitForIdle(assistant)
            val next = requests.single().toString()
            assertFalse("证据只服务当问", next.contains("90.00"))
            assertFalse(next.contains("合成茶馆甲"))

            ActivityScenario.launch(net.ankio.ledger.ui.MainActivity::class.java).use { scenario ->
                val web = net.ankio.ledger.WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("document.querySelector('[data-evidence-turn]')")
                web.run("document.querySelector('[data-evidence-turn]').click()")
                web.await("document.getElementById('sheet').open && document.querySelector('[data-evidence-field=amount]')")
                assertEquals("只给勾选的四项", "4", web.value("document.querySelectorAll('[data-evidence-field]').length"))
                if (InstrumentationRegistry.getArguments().getString("phaseOneScreenshot") != "true") return@use
                val dark = InstrumentationRegistry.getArguments().getString("darkChat") == "true"
                web.run("document.documentElement.dataset.theme='${if (dark) "dark" else "light"}'")
                android.os.SystemClock.sleep(650)
                web.run("window.phaseOnePaint=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.phaseOnePaint=true))")
                web.await("window.phaseOnePaint")
                val copied = java.util.concurrent.CountDownLatch(1)
                var status = -1
                lateinit var bitmap: android.graphics.Bitmap
                scenario.onActivity { activity ->
                    val view = activity.window.decorView
                    bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                    android.view.PixelCopy.request(activity.window, bitmap, { result -> status = result; copied.countDown() },
                        android.os.Handler(android.os.Looper.getMainLooper()))
                }
                try {
                    assertTrue(copied.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(android.view.PixelCopy.SUCCESS, status)
                    java.io.File(app.getExternalFilesDir(null), "phase-one-evidence.png").outputStream().use {
                        assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
            }
        } finally {
            assistant.cancel(); assistant.transport = oldTransport
            assistant.sessions.delete(session)
            vision.save(oldVision.enabled, oldVision.consent, oldVision.provider, oldVision.baseUrl, oldVision.model, oldVision.retries, null)
            if (!oldVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(oldConfig.enabled, oldConfig.chatConsent, oldConfig.model, oldConfig.consentBaseUrl,
                oldConfig.summaryConsent, oldConfig.rawQuestionConsent)
        }
    }

    @Test fun typedRankingDrillAndPeriodSwitchStayBoundToDisplayedRows() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val oldVision = vision.config()
        val oldConfig = assistant.settings.config()
        val oldTransport = assistant.transport
        val requests = CopyOnWriteArrayList<JSONObject>()
        val session = assistant.sessions.create("三轮指代验收").getString("id")
        val records = mutableListOf<Long>()
        val url = "https://phase-one.invalid/v1"
        val greeting = "最近搬家，感觉开销有点乱。"
        val ranking = "帮我看看上周哪类花得最多。"
        fun response(message: JSONObject) = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
        fun seed(day: LocalDate, cents: Long, merchant: String, category: String) {
            val at = day.atTime(10, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val record = app.store.saveEdited(LedgerRecord(capture = Capture(Source.MANUAL, "phase-one-test", "", at),
                bill = ParsedBill(cents, Direction.EXPENSE, merchant, category, at, null, true, "", true),
                note = "合成备注不出站", state = RecordState.POSTED))
            records += record.id
        }
        fun ask(q: String): JSONObject {
            assertNull(assistant.ask(session, q))
            val end = android.os.SystemClock.elapsedRealtime() + 10_000
            while (android.os.SystemClock.elapsedRealtime() < end) {
                val turns = assistant.sessions.load(session)!!.getJSONArray("turns")
                val turn = turns.getJSONObject(turns.length() - 1)
                if (turn.optString("state") != "running") {
                    assertEquals(turn.toString(), "ok", turn.optString("status"))
                    return turn
                }
                Thread.sleep(30)
            }
            throw AssertionError("合成对话未结束")
        }
        try {
            assistant.showSession(session)
            vision.save(false, false, "custom", url, "test", 0, if (oldVision.hasApiKey) null else "synthetic-test-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests += JSONObject(body.toString())
                    if (!body.has("tools")) return response(JSONObject().put("content", "搬家要张罗的事不少。想先看看哪段时间的开销？"))
                    val messages = body.getJSONArray("messages")
                    val hasTool = (0 until messages.length()).any { messages.getJSONObject(it).optString("role") == "tool" }
                    if (hasTool) return response(JSONObject().put("content", "已核对。"))
                    return response(JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("id", "call_1")
                        .put("type", "function").put("function", JSONObject().put("name", "ledger_breakdown")
                            .put("arguments", """{"period":"last_week","direction":"expense","groupBy":"category"}""")))))
                }
            }
            val today = LocalDate.now()
            val week = today.minusDays(today.dayOfWeek.value.toLong() - 1).minusWeeks(1)
            val lastMonth = today.withDayOfMonth(1).minusMonths(1)
            seed(week, 9000, "合成茶馆甲", "餐饮")
            seed(week.plusDays(1), 8000, "合成茶馆乙", "餐饮")
            seed(week.plusDays(2), 6000, "合成巴士丙", "交通")
            seed(lastMonth.plusDays(1), 15000, "合成上月茶馆甲", "餐饮")
            seed(lastMonth.plusDays(2), 12000, "合成上月茶馆乙", "餐饮")
            assertTrue(ask(greeting).getString("explanation").contains("搬家"))
            assertFalse(requests.single().has("tools"))
            assertTrue(requests.single().getJSONArray("messages").getJSONObject(0).getString("content").contains("小谱"))
            val first = ask(ranking)
            val firstCard = first.getJSONArray("cards").getJSONObject(0)
            assertEquals("餐饮", firstCard.getJSONArray("rows").getJSONObject(0).getString("name"))
            val remoteCount = requests.size
            val second = ask("那一类最大的两笔呢？").getJSONArray("cards").getJSONObject(0)
            assertEquals(week.toString(), second.getString("from"))
            assertEquals(listOf(9000L, 8000L), (0..1).map { second.getJSONArray("rows").getJSONObject(it).getLong("amount") })
            val third = ask("换成上个月。").getJSONArray("cards").getJSONObject(0)
            assertEquals(lastMonth.toString(), third.getString("from"))
            assertEquals(listOf(15000L, 12000L), (0..1).map { third.getJSONArray("rows").getJSONObject(it).getLong("amount") })
            assertEquals("不为局部明细重发模型请求", remoteCount, requests.size)
            assertNull(assistant.ask(session, "为什么多了，还能怎么省？"))
            waitForIdle(assistant)
            val last = assistant.sessions.load(session)!!.getJSONArray("turns").let { it.getJSONObject(it.length() - 1) }
            assertEquals("needs_clarification", last.optString("status"))
            // 明细样本不能解释整月涨跌：给出可点基准，用户不用重新打字。
            val reason = last.optJSONObject("choice")
            assertEquals("reason", reason.optString("field"))
            assertEquals("跟上一个月比", reason.getJSONArray("candidates").getString(0))
            // 用固定间隔的真实结果组成两组回复，覆盖分组边界，避免截图依赖运行时间。
            val history = assistant.sessions.load(session)!!.getJSONArray("turns")
            val noon = today.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            for (i in 0 until history.length()) {
                val offset = if (i < 2) i * 1000L else (5 * 60 + i) * 1000L
                assistant.sessions.finishTurn(session, i, history.getJSONObject(i).put("createdAt", noon + offset))
            }
            ActivityScenario.launch(net.ankio.ledger.ui.MainActivity::class.java).use { scenario ->
                val web = net.ankio.ledger.WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("document.querySelectorAll('.asst-turn').length >= 4")
                val drill = "document.querySelectorAll('.asst-turn')[2]"
                web.await("$drill.querySelector('.asst-answer .asst-identity img')?.naturalWidth > 0")
                assertEquals("小谱", web.text("$drill.querySelector('.asst-identity').textContent"))
                assertEquals("连续追问只在每组开头署名", "0,2", web.text("[...document.querySelectorAll('.asst-turn')].flatMap((t,i)=>t.querySelector('.asst-identity')?[i]:[]).join(',')"))
                val rows = "$drill.querySelectorAll('.asst-records .asst-row-open')"
                assertEquals("2", web.value("$rows.length"))
                assertEquals("¥90.00", web.text("$rows[0].querySelector('.asst-record-amount').textContent"))
                assertEquals("¥80.00", web.text("$rows[1].querySelector('.asst-record-amount').textContent"))
                assertEquals("true", web.value("$rows[0].offsetHeight>=48 && !$drill.querySelector('[data-stats]')"))
                assertFalse(web.text("$drill.querySelector('.asst-md').textContent").contains("合成茶馆"))
                val theme = web.text("document.documentElement.dataset.theme || 'light'")
                web.run("document.documentElement.dataset.theme='dark'")
                assertEquals("深色分类图标不能遮住商户", "true", web.value("$rows[0].querySelector('.category-icon').getBoundingClientRect().right <= $rows[0].querySelector('.asst-name').getBoundingClientRect().left"))
                assertEquals("深色发送按钮应沿用同一触点宽度", "48", web.value("document.getElementById('asst-send').offsetWidth"))
                if (InstrumentationRegistry.getArguments().getString("darkChat") != "true") web.run("document.documentElement.dataset.theme=${JSONObject.quote(theme)}")
                if (InstrumentationRegistry.getArguments().getString("phaseOneScreenshot") != "true") return@use
                android.os.SystemClock.sleep(650)
                fun capture(name: String, scroll: String) {
                    web.run("$scroll.scrollIntoView({block:'start',behavior:'instant'})")
                    web.await("Array.from(document.querySelectorAll('.asst-turn')).every(t=>Number(getComputedStyle(t).opacity)>.95)")
                    web.run("window.phaseOnePaint=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.phaseOnePaint=true))")
                    web.await("window.phaseOnePaint")
                    val copied = java.util.concurrent.CountDownLatch(1)
                    var status = -1
                    lateinit var bitmap: android.graphics.Bitmap
                    scenario.onActivity { activity ->
                        val view = activity.window.decorView
                        bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                        android.view.PixelCopy.request(activity.window, bitmap, { result -> status = result; copied.countDown() },
                            android.os.Handler(android.os.Looper.getMainLooper()))
                    }
                    try {
                        assertTrue(copied.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        assertEquals(android.view.PixelCopy.SUCCESS, status)
                        java.io.File(app.getExternalFilesDir(null), name).outputStream().use {
                            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                        }
                    } finally { bitmap.recycle() }
                }
                capture("phase-one-chat.png", "document.querySelectorAll('.asst-turn')[2]")
                // 「为什么多了」这一轮：可点基准，用户不用重新打字。
                val reasonTurn = "[...document.querySelectorAll('.asst-turn')].find(t=>t.querySelector('[data-choice-field=reason]'))"
                web.await(reasonTurn)
                assertEquals("想按完整期间核对，先选一段来比：",
                    web.text("$reasonTurn.querySelector('.asst-choices').previousElementSibling.textContent"))
                assertEquals("跟上一个月比", web.text("$reasonTurn.querySelector('[data-choice-field=reason]').textContent"))
                capture("phase-one-reason.png", reasonTurn)
            }
            // 截图后再问收尾问题，保证截图里那一轮仍是最后一轮、按钮可用。
            assertEquals("不客气。", ask("谢谢").getString("explanation"))
            assertEquals("我是小谱，花有谱的记账搭子。", ask("你叫什么名字？").getString("explanation"))
            assertEquals(remoteCount, requests.size)
            val later = requests.drop(1).joinToString()
            assertFalse(later.contains(greeting))
            assertFalse(later.contains("合成茶馆"))
            assertFalse(later.contains("合成备注"))
        } finally {
            assistant.cancel()
            assistant.transport = oldTransport
            assistant.sessions.delete(session)
            records.forEach(app.store::delete)
            vision.save(oldVision.enabled, oldVision.consent, oldVision.provider, oldVision.baseUrl, oldVision.model, oldVision.retries, null)
            if (!oldVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(oldConfig.enabled, oldConfig.chatConsent, oldConfig.model, oldConfig.consentBaseUrl,
                oldConfig.summaryConsent, oldConfig.rawQuestionConsent)
        }
    }
}
