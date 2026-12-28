package com.bennyhuo.kift.run

import com.intellij.execution.ExecutionTarget
import com.intellij.execution.ExecutionTargetListener
import com.intellij.execution.ExecutionTargetProvider
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.IdeFrame

/**
 * Supplies connected physical iOS devices and simulators to IntelliJ/Android Studio's toolbar target selector
 * when an [XcodeAppRunConfiguration] is active.
 */
class AppleExecutionTargetProvider : ExecutionTargetProvider() {
    override fun getTargets(project: Project, configuration: RunConfiguration): List<ExecutionTarget> {
        if (configuration !is AppleRunConfiguration) return emptyList()
        val service = AppleDeviceService.getInstance()
        val devices = service.getCachedDevices(project)
        if (devices.isNotEmpty()) {
            return devices.map { AppleExecutionTarget.DeviceTarget(it) }
        }
        return if (!service.hasLoadedOnce) {
            listOf(AppleExecutionTarget.Loading)
        } else {
            listOf(AppleExecutionTarget.None)
        }
    }
}

/**
 * Action shown inside the toolbar target selector popup to reload connected physical iOS devices and simulators.
 */
class RefreshAppleDevicesAction : DumbAwareAction(
    "Refresh Apple Devices",
    "Reload connected physical iOS devices and simulators",
    AllIcons.Actions.Refresh
) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val selected = project?.let { RunManager.getInstance(it).selectedConfiguration?.configuration }
        e.presentation.isEnabledAndVisible = selected is AppleRunConfiguration
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { AppleDeviceService.getInstance().refreshAsync(it, force = true) }
    }
}

/**
 * Records simulator selections made by the user so previously used simulators stay prioritized.
 */
class AppleExecutionTargetListener : ExecutionTargetListener {
    override fun activeTargetChanged(newTarget: ExecutionTarget) {
        val deviceTarget = newTarget as? AppleExecutionTarget.DeviceTarget ?: return
        if (!deviceTarget.device.isPhysical) {
            AppleDeviceService.getInstance().recordDeviceUsed(deviceTarget.device)
        }
    }
}

/**
 * Refreshes Apple devices quickly when the IDE window regains focus.
 */
class AppleDeviceActivationListener : ApplicationActivationListener {
    override fun applicationActivated(ideFrame: IdeFrame) {
        val project = ideFrame.project ?: return
        if (project.isDisposed) return
        if (RunManager.getInstance(project).selectedConfiguration?.configuration is AppleRunConfiguration) {
            AppleDeviceService.getInstance().refreshIfStale(project)
        }
    }
}
