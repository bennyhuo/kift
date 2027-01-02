package com.bennyhuo.kift.run

import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.RunContentBuilder
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.icons.AllIcons
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindowId
import org.jetbrains.concurrency.Promise
import org.jetbrains.concurrency.resolvedPromise
import javax.swing.Icon

/**
 * Custom executor mirroring Xcode's "Run Without Building" action: installs (if needed) and
 * launches the existing built `.app` bundle for an [XcodeAppRunConfiguration] without invoking
 * `xcodebuild build`.
 */
class XcodeRunWithoutBuildExecutor : Executor() {
    override fun getToolWindowId(): String = ToolWindowId.RUN

    override fun getToolWindowIcon(): Icon = AllIcons.Toolwindows.ToolWindowRun

    override fun getIcon(): Icon = AllIcons.Actions.Execute

    override fun getDisabledIcon(): Icon = IconLoader.getDisabledIcon(icon)

    override fun getDescription(): String = "Run Xcode app without rebuilding"

    override fun getActionName(): String = "Run Without Building"

    override fun getId(): String = EXECUTOR_ID

    override fun getStartActionText(): String = "Run Without Building"

    override fun getStartActionText(configurationName: String): String {
        val name = shortenNameIfNeeded(configurationName)
        return if (name.isEmpty()) "Run Without Building" else "Run '$name' Without Building"
    }

    override fun getContextActionId(): String = "KiftRunWithoutBuildingContext"

    override fun getHelpId(): String? = null

    companion object {
        const val EXECUTOR_ID = "KiftRunWithoutBuilding"
    }
}

/**
 * Custom executor mirroring Xcode's "Run Without Building" with debugger attached: skips
 * `xcodebuild build`, installs the existing `.app` bundle, launches it paused, and attaches
 * `lldb-dap`.
 */
class XcodeDebugWithoutBuildExecutor : Executor() {
    override fun getToolWindowId(): String = ToolWindowId.DEBUG

    override fun getToolWindowIcon(): Icon = AllIcons.Toolwindows.ToolWindowDebugger

    override fun getIcon(): Icon = AllIcons.Actions.StartDebugger

    override fun getDisabledIcon(): Icon = IconLoader.getDisabledIcon(icon)

    override fun getDescription(): String = "Debug Xcode app without rebuilding"

    override fun getActionName(): String = "Debug Without Building"

    override fun getId(): String = EXECUTOR_ID

    override fun getStartActionText(): String = "Debug Without Building"

    override fun getStartActionText(configurationName: String): String {
        val name = shortenNameIfNeeded(configurationName)
        return if (name.isEmpty()) "Debug Without Building" else "Debug '$name' Without Building"
    }

    override fun getContextActionId(): String = "KiftDebugWithoutBuildingContext"

    override fun getHelpId(): String? = null

    companion object {
        const val EXECUTOR_ID = "KiftDebugWithoutBuilding"
    }
}

/**
 * Program runner pairing [XcodeRunWithoutBuildExecutor] exclusively with [XcodeAppRunConfiguration]
 * so the action only activates for Kift iOS app configurations.
 */
class XcodeAppRunWithoutBuildRunner : AsyncProgramRunner<RunnerSettings>() {
    override fun getRunnerId(): String = "KiftXcodeAppRunWithoutBuildRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == XcodeRunWithoutBuildExecutor.EXECUTOR_ID && profile is XcodeAppRunConfiguration

    override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        FileDocumentManager.getInstance().saveAllDocuments()
        val executionResult = state.execute(environment.executor, this)
            ?: return resolvedPromise(null)
        return resolvedPromise(
            RunContentBuilder(executionResult, environment).showRunContent(environment.contentToReuse)
        )
    }
}
