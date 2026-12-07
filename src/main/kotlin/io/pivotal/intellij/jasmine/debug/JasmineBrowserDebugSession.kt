package io.pivotal.intellij.jasmine.debug

import com.intellij.execution.ExecutionResult
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.ide.browsers.BrowserFamily
import com.intellij.ide.browsers.WebBrowserManager
import com.intellij.javascript.debugger.LocalFileSystemFileFinder
import com.intellij.javascript.debugger.RemoteDebuggingFileFinder
import com.intellij.javascript.debugger.createUrlToLocalMap
import com.intellij.javascript.debugger.execution.RemoteUrlMappingBean
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.ShutDownTracker
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.util.Urls
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.net.NetUtils
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.jetbrains.debugger.wip.BrowserChromeDebugProcess
import com.jetbrains.debugger.wip.WipRemoteVmConnection
import io.pivotal.intellij.jasmine.JasmineRunProfileState
import io.pivotal.intellij.jasmine.JasmineRunSettings
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debugs browser-runner specs: once `jasmine-browser-runner serve` is up, starts a Chromium-based browser with a
 * remote-debugging port on a blank page, connects the debug session to that page, waits until the IDE's
 * breakpoints are set, then loads the spec page. Loading the page only then is what lets breakpoints in spec
 * files be hit from the first spec on.
 *
 * The connection is given the blank page's URL so that it connects to that page directly. Without one, as the
 * "Attach to Node.js/Chrome" configuration does, the IDE asks the user to pick a target whenever the browser has
 * more than one (extension service workers, the browser's own UI pages...), which it usually does.
 */
class JasmineBrowserDebugSession(
    private val project: Project,
    private val runSettings: JasmineRunSettings,
    private val state: JasmineRunProfileState,
    private val executionResult: ExecutionResult
) {
    private val log = logger<JasmineBrowserDebugSession>()
    private val serverHandler = executionResult.processHandler
    private val launched = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val serverUrl = "http://localhost:${state.debugServerPort}"

    private val connection = WipRemoteVmConnection(Urls.newFromEncoded(START_PAGE), "")
    private val fileFinder = RemoteDebuggingFileFinder(createUrlToLocalMap(emptyList()), LocalFileSystemFileFinder())
    private lateinit var debugProcess: BrowserChromeDebugProcess

    fun createDebugProcess(session: XDebugSession): XDebugProcess {
        debugProcess = BrowserChromeDebugProcess(session, fileFinder, connection, executionResult)

        serverHandler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                if (event.text.contains(SERVER_READY) && launched.compareAndSet(false, true)) {
                    AppExecutorUtil.getAppExecutorService().execute { launchBrowser() }
                }
            }
        })

        return debugProcess
    }

    private fun launchBrowser() {
        try {
            val config = ResolvedBrowserConfig.read(File(state.browserConfigDir, RESOLVED_CONFIG))
            fileFinder.updateRemoteUrlMapping(listOf(
                RemoteUrlMappingBean(FileUtil.toSystemIndependentName(config.specDir), "$serverUrl/__spec__"),
                RemoteUrlMappingBean(FileUtil.toSystemIndependentName(config.srcDir), "$serverUrl/__src__")
            ))

            val browser = findBrowser() ?: return fail(
                "Debugging needs Google Chrome, Microsoft Edge or Chromium, and none was found. " +
                        "Add one in Settings | Tools | Web Browsers and Preview."
            )

            val debugPort = NetUtils.findAvailableSocketPort()
            val profileDir = FileUtil.createTempDirectory("intellij_jasmine_browser_profile", null, true)
            val commandLine = GeneralCommandLine(listOf(browser.path) +
                    BrowserDebugSupport.browserArguments(debugPort, profileDir.path, config.headless, START_PAGE))

            val browserHandler = KillableProcessHandler(commandLine)
            watchBrowser(browserHandler, profileDir)
            browserHandler.startNotify()
            message("Debugging in ${browser.nameWithoutExtension}${if (config.headless) " (headless)" else ""}")

            val pageSocketUrl = waitForPage(debugPort)
            connection.open(InetSocketAddress("127.0.0.1", debugPort))
                .onSuccess {
                    AppExecutorUtil.getAppExecutorService().execute {
                        waitForBreakpoints(config)
                        val pageUrl = BrowserDebugSupport.specPageUrl(serverUrl, runSettings.testNames)
                        navigate(pageSocketUrl, pageUrl)
                        message("Loaded $pageUrl")
                    }
                }
                .onError { e -> fail("Could not connect the debugger to the browser: ${e.message}", e) }
        } catch (e: Exception) {
            fail("Could not start the browser for debugging: ${e.message}", e)
        }
    }

    private fun findBrowser(): File? {
        val manager = WebBrowserManager.getInstance()
        val configured = manager.activeBrowsers.filter { it.family == BrowserFamily.CHROME }.mapNotNull { it.path }
        return BrowserDebugSupport.findChromiumBrowser(
            configured,
            findInPath = { PathEnvironmentVariableUtil.findInPath(it) }
        )
    }

    /**
     * Stops the browser with the server, the debug session, or the IDE, whichever ends first; and stops the
     * server when the user closes the browser. Browsers start many processes, so their whole tree is killed.
     */
    private fun watchBrowser(browserHandler: KillableProcessHandler, profileDir: File) {
        val stopBrowser = Runnable {
            if (stopped.compareAndSet(false, true)) {
                // Plain JDK calls: this also runs as a shutdown task, when the IDE's services are gone
                killProcessTree(browserHandler.process)
                FileUtil.delete(profileDir)
            }
        }

        ShutDownTracker.getInstance().registerShutdownTask(stopBrowser)
        Disposer.register(debugProcess) { stopBrowser.run() }
        serverHandler.addProcessListener(object : ProcessListener {
            override fun processTerminated(event: ProcessEvent) = stopBrowser.run()
        })
        browserHandler.addProcessListener(object : ProcessListener {
            override fun processTerminated(event: ProcessEvent) {
                try {
                    ShutDownTracker.getInstance().unregisterShutdownTask(stopBrowser)
                } catch (_: IllegalStateException) {
                    // The IDE is shutting down
                }
                if (stopped.compareAndSet(false, true)) {
                    // The user closed the browser
                    FileUtil.asyncDelete(profileDir)
                    if (!serverHandler.isProcessTerminated) {
                        message("The browser was closed")
                        serverHandler.destroyProcess()
                    }
                }
            }
        })
    }

    private fun killProcessTree(process: Process) {
        val handle = process.toHandle()
        val descendants = handle.descendants().toList()
        handle.destroyForcibly()
        descendants.forEach { it.destroyForcibly() }
    }

    /**
     * Waits until the debugger has set, in the browser, the enabled JavaScript line breakpoints in the served
     * folders, so that loading the page cannot run past them. Gives up after a few seconds rather than hang.
     */
    private fun waitForBreakpoints(config: ResolvedBrowserConfig) {
        val expected = expectedBreakpointLocations(config)
        if (expected.isEmpty()) return

        val deadline = System.currentTimeMillis() + BREAKPOINT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && !stopped.get()) {
            val breakpointManager = debugProcess.mainVm?.breakpointManager
            if (breakpointManager != null) {
                val set = breakpointManager.breakpoints.toList()
                val matched = expected.map { location -> set.firstOrNull { location.isSetBy(it) } }
                if (matched.all { it != null }) {
                    try {
                        matched.forEach { breakpointManager.flush(it!!).blockingGet(BREAKPOINT_TIMEOUT_MS.toInt(), TimeUnit.MILLISECONDS) }
                    } catch (e: Exception) {
                        log.info("Waiting for breakpoints to be set failed", e)
                    }
                    return
                }
            }
            Thread.sleep(50)
        }
        log.info("Breakpoints were not all set after ${BREAKPOINT_TIMEOUT_MS}ms; loading the specs anyway")
    }

    /** The distinct places of the enabled JavaScript line breakpoints in the served folders. */
    private fun expectedBreakpointLocations(config: ResolvedBrowserConfig): Set<BreakpointLocation> {
        if (debugProcess.session.areBreakpointsMuted()) return emptySet()
        val roots = listOf(config.specDir, config.srcDir).map { FileUtil.toSystemIndependentName(it) }

        return ReadAction.compute<Set<BreakpointLocation>, RuntimeException> {
            XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints
                .filterIsInstance<XLineBreakpoint<*>>()
                .filter { it.isEnabled && it.type.id == JAVASCRIPT_BREAKPOINT_TYPE }
                .map { BreakpointLocation(VfsUtilCore.urlToPath(it.fileUrl), it.line) }
                .filter { location -> roots.any { FileUtil.isAncestor(it, location.path, false) } }
                .toSet()
        }
    }

    /** Loads [url] in the page through the DevTools protocol, alongside the debugger's own connection. */
    private fun navigate(pageSocketUrl: String, url: String) {
        val socket = HttpClient.newHttpClient().newWebSocketBuilder()
            .buildAsync(URI(pageSocketUrl), object : WebSocket.Listener {})
            .get(10, TimeUnit.SECONDS)
        try {
            val params = com.google.gson.JsonObject().apply { addProperty("url", url) }
            socket.sendText("""{"id":1,"method":"Page.navigate","params":$params}""", true).get(10, TimeUnit.SECONDS)
        } finally {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "")
        }
    }

    private fun waitForPage(debugPort: Int): String {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$debugPort/json/list")).build()
        val deadline = System.currentTimeMillis() + BROWSER_START_TIMEOUT_MS

        while (System.currentTimeMillis() < deadline && !stopped.get()) {
            try {
                val targets = com.google.gson.JsonParser.parseString(
                    client.send(request, HttpResponse.BodyHandlers.ofString()).body()
                ).asJsonArray
                targets.map { it.asJsonObject }
                    .firstOrNull { it.get("type")?.asString == "page" && it.has("webSocketDebuggerUrl") }
                    ?.let { return it.get("webSocketDebuggerUrl").asString }
            } catch (_: Exception) {
                // The browser is still starting
            }
            Thread.sleep(200)
        }
        error("the browser did not open a page on debugging port $debugPort")
    }

    private fun message(text: String) {
        serverHandler.notifyTextAvailable("$text\n", ProcessOutputTypes.SYSTEM)
    }

    private fun fail(text: String, e: Throwable? = null) {
        if (e != null) log.warn(text, e)
        serverHandler.notifyTextAvailable("$text\n", ProcessOutputTypes.STDERR)
        serverHandler.destroyProcess()
    }

    companion object {
        private const val SERVER_READY = "Jasmine server is running here"
        private const val RESOLVED_CONFIG = "intellij_browser_resolved.json"
        private const val START_PAGE = "about:blank"
        private const val JAVASCRIPT_BREAKPOINT_TYPE = "javascript"
        private const val BREAKPOINT_TIMEOUT_MS = 5_000L
        private const val BROWSER_START_TIMEOUT_MS = 30_000L
    }
}
