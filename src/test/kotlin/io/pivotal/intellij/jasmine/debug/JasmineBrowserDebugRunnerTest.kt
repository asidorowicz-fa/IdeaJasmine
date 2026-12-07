package io.pivotal.intellij.jasmine.debug

import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ProgramRunner
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.pivotal.intellij.jasmine.JasmineConfigurationType
import io.pivotal.intellij.jasmine.JasmineRunConfiguration
import io.pivotal.intellij.jasmine.JasmineRunSettings
import io.pivotal.intellij.jasmine.JasmineRunner

class JasmineBrowserDebugRunnerTest : BasePlatformTestCase() {

    fun `test debugs browser runner configurations`() {
        val runner = JasmineBrowserDebugRunner()

        assertTrue(runner.canRun(DefaultDebugExecutor.EXECUTOR_ID, configuration(JasmineRunner.BROWSER)))
        assertFalse(runner.canRun(DefaultRunExecutor.EXECUTOR_ID, configuration(JasmineRunner.BROWSER)))
        assertFalse(runner.canRun(DefaultDebugExecutor.EXECUTOR_ID, configuration(JasmineRunner.NODE)))
    }

    fun `test is the runner chosen to debug browser runner configurations`() {
        val runner = ProgramRunner.getRunner(DefaultDebugExecutor.EXECUTOR_ID, configuration(JasmineRunner.BROWSER))

        assertInstanceOf(runner, JasmineBrowserDebugRunner::class.java)
    }

    fun `test is not chosen to debug node runner configurations`() {
        val runner = ProgramRunner.getRunner(DefaultDebugExecutor.EXECUTOR_ID, configuration(JasmineRunner.NODE))

        assertFalse(runner is JasmineBrowserDebugRunner)
    }

    private fun configuration(runner: JasmineRunner): JasmineRunConfiguration {
        val factory = JasmineConfigurationType.getInstance().configurationFactories[0]
        return JasmineRunConfiguration(project, factory, "").apply {
            jasmineRunSettings = JasmineRunSettings(runner = runner)
        }
    }
}
