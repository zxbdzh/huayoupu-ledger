package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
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
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AssistantReportUiTest {
    @Test
    fun monthlyTrendOpensOnlyTheSelectedMonthsMatchingRecords() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        assumeTrue(!priorVision.hasApiKey)
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("逐月餐饮合成验收").getString("id")
        val tag = "逐月验收${System.nanoTime().toString().takeLast(8)}"
        fun seed(day: String, merchant: String, amount: Long, category: String = "餐饮") {
            val at = LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "trend-ui-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, category, at, null, true, "", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        try {
            seed("2026-07-12", "合成七月餐饮", 3000)
            seed("2026-08-12", "合成八月餐饮", 5000)
            seed("2026-10-15", "合成十月餐饮", 8000)
            seed("2026-12-07", "合成截止日餐饮", 2000)
            seed("2026-12-06", "合成交通", 9900, "交通")
            seed("2026-12-08", "合成截止日后餐饮", 17600)
            val query = AssistantQueryService(app.store).execute("ledger_trend", JSONObject()
                .put("from", "2026-07-01").put("through", "2026-12-07").put("groupBy", "month")
                .put("category", "餐饮").put("direction", "expense").put("tags", JSONArray().put(tag)))
            val question = "7月起到现在，每个月餐饮花费多少钱"
            val index = assistant.sessions.startTurn(session, question)
            assistant.sessions.finishTurn(session, index, JSONObject().put("question", question)
                .put("status", "ok").put("state", "completed")
                .put("explanation", "统计范围：2026年7月1日到12月7日。本月尚未结束，仅统计到今天。")
                .put("cards", JSONArray().put(query.getJSONObject("card"))))
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "vision-test", 0, "synthetic-test-key")
            assistant.settings.save(true, true, "assistant-test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete'", 45_000)
                web.run("go('assistant')")
                web.await("document.querySelector('.asst-stats-toggle')")
                web.run("document.querySelector('.asst-stats-toggle').click()")
                fun shot(name: String, sheetOpen: Boolean) {
                    if (InstrumentationRegistry.getArguments().getString("reportScreenshots") != "true") return
                    web.await("document.getElementById('sheet').open === $sheetOpen && !document.querySelector('#sheet.fluid-pending, #sheet.fluid-active')")
                    // DOM 已就绪不代表入场动画结束，避免把尚未显现的内容当成验收画面。
                    web.await("Array.from(document.querySelectorAll('.asst-turn')).every(el => getComputedStyle(el).opacity === '1')")
                    web.run("window.reportPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.reportPainted=true))")
                    web.await("window.reportPainted")
                    instrumentation.uiAutomation.executeShellCommand("screencap -p").use { pfd ->
                        app.openFileOutput("$name.png", 0).use { out ->
                            java.io.FileInputStream(pfd.fileDescriptor).copyTo(out)
                        }
                    }
                }
                assertEquals("6", web.value("document.querySelectorAll('button.asst-trend').length"))
                // 展开入口出现时 WebView 仍可能在排首帧；先等实际可见和绘制，不放宽网格与触控尺寸要求。
                web.await("!document.querySelector('.asst-stats-body').hidden && document.fonts.status === 'loaded'")
                web.run("window.monthRowsPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.monthRowsPainted=true))")
                web.await("window.monthRowsPainted")
                val monthLayout = web.value("JSON.stringify(Array.from(document.querySelectorAll('button.asst-trend')).map(el => ({display:getComputedStyle(el).display,height:el.getBoundingClientRect().height,minHeight:getComputedStyle(el).minHeight,transform:getComputedStyle(el).transform})))")
                // WebView 浮点坐标可能把 48px 回成 47.999984px；仅容忍千分之一像素，不容忍实际缩小。
                assertEquals(monthLayout, "true", web.value("Array.from(document.querySelectorAll('button.asst-trend')).every(el => getComputedStyle(el).display === 'grid' && parseFloat(getComputedStyle(el).minHeight) >= 48 && el.getBoundingClientRect().height + 0.001 >= 48)"))
                assertEquals("¥0.00", web.text("document.querySelectorAll('.asst-trend .asst-amount')[2].textContent"))
                val month = "document.querySelector('.asst-trend[aria-label=\"2026年12月账单依据\"]')"
                web.run("$month.scrollIntoView({block:'center'})")
                shot("assistant-w1-monthly-trend", sheetOpen = false)
                web.run("$month.click()")
                web.await("document.querySelectorAll('[data-category-record]').length===1")
                assertEquals("合成截止日餐饮", web.text("document.querySelector('[data-category-record] b').textContent"))
                assertTrue(web.text("document.querySelector('.sheet-copy').textContent").contains("12-07"))
                shot("assistant-w1-month-evidence", sheetOpen = true)
                web.run("closeSheet(false);document.querySelectorAll('button.asst-trend')[2].click()")
                web.await("document.getElementById('sheet').open && document.querySelector('#sheet-content .empty-state')")
                assertEquals("暂无账单", web.text("document.querySelector('#sheet-content .empty-state').textContent"))
            }
        } finally {
            assistant.sessions.delete(session)
            ids.forEach { app.store.delete(it) }
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
        }
    }

    @Test
    fun estimateOffersScopeBeforeCalculatingAndAcceptanceShowsEvidence() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        assumeTrue(!priorVision.hasApiKey)
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val ids = mutableListOf<Long>()
        val session = assistant.sessions.create("外卖估算合成验收").getString("id")
        val tag = "估算验收${System.nanoTime().toString().takeLast(8)}"
        val at = LocalDate.now().withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun seed(amount: Long, merchant: String, note: String = "") {
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "estimate-ui-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, note = note, tags = listOf(tag),
            )).id
        }
        try {
            seed(1200, "合成外卖甲")
            seed(1800, "合成乙", "明确外卖")
            seed(6000, "合成堂食")
            seed(9000, "合成未知餐饮")
            val args = JSONObject().put("period", "this_month").put("direction", "expense")
                .put("groupBy", "month").put("keyword", "外卖").put("tags", JSONArray().put(tag)).toString()
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    val messages = body.getJSONArray("messages")
                    val lastUserIndex = (messages.length() - 1 downTo 0).firstOrNull {
                        messages.getJSONObject(it).optString("role") == "user"
                    } ?: -1
                    val toolCallAfterUser = (lastUserIndex + 1 until messages.length()).any {
                        messages.getJSONObject(it).optString("role") == "tool"
                    }
                    val message = if (lastUserIndex < 0 || !toolCallAfterUser) {
                        JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("id", "estimate-ui")
                            .put("function", JSONObject().put("name", "ledger_trend").put("arguments", args))))
                    } else {
                        JSONObject().put("content", "用户已同意，合计9999元")
                    }
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
                }
            }
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0, "synthetic-test-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                val turn = "document.querySelector('.asst-turn:last-child')"
                val note = "$turn.querySelector('.asst-note').textContent"
                fun offer() {
                    // 拒绝答复可能先于轮询解锁输入框；只有恢复可发送状态才算用户能发起下一轮。
                    web.await("!document.getElementById('asst-question').disabled && !document.getElementById('asst-send').disabled")
                    web.run("document.getElementById('asst-question').value='这个月外卖花了多少';document.getElementById('asst-send').click()")
                    try {
                        web.await("$turn?.querySelectorAll('[data-choice-field=estimate]:enabled').length === 2", 20_000)
                    } catch (failure: IllegalStateException) {
                        val state = web.value("JSON.stringify({turns:document.querySelectorAll('.asst-turn').length,inputDisabled:document.getElementById('asst-question').disabled,note:$turn?.querySelector('.asst-note')?.textContent,choices:Array.from($turn?.querySelectorAll('[data-choice-field]') || [], b => ({field:b.dataset.choiceField,disabled:b.disabled}))})")
                        throw AssertionError("估算提议未就绪：$state", failure)
                    }
                    val scope = web.text(note)
                    assertTrue(scope, scope.contains("本月") && scope.contains("外卖") && scope.contains("可能遗漏"))
                    assertFalse(scope, scope.contains("30.00") || scope.contains("9999"))
                    assertEquals("0", web.value("$turn.querySelectorAll('.asst-stats, .asst-report').length"))
                    assertEquals("按可识别记录估算 / 不估算", web.text("Array.from($turn.querySelectorAll('.asst-choice'), b => b.textContent).join(' / ')"))
                }
                fun shot(name: String) {
                    if (InstrumentationRegistry.getArguments().getString("reportScreenshots") != "true") return
                    // 等滚动与入场动画结束，避免截到还没显现的问答或弹层。
                    web.await("!document.querySelector('#sheet.fluid-pending, #sheet.fluid-active') && !$turn.getAnimations().some(a => a.playState === 'running')")
                    web.run("window.reportPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.reportPainted=true))")
                    web.await("window.reportPainted")
                    // 直接复制应用已绘制的窗口，避免与设备自动化占用同一个 UiAutomation 服务。
                    val copied = CountDownLatch(1)
                    val result = java.util.concurrent.atomic.AtomicInteger(-1)
                    lateinit var bitmap: android.graphics.Bitmap
                    instrumentation.runOnMainSync {
                        val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                            .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                            .filterIsInstance<MainActivity>().single()
                        val view = activity.window.decorView
                        bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                        android.view.PixelCopy.request(activity.window, bitmap, { status ->
                            result.set(status)
                            copied.countDown()
                        }, android.os.Handler(android.os.Looper.getMainLooper()))
                    }
                    assertTrue("窗口截图未完成", copied.await(5, TimeUnit.SECONDS))
                    assertEquals(android.view.PixelCopy.SUCCESS, result.get())
                    try {
                        java.io.File(app.getExternalFilesDir(null), "$name.png").outputStream().use {
                            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                offer()
                web.run("$turn.querySelector('[data-choice-value=不估算]').click()")
                web.await("document.querySelectorAll('.asst-turn').length === 2 && $note.includes('这次不估算')")
                assertFalse(web.text(note).contains("30.00"))
                assertEquals("0", web.value("$turn.querySelectorAll('.asst-stats, .asst-report').length"))

                offer()
                shot("assistant-w2-estimate-offer")
                web.run("$turn.querySelector('[data-choice-value=按可识别记录估算]').click()")
                web.await("document.querySelectorAll('.asst-turn').length === 4 && $turn.querySelector('[data-stats]')")
                val accepted = web.text(note)
                assertTrue(accepted, accepted.contains("30.00 元") && accepted.contains("可能遗漏"))
                assertFalse(accepted, accepted.contains("9999"))
                assertEquals("0", web.value("document.querySelectorAll('[data-choice-field=estimate]:enabled').length"))
                web.run("$turn.querySelector('[data-stats]').click()")
                shot("assistant-w2-estimate-result")
                val evidence = "$turn.querySelector('.asst-trend[aria-label], .asst-report-row[data-report-records]')"
                assertEquals("确认后应能查看同口径的本机账单依据", "true", web.value("Boolean($evidence)"))
                web.run("$evidence.click()")
                web.await("document.querySelectorAll('[data-category-record]').length === 2")
                val records = web.text("Array.from(document.querySelectorAll('[data-category-record] b'), el => el.textContent).sort().join(' / ')")
                assertEquals("合成乙 / 合成外卖甲", records)
                shot("assistant-w2-estimate-evidence")
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(session)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
            app.changed()
        }
    }

    @Test
    fun reportOpensExactCategoryAndAllRecordsInWebView() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val wroteSyntheticKey = !priorVision.hasApiKey
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val month = LocalDate.now().withDayOfMonth(1)
        val tag = "助手验收${System.nanoTime().toString().takeLast(8)}"
        val requests = mutableListOf<JSONObject>()
        val toolArgs = JSONObject().put("period", "this_month").put("baseline", "recent_three_months")
            .put("tags", JSONArray().put(tag)).toString()

        fun seed(date: LocalDate, amount: Long, category: String, merchant: String) {
            val at = date.atTime(1, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val record = LedgerRecord(
                capture = Capture(Source.MANUAL, "report-ui-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, category, at, null, true, "备注测试原文", true),
                state = RecordState.POSTED,
                tags = listOf(tag),
            )
            ids += app.store.saveEdited(record).id
        }
        fun shot(web: WebUiProbe, name: String, sheetOpen: Boolean = false) {
            if (InstrumentationRegistry.getArguments().getString("reportScreenshots") != "true") return
            // 账单节点先于弹层动画就绪，等变形结束再抓屏才能看到完整内容。
            web.await("document.getElementById('sheet').open === $sheetOpen && " +
                "!document.querySelector('#sheet.fluid-pending, #sheet.fluid-active') && " +
                "!document.querySelector('.asst-turn:last-child')?.getAnimations().some(a => a.playState === 'running')")
            web.run("window.reportPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.reportPainted=true))")
            web.await("window.reportPainted")
            // uiAutomation.takeScreenshot 会漏掉 WebView 的独立合成层（弹层标题整块缺失），
            // 改走 SurfaceFlinger 的 screencap 取真实合成画面。
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("screencap -p").use { pfd ->
                    app.openFileOutput("$name.png", 0).use { out ->
                        java.io.FileInputStream(pfd.fileDescriptor).copyTo(out)
                    }
                }
        }

        try {
            for (offset in 1L..3L) seed(month.minusMonths(offset), 12000, "餐饮", "合成历史账单")
            seed(month, 48500, "餐饮/外卖", "合成餐厅")
            seed(month, 16300, "购物", "合成商店")
            seed(month, 6200, "交通", "合成交通")
            seed(month.minusMonths(1), 9500, "交通", "合成上月交通")
            // 使用可控传输，任何请求都不会离开模拟器。
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests += JSONObject(body.toString())
                    val message = when (requests.size) {
                        1 -> JSONObject().put("tool_calls", JSONArray().put(
                            JSONObject().put("id", "report-test").put("function", JSONObject()
                                .put("name", "ledger_compare").put("arguments", toolArgs)),
                        ))
                        2 -> JSONObject().put("content", "本月支出高于近三个月月均，值得留意。\n[[cards:report]]")
                        else -> JSONObject().put("content", "本月账目已核对，暂不生成图表。")
                    }
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
                }
            }
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "vision-test", 0,
                if (wroteSyntheticKey) "synthetic-test-key" else null)
            assistant.settings.save(true, true, "assistant-test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                // 走用户的输入和发送入口，让报告经过正常的保存与轮询链路。
                web.run("document.getElementById('asst-question').value='这个月花多了吗';document.getElementById('asst-send').click()")
                web.await("document.querySelector('.asst-report') && !document.getElementById('asst-question').disabled", 20_000)
                val answer = web.text("document.querySelector('.asst-turn:last-child .asst-note').textContent")
                // 模型正文只验证它的受控趋势说明；精确金额和比较期间以本机卡片为准。
                assertTrue(answer, answer.contains("本月支出高于近三个月月均，值得留意。"))
                assertFalse(answer, answer.contains("账单看不出为什么"))
                assertFalse(answer, answer.contains("[[cards:"))
                val answerOrder = web.value("(() => { const turn=document.querySelector('.asst-turn:last-child'); const answer=turn.querySelector('.asst-answer'); const note=answer.querySelector('.asst-note'); const report=answer.querySelector('.asst-report'); return Boolean(note && report && (note.compareDocumentPosition(report) & Node.DOCUMENT_POSITION_FOLLOWING)) })()")
                assertEquals("说明顺序状态：$answerOrder", "true", answerOrder)
                assertEquals("¥710.00", web.text("document.querySelector('.asst-report-total strong').textContent"))
                val compare = web.text("document.querySelector('.asst-report-compare').textContent")
                assertTrue(compare, compare.contains("前三个月同期"))
                assertFalse(web.text("document.querySelector('.asst-report').textContent").contains("超预算"))
                assertEquals("3", web.value("document.querySelectorAll('.asst-report-row').length"))
                web.run("document.getElementById('asst-log').scrollTop=0")
                shot(web, "assistant-report")
                web.run("document.querySelector('.asst-report-row').click()")
                web.await("document.querySelectorAll('[data-category-record]').length===1")
                assertEquals("合成餐厅", web.text("document.querySelector('[data-category-record] b').textContent"))
                assertEquals(true, web.text("document.querySelector('[data-category-record] strong').textContent").contains("485"))
                shot(web, "assistant-report-category", sheetOpen = true)
                web.run("document.querySelector('[data-category-record]').click()")
                web.await("recordPanelOpen")
                web.run("cancelEditor()")
                web.await("!recordPanelOpen && document.querySelectorAll('[data-category-record]').length===1")
                // 旧报告继续保留快照；再次打开明细时汇总应按现时账本重查。
                seed(month, 2000, "餐饮/外卖", "后补合成账单")
                web.run("closeSheet(false);document.querySelector('.asst-report-open').click()")
                web.await("document.querySelectorAll('[data-category-record]').length===4")
                val summaryText = web.text("document.querySelector('.sheet-copy').textContent")
                assertTrue(summaryText, summaryText.contains("4 笔 · ¥ 730"))
                val headingVisible = web.value("(() => { const e=document.querySelector('#sheet-title'); const r=e.getBoundingClientRect(); return r.height>0 && r.top>=0 && r.bottom<=innerHeight && getComputedStyle(e).visibility==='visible' })()")
                val headingMetrics = web.text("""(() => { const e=document.querySelector('#sheet-title'); const r=e.getBoundingClientRect(); return JSON.stringify({rect:[r.x,r.y,r.width,r.height],visibility:getComputedStyle(e).visibility,display:getComputedStyle(e).display,open:document.querySelector('#sheet').open,classes:document.querySelector('#sheet').className}) })()""")
                assertTrue("heading=$headingMetrics", headingVisible == "true")
                val closeVisible = web.value("""(() => { const e=document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]'); const r=e.getBoundingClientRect(); return r.width>0 && r.height>0 && r.top>=0 && r.bottom<=innerHeight && getComputedStyle(e).visibility==='visible' })()""")
                val closeMetrics = web.text("""(() => { const e=document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]'); const r=e.getBoundingClientRect(); return JSON.stringify({rect:[r.x,r.y,r.width,r.height],visibility:getComputedStyle(e).visibility,display:getComputedStyle(e).display,open:document.querySelector('#sheet').open,classes:document.querySelector('#sheet').className}) })()""")
                assertTrue("close=$closeMetrics", closeVisible == "true")
                shot(web, "assistant-report-all", sheetOpen = true)
                web.run("""document.querySelector('#sheet .sheet-heading button[aria-label="关闭"]').click()""")
                web.await("!document.getElementById('sheet').open")
                assertEquals(2, requests.size)
                // 具名标签是模型传给工具的筛选参数，不作为数据泄露断言；只检查工具结果中的账单字段。
                val toolPayloads = requests.flatMap { request ->
                    val messages = request.getJSONArray("messages")
                    (0 until messages.length()).mapNotNull { messages.optJSONObject(it) }
                        .filter { it.optString("role") == "tool" }
                        .map { it.optString("content") }
                }.joinToString("\\n")
                assertTrue("工具结果载荷应包含数字摘要", toolPayloads.isNotBlank())
                listOf("餐饮/外卖", "购物", "交通", "合成餐厅", "合成历史账单", "后补合成账单", "备注测试原文").forEach {
                    assertFalse("工具结果出站载荷泄露 $it", toolPayloads.contains(it))
                }
                assertTrue("工具结果载荷包含 summary kind", toolPayloads.contains("\"kind\":\"report\""))
                assertTrue("匿名报告汇总字段可出站", toolPayloads.contains("\"current\":71000"))

                // 模型没有查账时，不能展示它声称已核对的文字，也不能沿用上一轮的报告卡。
                web.run("document.getElementById('asst-question').value='补充说明';document.getElementById('asst-send').click()")
                web.await("document.querySelectorAll('.asst-turn').length===2 && " +
                    "!document.getElementById('asst-question').disabled && " +
                    "document.querySelector('.asst-turn:last-child .asst-md')", 20_000)
                val followUp = web.text("document.querySelector('.asst-turn:last-child .asst-md').textContent")
                assertTrue(followUp, followUp.contains("我可以帮你查账"))
                assertFalse(followUp, followUp.contains("本月账目已核对"))
                assertEquals("0", web.value("document.querySelectorAll('.asst-turn:last-child .asst-report').length"))
                assertEquals(3, requests.size)
                shot(web, "assistant-report-text")

                // 让下一轮停在传输层，确认点击停止会取消请求并保留刚完成的报告。
                val entered = CountDownLatch(1)
                val cancelled = CountDownLatch(1)
                assistant.transport = object : AssistantTransport {
                    override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                        entered.countDown()
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.countDown()
                        }
                    }
                }
                web.run("closeSheet(false);document.getElementById('asst-question').value='再查一次';document.getElementById('asst-send').click()")
                assertTrue("本轮应进入可控传输", entered.await(10, TimeUnit.SECONDS))
                web.run("document.getElementById('asst-stop').click()")
                assertTrue("停止应取消传输", cancelled.await(10, TimeUnit.SECONDS))
                web.await("!document.getElementById('asst-question').disabled && " +
                    "document.querySelector('.asst-turn:last-child .asst-note')?.textContent === '已停止查询'")
                assertEquals("¥710.00", web.text("document.querySelector('.asst-report-total strong').textContent"))
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (wroteSyntheticKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, summaryConsent = priorAssistant.summaryConsent, rawQuestionConsent = priorAssistant.rawQuestionConsent)
            app.changed()
        }
    }

    /** 两期依据走与卡片完全相同的本机筛选，不退回只按月份和关键词的账单搜索。 */
    @Test
    fun comparisonOpensBothEvidencePeriodsAndWaitsForAdviceConsent() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val savedVision = vision.config()
        val savedAssistant = assistant.settings.config()
        val savedTransport = assistant.transport
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val tag = "对比验收${System.nanoTime().toString().takeLast(8)}"
        val month = LocalDate.now().withDayOfMonth(1)
        var requests = 0
        fun seed(date: LocalDate, amount: Long, name: String) {
            val at = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "compare-ui-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, name, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, tags = listOf(tag),
            )).id
        }
        try {
            seed(month, 3000, "本期合成账单")
            seed(month.minusMonths(1), 1000, "对比期合成账单")
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    val message = if (++requests == 1) JSONObject().put("tool_calls", JSONArray().put(
                        JSONObject().put("id", "compare-ui").put("function", JSONObject().put("name", "ledger_compare")
                            .put("arguments", JSONObject().put("period", "this_month").put("tags", JSONArray().put(tag)).toString()))))
                    else JSONObject().put("content", "你因为冲动消费花了9999元，建议不吃外卖。\n[[cards:none]]")
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
                }
            }
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "test", 0, if (savedVision.hasApiKey) null else "synthetic-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-question').value='本月比上月支出多多少';document.getElementById('asst-send').click()")
                web.await("document.querySelectorAll('[data-choice-field=advice]').length===2 && !document.getElementById('asst-question').disabled", 20_000)
                val text = web.text("document.getElementById('asst-log').textContent")
                assertTrue(text.contains("30.00") && text.contains("10.00") && text.contains("20.00"))
                assertFalse(text.contains("9999") || text.contains("冲动消费") || text.contains("建议不吃外卖"))
                assertEquals("0", web.value("document.querySelectorAll('.asst-report-tip').length"))
                web.run("document.querySelector('[data-stats]').click()")
                assertEquals("2", web.value("document.querySelectorAll('[data-report-records]').length"))
                for ((index, name) in listOf("本期合成账单", "对比期合成账单").withIndex()) {
                    web.run("document.querySelectorAll('[data-report-records]')[$index].click()")
                    web.await("document.querySelectorAll('[data-category-record]').length===1")
                    assertEquals(name, web.text("document.querySelector('[data-category-record] b').textContent"))
                    web.run("closeSheet(false)")
                    web.await("!document.getElementById('sheet').open")
                }
                web.run("document.querySelector('[data-choice-value=想听建议]').click()")
                web.await("document.querySelectorAll('.asst-turn').length===2 && !document.getElementById('asst-question').disabled", 20_000)
                val advice = web.text("document.querySelector('.asst-turn:last-child .asst-md').textContent")
                assertTrue(advice.contains("20.00 元") && advice.contains("一次性"))
                assertFalse(advice.contains("30.00") || advice.contains("10.00"))
                assertEquals(2, requests)
                assertEquals("true", web.value("document.querySelector('[data-choice-field=advice]').disabled"))
            }
        } finally {
            assistant.cancel()
            assistant.transport = savedTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(savedAssistant.enabled, savedAssistant.chatConsent, savedAssistant.model,
                savedAssistant.consentBaseUrl, savedAssistant.summaryConsent, savedAssistant.rawQuestionConsent)
            app.changed()
        }
    }

    /** 差额不足一分时页面必须显示涨跌，不能因为取整为 0 就写「持平」。 */
    @Test
    fun subCentDropIsShownAsDecreaseInsteadOfFlat() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val wroteSyntheticKey = !priorVision.hasApiKey
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val month = LocalDate.now().withDayOfMonth(1)
        val tag = "微额验收${System.nanoTime().toString().takeLast(8)}"
        val toolArgs = JSONObject().put("period", "this_month").put("baseline", "recent_three_months")
            .put("tags", JSONArray().put(tag)).toString()

        fun seed(date: LocalDate, amount: Long) {
            val at = date.atTime(1, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(
                LedgerRecord(
                    capture = Capture(Source.MANUAL, "report-ui-test", "", at),
                    bill = ParsedBill(amount, Direction.EXPENSE, "微额商户", "餐饮", at, null, true, "", true),
                    state = RecordState.POSTED,
                    tags = listOf(tag),
                )
            ).id
        }

        try {
            // 前三个月合计 4 分，本期 1 分：月均 1.33 分，差额取整为 0，但实际下降 25%。
            for ((offset, amount) in listOf(3L to 1L, 2L to 1L, 1L to 2L)) seed(month.minusMonths(offset).plusDays(1), amount)
            seed(month, 1)
            val requests = mutableListOf<JSONObject>()
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests += JSONObject(body.toString())
                    val message = if (requests.size == 1) JSONObject().put("tool_calls", JSONArray().put(
                        JSONObject().put("id", "sub-cent").put("function", JSONObject()
                            .put("name", "ledger_compare").put("arguments", toolArgs)),
                    )) else JSONObject().put("content", "本月支出较近三个月月均减少。\n[[cards:report]]")
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
                }
            }
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "vision-test", 0,
                if (wroteSyntheticKey) "synthetic-test-key" else null)
            assistant.settings.save(true, true, "assistant-test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-question').value='这个月花多了吗';document.getElementById('asst-send').click()")
                web.await("document.querySelector('.asst-report') && !document.getElementById('asst-question').disabled", 20_000)
                val compare = web.text("document.querySelector('.asst-report-compare').textContent")
                assertTrue(compare, compare.contains("减少"))
                assertFalse(compare, compare.contains("持平"))
                assertTrue(compare, compare.contains("25.0%"))
                assertEquals("两次模型请求后结束，不能重复消耗工具调用：${requests.size}", 2, requests.size)
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (wroteSyntheticKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, summaryConsent = priorAssistant.summaryConsent, rawQuestionConsent = priorAssistant.rawQuestionConsent)
            app.changed()
        }
    }

    /** 账单较多时回答按金额归纳商户，而不是罗列全部流水；截图供人工确认。 */
    @Test
    fun listAnswerSummarizesMerchantsWhenManyRows() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val wroteSyntheticKey = !priorVision.hasApiKey
        val ids = mutableListOf<Long>()
        val sessionId = assistant.sessions.create().getString("id")
        val month = LocalDate.now().withDayOfMonth(1)
        val tag = "归纳验收${System.nanoTime().toString().takeLast(8)}"

        fun seed(amount: Long, merchant: String) {
            val at = month.plusDays(2).atTime(1, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            ids += app.store.saveEdited(
                LedgerRecord(
                    capture = Capture(Source.MANUAL, "report-ui-test", "", at),
                    bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                    state = RecordState.POSTED,
                    tags = listOf(tag),
                )
            ).id
        }
        fun shot(web: WebUiProbe, name: String) {
            // 截图供人工验收，默认只跑业务断言，不占用模拟器的屏幕自动化服务。
            if (InstrumentationRegistry.getArguments().getString("reportScreenshots") != "true") return
            web.run("window.reportPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.reportPainted=true))")
            web.await("window.reportPainted")
            // 以 shell 身份直接写 /sdcard，宿主机 adb pull 才能取到；应用私有目录对 adb 不可见。
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("screencap -p /sdcard/$name.png").close()
        }

        try {
            // 金额从 10 元递增到 100 元，归纳结果应按金额从高到低排列。
            listOf("合成面馆", "合成烧烤", "合成火锅", "合成奶茶", "合成咖啡",
                "合成甜品", "合成水果", "合成早餐", "合成晚饭", "合成夜宵")
                .forEachIndexed { i, merchant -> seed(1000L * (i + 1), merchant) }
            val toolArgs = JSONObject().put("period", "this_month").put("tags", JSONArray().put(tag)).toString()
            // 第一次返回工具调用，第二次给文字收尾；一直返回工具调用会打到次数上限。
            var calls = 0
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    val message = if (calls++ == 0) {
                        JSONObject().put("tool_calls", JSONArray().put(
                            JSONObject().put("id", "summary-test").put("function", JSONObject()
                                .put("name", "ledger_list").put("arguments", toolArgs)),
                        ))
                    } else {
                        JSONObject().put("content", "查到了")
                    }
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
                }
            }
            val url = "https://assistant.example.invalid/v1"
            vision.save(false, false, "custom", url, "vision-test", 0,
                if (wroteSyntheticKey) "synthetic-test-key" else null)
            assistant.settings.save(true, true, "assistant-test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-question').value='这个月我吃了什么';document.getElementById('asst-send').click()")
                web.await("document.getElementById('asst-log').textContent.includes('主要花在') && " +
                    "!document.getElementById('asst-question').disabled", 20_000)
                val text = web.text("document.getElementById('asst-log').textContent")
                assertTrue(text, text.contains("共查到 10 笔账单"))
                assertTrue(text, text.contains("合计 550.00 元"))
                // 金额最高的三家必须排在最前，不能按流水顺序列举。
                val top = text.substringAfter("主要花在：")
                assertTrue("top=$top", top.startsWith("合成夜宵(100.00元)"))
                shot(web, "assistant-summary")
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.delete(sessionId)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (wroteSyntheticKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, summaryConsent = priorAssistant.summaryConsent, rawQuestionConsent = priorAssistant.rawQuestionConsent)
            app.changed()
        }
    }

    /** 真实模型在页面上完成外卖估算：确认前无金额，确认后可逐笔核对。 */
    @Test
    fun realModelTakeoutThroughWebUi() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        // W4 真实模型验收：使用应用内已配置模型，不注入受控传输。
        assumeTrue(priorVision.hasApiKey)
        val ids = mutableListOf<Long>()
        // 隔离应用只放合成账单；先清掉本月残留，金额才能逐笔核对。
        val monthStart = LocalDate.now().withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val nextMonth = LocalDate.now().plusMonths(1).withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        app.store.all().filter { it.bill.occurredAt in monthStart until nextMonth }.forEach { app.store.delete(it.id) }
        val session = assistant.sessions.create("真实模型页面验收").getString("id")
        assistant.showSession(session)
        val tag = "真实页面${System.nanoTime().toString().takeLast(8)}"
        val at = LocalDate.now().withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun seed(amount: Long, merchant: String, note: String = "") {
            ids += app.store.saveEdited(LedgerRecord(
                capture = Capture(Source.MANUAL, "real-ui-test", "", at),
                bill = ParsedBill(amount, Direction.EXPENSE, merchant, "餐饮", at, null, true, "", true),
                state = RecordState.POSTED, note = note, tags = listOf(tag),
            )).id
        }
        fun shot(web: WebUiProbe, name: String) {
            if (InstrumentationRegistry.getArguments().getString("reportScreenshots") != "true") return
            web.run("window.reportPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.reportPainted=true))")
            web.await("window.reportPainted")
            instrumentation.uiAutomation.executeShellCommand("screencap -p").use { pfd ->
                app.openFileOutput("$name.png", 0).use { out ->
                    java.io.FileInputStream(pfd.fileDescriptor).copyTo(out)
                }
            }
        }
        try {
            seed(1200, "合成外卖甲")
            seed(1800, "合成乙", "明确外卖")
            seed(6000, "合成堂食")
            seed(9000, "合成未知餐饮")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete'", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled", 30_000)
                val turn = "document.querySelector('.asst-turn:last-child')"
                web.run("document.getElementById('asst-question').value='这个月外卖花了多少';document.getElementById('asst-send').click()")
                // 真实模型先给无金额的范围提议，金额只在用户确认后由本机重放。
                web.await("$turn?.querySelectorAll('[data-choice-field=estimate]:enabled').length === 2", 120_000)
                val scope = web.text("$turn.querySelector('.asst-note').textContent")
                assertTrue(scope, scope.contains("外卖"))
                assertFalse(scope, scope.contains("30.00"))
                assertEquals("0", web.value("$turn.querySelectorAll('.asst-stats, .asst-report').length"))
                shot(web, "assistant-w4-takeout-offer")
                web.run("$turn.querySelector('[data-choice-field=estimate]').click()")
                // 确认后由本机按同一范围重放：1200 + 1800 = 30 元两笔。
                web.await("$turn.querySelector('.asst-stats') && !document.getElementById('asst-question').disabled", 120_000)
                val result = web.text("$turn.textContent")
                assertTrue(result, result.contains("30.00"))
                shot(web, "assistant-w4-takeout-result")
            }
        } finally {
            assistant.cancel()
            assistant.sessions.delete(session)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model,
                priorAssistant.consentBaseUrl, priorAssistant.summaryConsent, priorAssistant.rawQuestionConsent)
        }
    }
}
