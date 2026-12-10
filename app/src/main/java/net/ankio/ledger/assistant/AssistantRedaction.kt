package net.ankio.ledger.assistant

import com.google.adk.kt.types.Type
import net.ankio.ledger.data.CategoryCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 每轮独立、只驻内存的可逆遮盖；不确定的自由文本不离开本机。 */
class AssistantRedaction : AutoCloseable {
    private val generation = UUID.randomUUID().toString().replace("-", "")
    private val originals = linkedMapOf<String, String>()
    private var closed = false

    @Synchronized
    fun mask(text: String): String {
        check(!closed) { "隐私检查已结束" }
        val output = StringBuilder()
        var index = 0
        while (index < text.length) {
            val token = PLACEHOLDER.matchAt(text, index)
            if (token != null) {
                output.append(if (originals.containsKey(token.value)) token.value else "[未识别的遮盖内容]")
                index += token.value.length
                continue
            }
            val date = DATE.matchAt(text, index)
            if (date != null) {
                output.append(date.value)
                index += date.value.length
                continue
            }
            val sensitive = NUMBER.matchAt(text, index)?.takeIf { number ->
                number.value.count(Char::isDigit) >= 8
            }
            if (sensitive != null) {
                output.append(placeholder(sensitive.value))
                index += sensitive.value.length
                continue
            }
            val address = ADDRESS.matchAt(text, index)
            if (address != null) {
                output.append(placeholder(address.value))
                index += address.value.length
                continue
            }
            val word = safeWords.firstOrNull { text.startsWith(it, index) }
            if (word != null) {
                output.append(word)
                index += word.length
                continue
            }
            val char = text[index]
            if (!char.isLetterOrDigit()) {
                output.append(char)
                index++
                continue
            }
            if (char in '0'..'9') {
                output.append(char)
                index++
                continue
            }
            val start = index++
            while (index < text.length && text[index].isLetter() &&
                safeWords.none { text.startsWith(it, index) }) index++
            output.append(placeholder(text.substring(start, index)))
        }
        return output.toString()
    }

    fun maskHistory(text: String): String = synchronized(this) {
        check(!closed) { "隐私检查已结束" }
        // 一次替换旧日期和金额，避免第二遍把新占位符中的随机数字再次遮盖。
        HISTORY_VALUES.replace(text) { placeholder(it.value) }
    }

    private fun placeholder(value: String): String {
        originals.entries.firstOrNull { it.value == value }?.let { return it.key }
        val token = "[[private_${generation}_${originals.size}]]"
        originals[token] = value
        return token
    }

    @Synchronized
    fun restore(text: String): String {
        check(!closed) { "隐私检查已结束" }
        return PLACEHOLDER.replace(text) { originals[it.value] ?: "[未识别的遮盖内容]" }
    }

    fun restoreArguments(arguments: Map<String, Any?>): JSONObject? {
        val copy = JSONObject(arguments)
        return try {
            transform(copy) { text ->
                // 不能把旧标记当普通关键词，也不能丢弃该条件后改查全部账单。
                synchronized(this) {
                    check(!closed) { "隐私检查已结束" }
                    PLACEHOLDER.replace(text) { originals[it.value] ?: throw UnknownPlaceholder() }
                }
            } as JSONObject
        } catch (_: UnknownPlaceholder) {
            null
        }
    }

    private class UnknownPlaceholder : RuntimeException()

    /**
     * 只处理动态消息；system 人设与静态工具声明不是用户数据。
     * [rawIndexes] 是用户本轮明确同意原样发送的 user 消息：按位置指定（不比较文本猜测来源），
     * 只有它们会跳过遮盖，其余消息照常遮盖。
     */
    fun protect(body: JSONObject, rawIndexes: Set<Int> = emptySet()): JSONObject {
        val copy = JSONObject(body.toString())
        val messages = copy.getJSONArray("messages")
        val callIds = mutableMapOf<String, ArrayDeque<String>>()
        var nextCallId = 0
        for (index in 0 until messages.length()) {
            if (index in rawIndexes) continue
            val message = messages.getJSONObject(index)
            when (message.getString("role")) {
                "system" -> continue
                "tool" -> {
                    val id = message.getString("tool_call_id")
                    val outboundId = checkNotNull(callIds[id]?.removeFirstOrNull()) { "工具响应缺少对应的调用" }
                    message.put("tool_call_id", outboundId)
                    message.put("content", (transform(JSONObject(message.getString("content")), ::mask) as JSONObject).toString())
                }
                else -> message.put("content", mask(message.getString("content")))
            }
            message.optJSONArray("tool_calls")?.let { calls ->
                for (i in 0 until calls.length()) {
                    val call = calls.getJSONObject(i)
                    // 标识只用于配对，不需要把模型给出的任意字符串再次送出。
                    val id = "call_${nextCallId++}"
                    callIds.getOrPut(call.getString("id")) { ArrayDeque() }.addLast(id)
                    call.put("id", id)
                    val function = call.getJSONObject("function")
                    val fields = toolFields[function.getString("name")] ?: error("未知的只读工具")
                    val args = JSONObject(function.getString("arguments"))
                    // 未知字段（模型误传或夹带的私密内容）不参与回放，下面的循环只写入声明过的字段。
                    val safe = JSONObject()
                    for ((key, type) in fields) {
                        when (val value = args.opt(key)) {
                            is String -> if (type == Type.STRING) safe.put(key, mask(value))
                            // 模型可能把号码塞进金额等数值参数；已执行的筛选仍在本机，长数字不回放。
                            is Int, is Long -> if (type == Type.INTEGER && value.toString().count(Char::isDigit) < 8) safe.put(key, value)
                            is Boolean -> if (type == Type.BOOLEAN) safe.put(key, value)
                            is JSONArray -> if (type == Type.ARRAY) {
                                val items = JSONArray()
                                for (j in 0 until value.length()) (value.opt(j) as? String)?.let { items.put(mask(it)) }
                                safe.put(key, items)
                            }
                        }
                    }
                    function.put("arguments", safe.toString())
                }
            }
        }
        return copy
    }

    private fun transform(value: Any?, operation: (String) -> String): Any? = when (value) {
        is String -> operation(value)
        is JSONObject -> {
            val keys = value.keys().asSequence().toList()
            JSONObject().apply { keys.forEach { key -> put(key, transform(value.get(key), operation)) } }
        }
        is JSONArray -> JSONArray().apply {
            for (index in 0 until value.length()) put(transform(value.get(index), operation))
        }
        else -> value
    }

    @Synchronized
    override fun close() {
        originals.clear()
        closed = true
    }

    private companion object {
        val PLACEHOLDER = Regex("\\[\\[private_[A-Za-z0-9_]+]]")
        val toolFields = AssistantTools.declarations().associate { declaration ->
            declaration.name to declaration.parameters?.properties.orEmpty().mapValues { it.value.type }
        }
        val ADDRESS = Regex("[\\u4e00-\\u9fff]{2,}(?:省|市|区|县|镇|乡|街道|路|街|巷|号|栋|单元|室)(?:[0-9A-Za-z\\u4e00-\\u9fff-]{1,16}(?:省|市|区|县|镇|乡|街道|路|街|巷|号|栋|单元|室))*")
        // 日期不能抢先匹配长号码里的片段；连续分隔数字不能当作月日。
        val DATE = Regex("(?<![0-9-])(?:\\d{4}-\\d{2}-\\d{2}|\\d{1,2}-\\d{1,2})(?![0-9Xx-])")
        val HISTORY_DATE = Regex("(?<![0-9])(?:\\d{4}[-/.．。年]\\d{1,2}(?:[-/.．。月]\\d{1,2}日?)?|\\d{1,2}[-/.]\\d{1,2}|\\d{1,2}月\\d{1,2}日?)(?![0-9])")
        val HISTORY_AMOUNT = Regex("(?<![\\p{N}_])(?:[¥￥]\\s*\\d[\\d,]*(?:\\.\\d{1,2})?|\\d[\\d,]*\\s*(?:元|块|人民币)|\\d[\\d,]*\\.\\d{1,2}|\\d[\\d,]{2,})(?:\\s*(?:元|块|人民币))?")
        val HISTORY_VALUES = Regex("(?:${HISTORY_DATE.pattern})|(?:${HISTORY_AMOUNT.pattern})")
        // 按整段识别数字，避免长号码、多种空白及全角数字只遮住一部分。
        val NUMBER = Regex("\\p{Nd}+(?:[\\p{Zs}\\t\\p{Pd}_.．。]+\\p{Nd}+)*[XxＸｘ]?")
        val safeWords: List<String> = buildSet {
            (CategoryCatalog.expense + CategoryCatalog.income).forEach { group ->
                add(group.name)
                addAll(group.children)
            }
            addAll(listOf(
                "上个月", "这个月", "本月", "上月", "今年", "去年", "今天", "昨天", "上周", "本周", "最近", "半年", "季度", "月份",
                "花了多少", "花多了吗", "花了", "花费", "多少", "几笔", "合计", "总额", "金额", "笔数", "支出", "收入", "结余", "对比", "比较", "排行", "最多", "占比", "趋势", "变化", "分析",
                "账单", "明细", "商户", "分类", "账户", "工资账户", "全部账户", "标签", "预算", "报销", "待确认", "退款", "查到", "查询", "查", "看", "统计", "那", "呢", "我", "的", "从", "在", "和", "与", "按", "不算", "除了", "排除", "改看", "吃了什么", "吃饭", "外卖", "奶茶",
                "没有找到", "没有", "可用一级分类", "分类不存在", "条件无效", "请", "重新", "只", "能", "为", "到", "之间", "关键词过长", "本地查询暂时不可用", "这段时间没有符合条件的账单",
                "最近对话", "仅供理解追问", "不包含任何金额数据", "用户", "结果", "本轮问题",
                "ok", "no_match", "needs_clarification", "invalid_filter", "unsupported", "unavailable",
                "summary", "breakdown", "compare", "report", "trend", "amount", "count", "balance", "both", "merchant", "category", "week", "month", "INCOME", "EXPENSE", "expense", "income",
                "today", "yesterday", "this_week", "last_week", "this_month", "last_month", "this_quarter", "last_quarter", "this_year", "last_year", "recent_three_months", "required", "notRequired", "latest", "review", "higher", "lower", "flat", "none", "cards",
            ))
        }.sortedByDescending(String::length)
    }
}
