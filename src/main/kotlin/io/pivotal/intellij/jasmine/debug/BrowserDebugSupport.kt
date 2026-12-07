package io.pivotal.intellij.jasmine.debug

import com.google.gson.JsonParser
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.debugger.Breakpoint
import java.io.File
import java.net.URLEncoder

/** A line breakpoint's place: the file's system-independent path and the 0-based line. */
data class BreakpointLocation(val path: String, val line: Int) {
    /** Whether [breakpoint], as the debugger set it in the browser, stands for this location. */
    fun isSetBy(breakpoint: Breakpoint): Boolean = matches(breakpoint.target.toString(), breakpoint.line)

    /**
     * Whether a browser breakpoint on [line] whose target is [target] stands for this location. The debugger targets
     * a file either by a regular expression for the end of its URL, e.g. `[/\\][cC][aA][lL][cC]\.[jJ][sS]([;?#!].*)?$`,
     * or by the script's URL itself.
     */
    fun matches(target: String, line: Int): Boolean {
        if (line != this.line || target.isBlank()) return false
        val byPattern = try {
            Regex(target).containsMatchIn(path)
        } catch (e: IllegalArgumentException) {
            false
        }
        return byPattern || target.endsWith("/" + path.substringAfterLast('/'))
    }
}

/** The parts of the user's jasmine-browser-runner config that debugging needs, as resolved by the generated config. */
data class ResolvedBrowserConfig(val specDir: String, val srcDir: String, val browserName: String) {
    /** Whether the user's config runs the specs in a headless browser, e.g. "headlessChrome". */
    val headless: Boolean get() = browserName.startsWith("headless", ignoreCase = true)

    companion object {
        fun read(file: File): ResolvedBrowserConfig = parse(file.readText())

        fun parse(json: String): ResolvedBrowserConfig {
            val obj = JsonParser.parseString(json).asJsonObject
            fun string(name: String) = obj.get(name)?.takeUnless { it.isJsonNull }?.asString ?: ""
            return ResolvedBrowserConfig(string("specDir"), string("srcDir"), string("browserName"))
        }
    }
}

object BrowserDebugSupport {
    /** The page that runs the specs; a suite or spec is selected the way jasmine-browser-runner's --filter does. */
    fun specPageUrl(serverUrl: String, testNames: List<String>): String {
        if (testNames.isEmpty()) return "$serverUrl/"
        val filter = URLEncoder.encode(testNames.joinToString(" "), Charsets.UTF_8).replace("+", "%20")
        return "$serverUrl/?spec=$filter"
    }

    fun browserArguments(debugPort: Int, profileDir: String, headless: Boolean, startPage: String): List<String> =
        listOfNotNull(
            "--remote-debugging-port=$debugPort",
            "--user-data-dir=$profileDir",
            "--no-first-run",
            "--no-default-browser-check",
            if (headless) "--headless=new" else null,
            startPage
        )

    /**
     * Chromium-based browsers the debugger can use, in order of preference: the given (configured) browser paths
     * that resolve to an executable, then the usual install locations of Chrome, Edge and Chromium.
     */
    fun findChromiumBrowser(
        configuredPaths: List<String>,
        findInPath: (String) -> File? = { null },
        isFile: (File) -> Boolean = { it.isFile },
        env: (String) -> String? = System::getenv,
        os: Os = Os.current()
    ): File? {
        for (path in configuredPaths) {
            val file = File(path)
            if (file.isAbsolute && isFile(file)) return file
            if (!file.isAbsolute) {
                knownLocations(path, env, os).firstOrNull(isFile)?.let { return it }
                findInPath(path)?.let { return it }
            }
        }
        return DEFAULT_NAMES.asSequence()
            .flatMap { name -> knownLocations(name, env, os).asSequence() + listOfNotNull(findInPath(name)) }
            .firstOrNull(isFile)
    }

    private val DEFAULT_NAMES = listOf("chrome", "msedge", "chromium")

    /** Install locations for a browser named like the IDE's defaults ("chrome", "msedge", "Microsoft Edge"...). */
    private fun knownLocations(name: String, env: (String) -> String?, os: Os): List<File> {
        val lower = name.lowercase()
        val kind = when {
            "edge" in lower -> "edge"
            "chromium" in lower -> "chromium"
            "chrome" in lower -> "chrome"
            else -> return emptyList()
        }

        return when (os) {
            Os.WINDOWS -> {
                val relative = when (kind) {
                    "edge" -> "Microsoft\\Edge\\Application\\msedge.exe"
                    "chromium" -> "Chromium\\Application\\chrome.exe"
                    else -> "Google\\Chrome\\Application\\chrome.exe"
                }
                listOf("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA").mapNotNull { env(it) }.map { File("$it\\$relative") }
            }
            Os.MAC -> listOf(
                when (kind) {
                    "edge" -> "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"
                    "chromium" -> "/Applications/Chromium.app/Contents/MacOS/Chromium"
                    else -> "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
                }
            ).map(::File)
            Os.LINUX -> when (kind) {
                "edge" -> listOf("/usr/bin/microsoft-edge", "/usr/bin/microsoft-edge-stable")
                "chromium" -> listOf("/usr/bin/chromium", "/usr/bin/chromium-browser", "/snap/bin/chromium")
                else -> listOf("/usr/bin/google-chrome", "/usr/bin/google-chrome-stable")
            }.map(::File)
        }
    }

    enum class Os {
        WINDOWS, MAC, LINUX;

        companion object {
            fun current() = when {
                SystemInfo.isWindows -> WINDOWS
                SystemInfo.isMac -> MAC
                else -> LINUX
            }
        }
    }
}
