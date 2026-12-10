package net.ankio.ledger.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.WebUiProbe
import net.ankio.ledger.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AssistantConsentUiTest {
    /** 撤销授权通过真实设置表单保存，不能只测设置对象而漏掉桥接层的拒绝分支。 */
    @Test
    fun revokingEitherConsentIsSavedAndBlocksQueriesUntilGrantedAgain() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorTransport = assistant.transport
        val priorSessions = assistant.sessions.sessions().map { it.getString("id") }.toSet()
        val requests = AtomicInteger()
        val url = "https://assistant.example.invalid/v1"
        try {
            assistant.transport = object : AssistantTransport {
                override suspend fun complete(url: String, apiKey: String, body: JSONObject): JSONObject {
                    requests.incrementAndGet()
                    return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", "你好。"))))
                }
            }
            vision.save(false, false, "custom", url, "test", 0, if (priorVision.hasApiKey) null else "synthetic-test-key")
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState==='complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("!document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-new').click()")
                web.await("document.querySelector('.asst-empty')")
                val session = web.text("document.querySelector('.asst-session.active').dataset.id")
                // 三项授权各自独立；原话授权撤销后同样必须立即拦住发送。
                for ((chat, summary, raw) in listOf(
                    Triple(true, true, false),
                    Triple(true, false, true),
                    Triple(false, true, true),
                    Triple(false, false, false),
                )) {
                    web.run("document.getElementById('asst-settings').click();document.getElementById('asst-consent').checked=$chat;document.getElementById('asst-summary-consent').checked=$summary;document.getElementById('asst-raw-consent').checked=$raw;document.getElementById('asst-save').click()")
                    val saved = assistant.settings.config()
                    assertTrue("保存撤销时应保留助手开关，由授权状态阻止发送", saved.enabled)
                    assertEquals("对话授权撤销必须保存", chat, saved.chatConsent)
                    // 对话未授权时，其余两项授权也必须同时失效。
                    assertEquals("统计摘要授权撤销必须保存", chat && summary, saved.summaryConsent)
                    assertEquals("原话授权撤销必须保存", chat && raw, saved.rawQuestionConsent)
                    web.await("document.getElementById('asst-question').disabled && document.getElementById('asst-send').disabled")
                    assertEquals("false", web.value("JSON.parse(LedgerNative.assistantAsk(${JSONObject.quote(session)},'本月花了多少')).ok"))
                    assertEquals("撤销后不得发送请求", 0, requests.get())
                    // 回读界面中的勾选，防止页面只禁用输入但实际授权仍保留。
                    assertEquals(chat.toString(), web.value("document.getElementById('asst-consent').checked"))
                    assertEquals((chat && summary).toString(), web.value("document.getElementById('asst-summary-consent').checked"))
                    assertEquals((chat && raw).toString(), web.value("document.getElementById('asst-raw-consent').checked"))
                    web.run("document.getElementById('asst-consent').checked=true;document.getElementById('asst-summary-consent').checked=true;document.getElementById('asst-raw-consent').checked=true;document.getElementById('asst-save').click()")
                    web.await("!document.getElementById('asst-question').disabled && !document.getElementById('asst-send').disabled")
                    assertTrue(assistant.settings.config().chatConsent && assistant.settings.config().summaryConsent &&
                        assistant.settings.config().rawQuestionConsent)
                }
                // 即使文本模型已清空，撤销也不能被“配置不完整”拦住。
                web.run("document.getElementById('asst-settings').click();document.getElementById('asst-model').value='';document.getElementById('asst-raw-consent').checked=false;document.getElementById('asst-save').click()")
                assertFalse("配置不完整时也应保存撤销", assistant.settings.config().rawQuestionConsent)
                assertTrue("清空模型应保存", assistant.settings.config().model.isEmpty())
                assertFalse(assistant.settings.allows(vision))
                assertEquals("false", web.value("JSON.parse(LedgerNative.assistantAsk(${JSONObject.quote(session)},'本月花了多少')).ok"))
                assertEquals(0, requests.get())
                web.run("document.getElementById('asst-model').value='test';document.getElementById('asst-raw-consent').checked=true;document.getElementById('asst-save').click()")
                web.await("!document.getElementById('asst-question').disabled")
                web.run("document.getElementById('asst-question').value='你好呀';document.getElementById('asst-send').click()")
                web.await("document.querySelector('.asst-turn:last-child .asst-md') && !document.getElementById('asst-question').disabled", 20_000)
                assertEquals("重新同意后可以正常使用", 1, requests.get())
            }
        } finally {
            assistant.cancel()
            assistant.transport = priorTransport
            assistant.sessions.sessions().map { it.getString("id") }.filterNot { it in priorSessions }.forEach(assistant.sessions::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl, priorVision.model, priorVision.retries, null)
            if (!priorVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model, priorAssistant.consentBaseUrl,
                summaryConsent = priorAssistant.summaryConsent, rawQuestionConsent = priorAssistant.rawQuestionConsent)
            app.changed()
            assertTrue("助手配置应恢复，不回显配置内容", priorAssistant == assistant.settings.config())
            assertTrue("模型配置应恢复，不回显配置内容", priorVision == vision.config())
        }
    }

    /**
     * 旧版本没有原话授权：页面必须显示为未勾选，并写清实际地址与原文范围；
     * 换服务地址后同一项授权不能沿用。
     */
    @Test
    fun legacyConsentAndAddressChangeRequireRawQuestionConsentAgain() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as LedgerApp
        val assistant = app.assistant
        val vision = app.visionSettings
        val priorVision = vision.config()
        val priorAssistant = assistant.settings.config()
        val priorSessions = assistant.sessions.sessions().map { it.getString("id") }.toSet()
        val url = "https://assistant.example.invalid/v1"
        val moved = "https://moved.example.invalid/v1"
        try {
            vision.save(false, false, "custom", url, "test", 0, if (priorVision.hasApiKey) null else "synthetic-test-key")
            // 旧版配置只有对话与统计授权；原话授权缺失时必须按未同意处理。
            assistant.settings.save(true, true, "test", url, summaryConsent = true, rawQuestionConsent = false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.await("window.LedgerUI && document.readyState==='complete' && document.querySelector('#month h1')", 45_000)
                web.run("go('assistant')")
                web.await("document.getElementById('asst-question').disabled")
                web.await("document.getElementById('asst-raw-consent')")
                assertEquals("旧配置不能自动获得原话授权", "false", web.value("document.getElementById('asst-raw-consent').checked"))
                assertEquals("已同意的两项保持勾选", "true", web.value("document.getElementById('asst-consent').checked && document.getElementById('asst-summary-consent').checked"))
                assertTrue("授权设置必须显示实际服务地址", web.text("document.getElementById('asst-service-address').textContent").contains(url))
                val disclosure = web.text("document.getElementById('asst-disclosure').textContent")
                assertTrue(disclosure, disclosure.contains("问题原文") && disclosure.contains("名称和金额"))
                // 未勾选原话授权时，即使其它两项已同意也不能发送。
                assertEquals("false", web.value("JSON.parse(LedgerNative.assistantAsk(document.querySelector('.asst-session.active').dataset.id,'本月花了多少')).ok"))
                web.run("document.getElementById('asst-raw-consent').checked=true;document.getElementById('asst-save').click()")
                web.await("!document.getElementById('asst-question').disabled")
                assertTrue(assistant.settings.config().rawQuestionConsent)
                // 换服务地址后同一次授权不能沿用；页面按新地址重新展示为未同意。
                vision.save(false, false, "custom", moved, "test", 0, null)
                web.run("go('ledger');go('assistant')")
                web.await("document.getElementById('asst-question').disabled")
                val snapshot = JSONObject(JSONArray("[${web.value("LedgerNative.assistantSnapshot()")}]").getString(0))
                assertFalse("换地址后不能回显旧的原话授权", snapshot.getBoolean("rawQuestionConsent"))
                web.await("document.getElementById('asst-raw-consent')")
                assertEquals("换地址后必须重新同意原话授权", "false", web.value("document.getElementById('asst-raw-consent').checked"))
                assertTrue(web.text("document.getElementById('asst-service-address').textContent").contains(moved))
            }
        } finally {
            assistant.cancel()
            assistant.sessions.sessions().map { it.getString("id") }.filterNot { it in priorSessions }.forEach(assistant.sessions::delete)
            vision.save(priorVision.enabled, priorVision.consent, priorVision.provider, priorVision.baseUrl, priorVision.model, priorVision.retries, null)
            if (!priorVision.hasApiKey) vision.clearApiKey()
            assistant.settings.save(priorAssistant.enabled, priorAssistant.chatConsent, priorAssistant.model, priorAssistant.consentBaseUrl,
                summaryConsent = priorAssistant.summaryConsent, rawQuestionConsent = priorAssistant.rawQuestionConsent)
            app.changed()
            assertTrue("助手配置应恢复，不回显配置内容", priorAssistant == assistant.settings.config())
            assertTrue("模型配置应恢复，不回显配置内容", priorVision == vision.config())
        }
    }
}
