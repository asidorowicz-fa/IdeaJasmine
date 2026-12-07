package io.pivotal.intellij.jasmine.debug

import io.pivotal.intellij.jasmine.debug.BrowserDebugSupport.Os
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BrowserDebugSupportTest {

    @Test
    fun `spec page runs all specs without test names`() {
        assertEquals("http://localhost:1234/", BrowserDebugSupport.specPageUrl("http://localhost:1234", emptyList()))
    }

    @Test
    fun `spec page selects the suite or spec by its full name`() {
        assertEquals(
            "http://localhost:1234/?spec=Calc%20with%20*%20special%20%5Bchars%5D%20%26%20more",
            BrowserDebugSupport.specPageUrl("http://localhost:1234", listOf("Calc", "with * special [chars] & more"))
        )
    }

    @Test
    fun `browser arguments open the start page with a debugging port in a separate profile`() {
        val args = BrowserDebugSupport.browserArguments(9222, "/tmp/profile", headless = false, startPage = "about:blank")

        assertEquals(
            listOf("--remote-debugging-port=9222", "--user-data-dir=/tmp/profile", "--no-first-run",
                "--no-default-browser-check", "about:blank"),
            args
        )
    }

    @Test
    fun `browser arguments run headless when the user's config does`() {
        val args = BrowserDebugSupport.browserArguments(9222, "/tmp/profile", headless = true, startPage = "about:blank")

        assertTrue(args.contains("--headless=new"))
        assertEquals("about:blank", args.last())
    }

    @Test
    fun `resolved config is read from the generated json`() {
        val config = ResolvedBrowserConfig.parse(
            """{"specDir":"C:\\project\\spec","srcDir":"C:\\project\\src","browserName":"headlessChrome"}"""
        )

        assertEquals("C:\\project\\spec", config.specDir)
        assertEquals("C:\\project\\src", config.srcDir)
        assertTrue(config.headless)
        assertFalse(ResolvedBrowserConfig.parse("""{"specDir":"a","srcDir":"b","browserName":"firefox"}""").headless)
        assertFalse(ResolvedBrowserConfig.parse("""{"specDir":"a","srcDir":"b"}""").headless)
    }

    @Test
    fun `uses a configured browser given by absolute path`() {
        val custom = File("/opt/custom/chrome").absoluteFile

        val found = find(listOf(custom.path), existing = setOf(custom))

        assertEquals(custom, found)
    }

    @Test
    fun `resolves configured browser names to their install locations on Windows`() {
        val edge = File("C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe")
        val chrome = File("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe")
        val env = mapOf("ProgramFiles" to "C:\\Program Files", "ProgramFiles(x86)" to "C:\\Program Files (x86)")

        assertEquals(edge, find(listOf("msedge", "chrome"), existing = setOf(edge, chrome), env = env, os = Os.WINDOWS))
    }

    @Test
    fun `skips configured browsers that are not installed`() {
        val chrome = File("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")

        assertEquals(chrome, find(listOf("Microsoft Edge", "chrome"), existing = setOf(chrome), os = Os.MAC))
    }

    @Test
    fun `falls back to installed Chrome, Edge or Chromium`() {
        val chromium = File("/usr/bin/chromium-browser")

        assertEquals(chromium, find(emptyList(), existing = setOf(chromium), os = Os.LINUX))
    }

    @Test
    fun `looks configured browser names up in the PATH`() {
        val onPath = File("/home/me/bin/chrome-dev")

        val found = find(listOf("chrome-dev"), existing = setOf(onPath), os = Os.LINUX,
            findInPath = { name -> if (name == "chrome-dev") onPath else null })

        assertEquals(onPath, found)
    }

    @Test
    fun `finds nothing when no Chromium-based browser is installed`() {
        assertNull(find(listOf("firefox", "chrome"), existing = emptySet(), os = Os.LINUX))
    }


    private val calc = BreakpointLocation("C:/project/src/calc.js", 0)

    @Test
    fun `breakpoint location is set by a url pattern for its file on its line`() {
        assertTrue(calc.matches("""[/\\][cC][aA][lL][cC]\.[jJ][sS]([;?#!].*)?$""", 0))
    }

    @Test
    fun `breakpoint location is not set by a breakpoint on another line or for another file`() {
        assertFalse(calc.matches("""[/\\][cC][aA][lL][cC]\.[jJ][sS]([;?#!].*)?$""", 1))
        assertFalse(calc.matches("""[/\\][cC][aA][lL][cC]\.[sS][pP][eE][cC]\.[jJ][sS]([;?#!].*)?$""", 0))
    }

    @Test
    fun `breakpoint location is not set by the debugger's own breakpoints`() {
        assertFalse(calc.matches("""^[^/\\]+-\d+\.([jJ][sS])$""", 0))
        assertFalse(calc.matches("""[.\\/]bundle\.js$""", 0))
    }

    @Test
    fun `breakpoint location is set by a breakpoint on the script url`() {
        assertTrue(calc.matches("http://localhost:1234/__src__/calc.js", 0))
        assertFalse(calc.matches("http://localhost:1234/__src__/othercalc.js", 0))
    }
    private fun find(
        configured: List<String>,
        existing: Set<File>,
        env: Map<String, String> = emptyMap(),
        os: Os = Os.LINUX,
        findInPath: (String) -> File? = { null }
    ) = BrowserDebugSupport.findChromiumBrowser(configured, findInPath, { it in existing }, { env[it] }, os)
}
