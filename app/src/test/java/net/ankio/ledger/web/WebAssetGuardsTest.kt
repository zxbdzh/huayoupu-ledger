package net.ankio.ledger.web

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * WebView 前端的静态守卫。
 *
 * 这些约定靠人记不住，破一次就是白屏或无障碍缺陷：
 * 改了 id 忘了同步脚本、加了按钮忘了可访问名、改了类名忘了深色覆盖。
 * 只做源码层面的一致性检查，不替代运行时测试。
 */
class WebAssetGuardsTest {

    /** 工作目录可能是模块根，也可能是仓库根，两种都认。 */
    private val webDir: File = listOf(
        File("src/main/assets/web"),
        File("app/src/main/assets/web"),
    ).firstOrNull { it.isDirectory }
        ?: error("找不到 web 资源目录，测试的工作目录变了")

    private fun sources(extension: String, excluding: String? = null): String =
        webDir.listFiles { file -> file.extension == extension && file.name != excluding }
            .orEmpty()
            .joinToString("\n") { it.readText() }

    /**
     * 去掉注释再匹配。
     *
     * 注释里会引用真实代码（比如「切换入口见 theme.js」），
     * 不剥掉就会把文件名当成类名，把举例的标签当成真按钮。
     */
    private fun stripComments(source: String): String =
        source.replace(Regex("<!--[\\s\\S]*?-->"), "")
            .replace(Regex("/\\*[\\s\\S]*?\\*/")) { block -> "\n".repeat(block.value.count { it == '\n' }) }
            .lineSequence()
            .joinToString("\n") { line -> if (line.trimStart().startsWith("//")) "" else line }

    private fun classNamesOf(value: String): List<String> =
        value.split(Regex("\\s+")).filter { it.matches(Regex("[A-Za-z][\\w-]*")) }

    @Test
    fun `脚本引用的元素 id 都要在页面里存在`() {
        val html = stripComments(File(webDir, "index.html").readText())
        val htmlIds = Regex("""\bid=["']([^"']+)["']""").findAll(html).map { it.groupValues[1] }.toSet()

        val js = stripComments(sources("js"))
        // 列表和弹层是脚本用模板拼出来的，这些 id 不在 index.html 里。
        val dynamicIds = Regex("""\bid=["']([A-Za-z][\w-]*)["']""").findAll(js).map { it.groupValues[1] }.toSet()

        val referenced = buildSet {
            Regex("""\$\('([^']+)'\)""").findAll(js).forEach { add(it.groupValues[1]) }
            Regex("""getElementById\('([^']+)'\)""").findAll(js).forEach { add(it.groupValues[1]) }
        }

        val missing = (referenced - htmlIds - dynamicIds).sorted()
        assertTrue("这些 id 在页面里找不到，改 HTML 时漏了同步脚本：$missing", missing.isEmpty())
    }

    @Test
    fun `页面里的按钮都要有可访问名称`() {
        val html = stripComments(File(webDir, "index.html").readText())
        val unnamed = Regex("""<button\b([^>]*)>([\s\S]*?)</button>""").findAll(html)
            .filter { match ->
                val attributes = match.groupValues[1]
                val labelled = Regex("""(?:aria-label|aria-labelledby|title)\s*=\s*["'][^"']+["']""")
                    .containsMatchIn(attributes)
                val text = match.groupValues[2].replace(Regex("<[^>]*>"), "").replace("&nbsp;", " ").trim()
                !labelled && text.isEmpty()
            }
            .map { it.groupValues[1].trim().replace(Regex("\\s+"), " ").take(70) }
            .toList()

        assertTrue("这些按钮既没有文字也没有可访问名称：$unnamed", unnamed.isEmpty())
    }

    @Test
    fun `深色主题覆盖的类名都要有出处`() {
        // 深色样式逐条覆盖浅色选择器；浅色那边改名而这里没跟，覆盖就静默失效。
        val dark = stripComments(File(webDir, "theme-dark.css").readText())
        val darkClasses = Regex("""\.([A-Za-z][\w-]*)""").findAll(dark).map { it.groupValues[1] }.toSet()

        val known = buildSet {
            Regex("""\.([A-Za-z][\w-]*)""").findAll(stripComments(sources("css", excluding = "theme-dark.css")))
                .forEach { add(it.groupValues[1]) }
            val js = stripComments(sources("js"))
            Regex("""\bclass=["']([^"']+)["']""").findAll(js)
                .forEach { match -> classNamesOf(match.groupValues[1]).forEach(::add) }
            Regex("""classList\.(?:add|toggle|remove)\(['"]([\w-]+)['"]""").findAll(js)
                .forEach { add(it.groupValues[1]) }
        }

        val orphans = (darkClasses - known).sorted()
        assertTrue("深色样式引用了不存在的类名，可能浅色那边改名了：$orphans", orphans.isEmpty())
    }
}
