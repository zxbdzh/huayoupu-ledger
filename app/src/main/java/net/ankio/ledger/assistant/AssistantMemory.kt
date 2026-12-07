package net.ankio.ledger.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 长期偏好只存允许的几项，卡片、查询条件和待确认候选均不写进这里。 */
internal class AssistantMemory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("assistant_memory", Context.MODE_PRIVATE)

    data class Profile(val active: Boolean, val name: String, val style: String, val merchants: Set<String>) {
        fun json(): JSONObject = JSONObject().put("active", active).put("name", name).put("style", style)
            .put("merchants", JSONArray(merchants.sorted()))
    }

    @Synchronized fun profile(): Profile = Profile(
        prefs.getBoolean("active", true), prefs.getString("name", "").orEmpty(),
        prefs.getString("style", "").orEmpty(), prefs.getStringSet("merchants", emptySet()).orEmpty().toSet(),
    )

    @Synchronized fun save(active: Boolean, name: String, style: String): Boolean {
        val trimmed = name.trim()
        require(trimmed.length <= 24 && trimmed.none(Char::isISOControl)) { "称呼限 24 字，请使用单行文字" }
        require(style in STYLES) { "请选择有效的回答偏好" }
        return prefs.edit().putBoolean("active", active).putString("name", trimmed).putString("style", style).commit()
    }

    @Synchronized fun remember(merchant: String): Boolean {
        require(merchant.isNotBlank() && merchant.length <= 100)
        val current = profile()
        // 拒绝与忽略均不写入，关闭期间也不能接受先前展示的候选。
        if (!current.active || (current.merchants.size >= MAX_MERCHANTS && merchant !in current.merchants)) return false
        return prefs.edit().putStringSet("merchants", current.merchants + merchant).commit()
    }

    @Synchronized fun forget(merchant: String): Boolean =
        prefs.edit().putStringSet("merchants", profile().merchants - merchant).commit()

    companion object {
        const val MAX_MERCHANTS = 20
        private val STYLES = setOf("", "brief", "detailed")
    }
}
