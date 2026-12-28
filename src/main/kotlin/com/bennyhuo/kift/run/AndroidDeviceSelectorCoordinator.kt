package com.bennyhuo.kift.run

import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerListener
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.ComponentUtil

/**
 * Hides Android Studio's Android-only device dropdown while [XcodeAppRunConfiguration] is selected so the
 * platform `ExecutionTargets` selector cleanly takes its place in the main toolbar, and restores it otherwise.
 */
class AndroidDeviceSelectorCoordinator(private val project: Project) : RunManagerListener {
    override fun runConfigurationSelected(settings: RunnerAndConfigurationSettings?) {
        val config = settings?.configuration
        syncVisibility(project, config)
        if (config is AppleRunConfiguration) {
            AppleDeviceService.getInstance().refreshIfStale(project, maxAgeMs = 2_000L)
        }
    }

    companion object {
        private val HIDDEN_BY_KIFT_KEY = Key.create<Boolean>("kift.hiddenAndroidDeviceSelector")
        private val KMM_IOS_CONFIG_IDS = setOf("AppleRunConfiguration", "OCUnitRunConfiguration")

        fun syncVisibility(project: Project, configuration: RunConfiguration?) {
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                val rootPane = WindowManager.getInstance().getFrame(project)?.rootPane ?: return@invokeLater
                val androidCombo = ComponentUtil.findComponentsOfType(rootPane, ComboBoxAction.ComboBoxButton::class.java)
                    .firstOrNull { it.name == "deviceAndSnapshotComboBoxButton" }
                    ?: return@invokeLater

                if (configuration is AppleRunConfiguration) {
                    androidCombo.isVisible = false
                    project.putUserData(HIDDEN_BY_KIFT_KEY, true)
                } else if (project.getUserData(HIDDEN_BY_KIFT_KEY) == true) {
                    val typeId = configuration?.type?.id
                    if (typeId !in KMM_IOS_CONFIG_IDS) {
                        androidCombo.isVisible = true
                    }
                    project.putUserData(HIDDEN_BY_KIFT_KEY, false)
                }
            }
        }

        fun installStartupSync(project: Project) {
            ApplicationManager.getApplication().executeOnPooledThread {
                for (attempt in 0 until 150) {
                    if (project.isDisposed) return@executeOnPooledThread
                    var found = false
                    ApplicationManager.getApplication().invokeAndWait {
                        if (project.isDisposed) return@invokeAndWait
                        val rootPane = WindowManager.getInstance().getFrame(project)?.rootPane ?: return@invokeAndWait
                        val button = ComponentUtil.findComponentsOfType(rootPane, ComboBoxAction.ComboBoxButton::class.java)
                            .firstOrNull { it.name == "deviceAndSnapshotComboBoxButton" }
                        if (button != null) {
                            found = true
                        }
                    }
                    if (found) {
                        syncVisibility(project, RunManager.getInstance(project).selectedConfiguration?.configuration)
                        return@executeOnPooledThread
                    }
                    try {
                        Thread.sleep(100)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@executeOnPooledThread
                    }
                }
            }
        }
    }
}
