package net.ankio.ledger.assistant

import android.content.Context
import net.ankio.ledger.ocr.VisionAiSettings

/** 助手本地配置；服务凭据复用视觉 AI 的加密 Key，对话、统计摘要和用户原话分别授权。 */
data class AssistantConfig(
    val enabled: Boolean = false,
    val chatConsent: Boolean = false,
    val model: String = "",
    /** 授权时记录的服务地址；地址变更后需重新授权。 */
    val consentBaseUrl: String = "",
    /** 旧版只授权对话，缺少统计摘要授权时仍需单独确认。 */
    val summaryConsent: Boolean = false,
    /** 原话授权：只有明确同意后，本轮用户输入才按原样出站；旧记录没有该字段，一律按未同意处理。 */
    val rawQuestionConsent: Boolean = false,
)

/** 助手的授权独立于视觉 AI 的截图授权。 */
class AssistantSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("assistant", Context.MODE_PRIVATE)

    fun config(): AssistantConfig {
        // 一次读取所有字段，避免保存期间把新授权与旧地址拼成同一份快照。
        val saved = preferences.all
        return AssistantConfig(
            enabled = saved["enabled"] == true,
            chatConsent = saved["chatConsent"] == true,
            model = saved["model"] as? String ?: "",
            consentBaseUrl = saved["consentBaseUrl"] as? String ?: "",
            summaryConsent = saved["summaryConsent"] == true,
            // 旧记录没有这一项，读取时按未同意处理，不因升级而默许原样发送。
            rawQuestionConsent = saved["rawQuestionConsent"] == true,
        )
    }

    fun allows(shared: VisionAiSettings): Boolean = synchronized(shared) {
        allows(config(), shared.config().baseUrl, shared.apiKey())
    }

    /** 用实际要发送的配置快照验权，检查后不要重读目标地址或授权。 */
    fun allows(config: AssistantConfig, baseUrl: String, apiKey: String?): Boolean =
        config.enabled && config.chatConsent && config.summaryConsent && config.rawQuestionConsent &&
            config.model.isNotBlank() && baseUrl.isNotBlank() && config.consentBaseUrl == baseUrl && !apiKey.isNullOrBlank()

    @JvmOverloads
    @Synchronized
    fun save(
        enabled: Boolean,
        chatConsent: Boolean,
        model: String,
        baseUrl: String,
        summaryConsent: Boolean = false,
        rawQuestionConsent: Boolean = false,
    ) {
        val address = baseUrl.trim()
        val hasChatConsent = chatConsent && address.isNotEmpty()
        preferences.edit()
            .putBoolean("enabled", enabled)
            .putBoolean("chatConsent", hasChatConsent)
            .putBoolean("summaryConsent", hasChatConsent && summaryConsent)
            // 原话授权依附于对话授权：没有地址或没同意对话时不能单独成立。
            .putBoolean("rawQuestionConsent", hasChatConsent && rawQuestionConsent)
            .putString("model", model.trim())
            .putString("consentBaseUrl", if (hasChatConsent) address else "")
            .commit()
    }

    /** 换地址时撤销三项授权，即使之后换回原地址也要重新同意。 */
    @Synchronized fun clearConsent() {
        preferences.edit().remove("chatConsent").remove("summaryConsent").remove("rawQuestionConsent")
            .remove("consentBaseUrl").commit()
    }
}
