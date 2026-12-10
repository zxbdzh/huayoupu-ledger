package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
import java.io.FileInputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class AssistantMemoryUiTest {
    @Test
    fun managesLocalPreferencesAndRequiresAnExplicitCurrentMerchantChoice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorConfig = assistant.settings.config()
        val priorTransport = assistant.transport
        val priorMemory = assistant.memory.profile()
        val priorSessions = assistant.sessions.sessions().map { it.getString("id") }.toSet()
        val ids = mutableListOf<Long>()
        val requests = CopyOnWriteArrayList<JSONObject>()
        val nickname = "合成称呼小禾"
        val merchant = "合成验收山谷咖啡"
        val oneDay = "合成验收同日茶馆"
        val note = "合成验收私有备注"
        val tag = "偏好验收${System.nanoTime().toString().takeLast(8)}"
        val url = "https://assistant.example.invalid/v1"
        val trigger = "最近常去的商户有哪些"
        val translation = "把『${trigger}』翻译成英文"
        val retryPaused = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        val pauseExplanation = AtomicBoolean()
        val narrowPeriod = AtomicBoolean()
        val violations = mutableListOf<String>()
        val style = "回答偏好：先给结论，正文尽量简短。"
        val args = JSONObject().put("days", 30).put("groupBy", "merchant").put("direction", "expense")
            .put("tags", JSONArray().put(tag)).toString()
        fun seed(name: String, daysAgo: Long, minute: Long, cents: Long) {
            val date = LocalDate.now().minusDays(daysAgo)
            val at = date.atStartOfDay(ZoneId.systemDefault()).plusMinutes(minute).toInstant().toEpochMilli()
            val record = LedgerRecord(
                capture = Capture(Source.MANUAL, "assistant-memory-ui-test", "", at),
                bill = ParsedBill(cents, Direction.EXPENSE, name, "餐饮", at, null, true, note, true),
                state = RecordState.POSTED,
                tags = listOf(tag),
            )
            ids += app.store.saveEdited(record).id
        }
        fun shot(web: WebUiProbe, name: String, sheet: Boolean) {
            if (InstrumentationRegistry.getArguments().getString("memoryScreenshots") != "true") return
            web.await("document.getElementById('sheet').open === $sheet && " +
                "!document.querySelector('#sheet.fluid-pending, #sheet.fluid-active') && " +
                "!document.querySelector('.asst-turn:last-child')?.getAnimations().some(a => a.playState === 'running')")
            web.run("window.memoryPainted=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.memoryPainted=true))")
            web.await("window.memoryPainted")
            instrumentation.uiAutomation.executeShellCommand("screencap -p").use { screenshot ->
                app.openFileOutput("$name.png", 0).use { out -> FileInputStream(screenshot.fileDescriptor).copyTo(out) }
            }
        }
        fun openMemory(web: WebUiProbe) {
            web.run("document.getElementById('asst-settings').click();document.getElementById('asst-memory-open').click()")
            web.await("document.getElementById('sheet').open && document.getElementById('asst-memory-save')")
        }
        fun closeMemoryAndSettings(web: WebUiProbe) {
            web.await("!document.getElementById('sheet').open")
            web.run("document.getElementById('asst-settings').click()")
            web.await("!document.getElementById('asst-question').disabled")
        }
        fun send(web: WebUiProbe, question: String) {
            web.await("!document.getElementById('asst-send').disabled")
            web.run("document.getElementById('asst-question').value=${JSONObject.quote(question)};document.getElementById('asst-send').click()")
        }
        fun awaitAnswer(web: WebUiProbe, turns: Int) {
            web.await("document.querySelectorAll('.asst-turn').length===$turns && " +
                "!document.getElementById('asst-question').disabled && document.querySelector('.asst-turn:last-child .asst-md')", 20_000)
        }
        fun ask(web: WebUiProbe, question: String, turns: Int) {
            send(web, question)
            awaitAnswer(web, turns)
        }
        fun choose(web: WebUiProbe, value: String) {
            web.run("Array.from(document.querySelectorAll('[data-choice-field=habit]')).find(e => e.textContent===${JSONObject.quote(value)}).click()")
            web.await("!document.querySelector('[data-choice-field=habit]') && !document.getElementById('asst-question').disabled")
        }
        fun newChat(web: WebUiProbe) {
            web.run("document.getElementById('asst-new').click()")
            web.await("document.querySelector('.asst-empty') && !document.getElementById('asst-question').disabled")
        }
        val lastAnswer = "document.querySelector('.asst-turn:last-child .asst-md').textContent"
        try {
            // 同日多笔的消费总额更高，仍不能被当成经常到访。
            for (i in 1L..3L) seed(oneDay, 1L, i, 40000 + i)
            for (i in 1L..3L) seed(merchant, i, 20L, 12300 + i)
            assistant.transport = object : AssistantTransport {
                override fun stream(url: String, apiKey: String, body: JSONObject): Flow<JSONObject> = flow {
                    // 模拟解释请求已发出但流没有内容，在普通请求回退前停用偏好。
                    val messages = body.getJSONArray("messages")
                    if (pauseExplanation.get() && (0 until messages.length()).any { messages.getJSONObject(it).optString("role") == "tool" }) {
                        requests += JSONObject(body.toString())
                        retryPaused.complete(Unit)
                        releaseRetry.await()
                    }
                }

                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests += JSONObject(body.toString())
                    val messages = body.getJSONArray("messages")
                    val hasTool = (0 until messages.length()).any { messages.getJSONObject(it).optString("role") == "tool" }
                    val message = when {
                        hasTool -> JSONObject().put("content", "已按商户整理。\n[[cards:breakdown]]")
                        messages.getJSONObject(0).getString("content").contains("本轮用户询问常去商户") ->
                            JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("id", "habit-test")
                                .put("function", JSONObject().put("name", "ledger_breakdown").put("arguments",
                                    if (narrowPeriod.get()) JSONObject(args).apply { remove("days"); put("period", "yesterday") }.toString() else args))))
                        else -> JSONObject().put("content", "你好。")
                    }
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))
                }
            }
            vision.save(false, false, "custom", url, "vision-test", 0,
                if (priorVision.hasApiKey) null else "synthetic-test-key")
            assistant.settings.save(true, true, "assistant-test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState === 'complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                newChat(web)
                openMemory(web)
                web.run("document.getElementById('asst-memory-active').checked=true;" +
                    "document.getElementById('asst-memory-name').value=${JSONObject.quote(nickname)};" +
                    "document.getElementById('asst-memory-style').value='brief';document.getElementById('asst-memory-save').click()")
                closeMemoryAndSettings(web)
                newChat(web)
                assertTrue(web.text("document.querySelector('.asst-empty p').textContent").contains(nickname))
                ask(web, "你好呀", 1)
                assertEquals(1, requests.size)
                assertFalse(requests.single().toString().contains("回答偏好"))
                assertEquals(2, requests.single().getJSONArray("messages").length())

                ask(web, trigger, 2)
                val offered = "document.querySelector('.asst-turn:last-child .asst-answer').textContent"
                assertTrue(web.text(offered).contains("要记住这个商户吗？"))
                assertTrue(web.text(offered).contains(merchant))
                assertFalse(assistant.memory.profile().merchants.contains(merchant))
                assertFalse(requests[1].toString().contains(style))
                assertTrue(requests[2].toString().contains(style))
                shot(web, "assistant-memory-offer", sheet = false)
                choose(web, "这次不记")
                assertTrue(web.text(lastAnswer).contains("这次不会记住"))
                assertFalse(assistant.memory.profile().merchants.contains(merchant))
                assertEquals(3, requests.size)

                newChat(web)
                ask(web, trigger, 1)
                val oldId = web.text("document.querySelector('.asst-session.active').dataset.id")
                assertTrue(web.text(offered).contains(merchant))
                newChat(web)
                val stale = web.value("JSON.parse(LedgerNative.assistantChoose(${JSONObject.quote(oldId)},'habit','记住商户',0)).ok")
                assertEquals("false", stale)
                assertFalse(assistant.memory.profile().merchants.contains(merchant))

                // 本轮仅查昨天；另外两天的消费不能借来凑够习惯门槛。
                narrowPeriod.set(true)
                ask(web, "昨天常去的商户有哪些", 1)
                if (web.value("document.querySelector('[data-choice-field=habit]') !== null") != "false") {
                    violations += "商户提议使用了本轮范围外的消费日"
                }
                narrowPeriod.set(false)
                newChat(web)
                ask(web, trigger, 1)
                choose(web, "记住商户")
                assertTrue(web.text(lastAnswer).contains("已记住"))
                assertEquals(priorMemory.merchants + merchant, assistant.memory.profile().merchants)
                assertFalse(assistant.memory.profile().merchants.contains(oneDay))
                newChat(web)
                val afterConsent = requests.size
                ask(web, "你记住了哪些商户？", 1)
                assertTrue(web.text(lastAnswer).contains(merchant))
                assertEquals(afterConsent, requests.size)
                openMemory(web)
                assertTrue(web.text("document.querySelector('.asst-memory ul').textContent").contains(merchant))
                shot(web, "assistant-memory-settings", sheet = true)
                web.run("document.getElementById('sheet').close();document.getElementById('asst-settings').click()")
                web.await("!document.getElementById('asst-question').disabled")
                ask(web, trigger, 2)
                val afterQuery = requests.size
                ask(web, "你能做什么", 3)
                assertTrue(web.text(lastAnswer).contains("我可以帮你查账"))
                val afterCapabilities = requests.size
                ask(web, translation, 4)
                val afterTranslation = requests.size
                val unrelatedHasCards = web.value("document.querySelector('.asst-turn:last-child .asst-card, .asst-turn:last-child [data-choice-field=habit]') !== null")
                ask(web, "『${trigger}』这句话是什么意思？", 5)
                val afterMeaning = requests.size
                ask(web, "那你是谁呢？", 6)
                val afterIdentity = requests.size
                ask(web, "${trigger}这句话是什么意思？", 7)
                ask(web, "常去的商户是什么意思？", 8)
                if (afterMeaning != afterTranslation || afterIdentity != afterMeaning || requests.size != afterIdentity) {
                    violations += "解释问句或身份闲聊发送了模型请求"
                }

                pauseExplanation.set(true)
                send(web, trigger)
                // 只有真的到达解释回合，关闭开关才测得到空流回退是否复用旧请求体。
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(15_000) { retryPaused.await() } }
                assertTrue(requests.last().toString().contains(style))
                openMemory(web)
                web.run("document.getElementById('asst-memory-active').checked=false;document.getElementById('asst-memory-save').click()")
                web.await("!document.getElementById('sheet').open")
                web.run("document.getElementById('asst-settings').click()")
                releaseRetry.complete(Unit)
                awaitAnswer(web, 9)
                pauseExplanation.set(false)
                assertEquals(false, requests.last().getBoolean("stream"))
                assertTrue(web.text(lastAnswer).contains("已按商户整理"))
                if (afterQuery != afterCapabilities || afterCapabilities != afterTranslation || unrelatedHasCards != "false") {
                    violations += "无关提问携带账目、偏好或商户提议"
                }
                if (requests.last().toString().contains("回答偏好")) violations += "停用后发出的解释回退请求仍带旧风格"
                assertTrue(violations.joinToString("；"), violations.isEmpty())
                newChat(web)
                assertFalse(web.text("document.querySelector('.asst-empty p').textContent").contains(nickname))
                ask(web, "你记住了哪些商户？", 1)
                assertTrue(web.text(lastAnswer).contains("已停用"))
                ask(web, trigger, 2)
                assertFalse(requests.last().toString().contains(style))
                openMemory(web)
                web.run("Array.from(document.querySelectorAll('[data-forget-merchant]')).find(e => e.parentElement.textContent.includes(${JSONObject.quote(merchant)})).click()")
                assertFalse(assistant.memory.profile().merchants.contains(merchant))

                // 核对最终传输请求，包含已保存之后及停用之后的查询。
                val sent = requests.joinToString("\n")
                listOf(nickname, merchant, oneDay, note).forEach { assertFalse("出站包含本机私有字段", sent.contains(it)) }
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.saveMemory(priorMemory.active, priorMemory.name, priorMemory.style)
            assistant.memory.forget(merchant)
            assistant.sessions.sessions().map { it.getString("id") }.filterNot { it in priorSessions }.forEach(assistant.sessions::delete)
            ids.forEach(app.store::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl,
                priorVision.model, priorVision.retries, null)
            if (!priorVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(priorConfig.enabled, priorConfig.chatConsent, priorConfig.model,
                priorConfig.consentBaseUrl, summaryConsent = priorConfig.summaryConsent, rawQuestionConsent = priorConfig.rawQuestionConsent)
            app.changed()
        }
    }
}
