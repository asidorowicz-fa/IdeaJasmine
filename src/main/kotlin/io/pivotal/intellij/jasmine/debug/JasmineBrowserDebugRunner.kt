package io.pivotal.intellij.jasmine.debug

import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.GenericProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import io.pivotal.intellij.jasmine.JasmineRunConfiguration
import io.pivotal.intellij.jasmine.JasmineRunProfileState
import io.pivotal.intellij.jasmine.JasmineRunner

/**
 * Debugs browser-runner specs. The run profile state starts `jasmine-browser-runner serve`; this runner
 * wraps that process in a JavaScript debug session, and [JasmineBrowserDebugSession] opens Chrome on the server
 * and connects the session to it.
 *
 * Registered with order="first" so that it wins over the Node.js debug runner, which would otherwise
 * handle every [com.intellij.javascript.nodejs.debug.NodeDebugRunConfiguration].
 */
class JasmineBrowserDebugRunner : GenericProgramRunner<RunnerSettings>() {
    override fun getRunnerId() = "JasmineBrowserDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID &&
                profile is JasmineRunConfiguration &&
                profile.jasmineRunSettings.runner == JasmineRunner.BROWSER

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? {
        FileDocumentManager.getInstance().saveAllDocuments()

        val jasmineState = state as JasmineRunProfileState
        val result = state.execute(environment.executor, this) ?: return null
        val config = environment.runProfile as JasmineRunConfiguration

        val session = XDebuggerManager.getInstance(environment.project).startSession(environment, object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess =
                JasmineBrowserDebugSession(environment.project, config.jasmineRunSettings, jasmineState, result).createDebugProcess(session)
        })
        return session.runContentDescriptor
    }
}
