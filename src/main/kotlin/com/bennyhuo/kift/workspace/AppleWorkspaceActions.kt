package com.bennyhuo.kift.workspace

import com.bennyhuo.kift.run.AndroidDeviceSelectorCoordinator
import com.bennyhuo.kift.run.AppleDeviceService
import com.bennyhuo.kift.run.XcodeIndexBuilder
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.SimpleListCellRenderer
import java.nio.file.Path
import javax.swing.JList

/**
 * IDE actions, Project View popup actions, and startup restoration for Apple workspaces.
 */
object AppleWorkspaceActions {
    internal fun resolveEntry(file: VirtualFile?): Path? {
        if (file == null || !file.isInLocalFileSystem) return null
        val name = file.name
        if (!AppleWorkspaceModel.isEntry(name)) return null
        if (file.isDirectory == (name == "Package.swift")) return null
        return try {
            file.toNioPath().toAbsolutePath().normalize()
        } catch (_: UnsupportedOperationException) {
            null
        }
    }

    class ImportAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun actionPerformed(event: AnActionEvent) {
            event.project?.let { chooseAndImport(it) }
        }
    }

    internal fun chooseAndImport(project: Project) {
        if (project.basePath == null) return
        val chooser = FileChooserDescriptor(true, true, false, false, false, false)
            .withFileFilter { file -> resolveEntry(file) != null }
            .withTitle("Import Xcode or Swift Package")
            .withDescription("Select an .xcworkspace, .xcodeproj, or Package.swift.")
        chooser.isForcedToUseIdeaFileChooser = true
        FileChooser.chooseFile(chooser, project, null) { file ->
            AppleWorkspaceService.getInstance(project).activateEntry(file.toNioPath())
        }
    }

    class RefreshAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val project = event.project
            event.presentation.isEnabled = project != null &&
                AppleWorkspaceService.getInstance(project).workspaceStates().isNotEmpty()
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            AppleWorkspaceService.getInstance(project).refreshAll()
        }
    }

    class RemoveAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val project = event.project
            event.presentation.isEnabled = project != null &&
                AppleWorkspaceService.getInstance(project).configuredWorkspaces().isNotEmpty()
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            val service = AppleWorkspaceService.getInstance(project)
            val configured = service.configuredWorkspaces()
            if (configured.isEmpty()) return
            JBPopupFactory.getInstance()
                .createPopupChooserBuilder(configured)
                .setTitle("Remove Imported Apple Workspace")
                .setRenderer(object : SimpleListCellRenderer<AppleWorkspaceService.ConfiguredWorkspace>() {
                    override fun customize(
                        list: JList<out AppleWorkspaceService.ConfiguredWorkspace>,
                        value: AppleWorkspaceService.ConfiguredWorkspace,
                        index: Int,
                        selected: Boolean,
                        hasFocus: Boolean
                    ) {
                        val suffix = if (value.active) "" else " [Inactive]"
                        text = "${value.displayName}$suffix (${value.entry})"
                    }
                })
                .setItemChosenCallback { chosen -> service.removeEntry(chosen.entry) }
                .createPopup()
                .showCenteredInCurrentWindow(project)
        }
    }

    class ActivateWorkspacePopupAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val project = event.project
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE))
            if (project == null || entry == null) {
                event.presentation.isEnabledAndVisible = false
                return
            }
            val service = AppleWorkspaceService.getInstance(project)
            if (service.isActive(entry)) {
                event.presentation.isEnabledAndVisible = false
                return
            }
            event.presentation.isEnabledAndVisible = true
            event.presentation.text = if (service.isConfigured(entry)) {
                "Activate Apple Workspace"
            } else {
                "Import & Activate Apple Workspace"
            }
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE)) ?: return
            AppleWorkspaceService.getInstance(project).activateEntry(entry)
        }
    }

    class DeactivateWorkspacePopupAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val project = event.project
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE))
            val visible = project != null && entry != null &&
                AppleWorkspaceService.getInstance(project).isActive(entry)
            event.presentation.isEnabledAndVisible = visible
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE)) ?: return
            AppleWorkspaceService.getInstance(project).deactivateEntry(entry)
        }
    }

    class BuildIndexWorkspacePopupAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val project = event.project
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE))
            event.presentation.isEnabledAndVisible = project != null && entry != null &&
                XcodeIndexBuilder.isSupportedEntry(entry)
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE)) ?: return
            XcodeIndexBuilder.buildIndex(project, entry)
        }
    }

    class RefreshWorkspacePopupAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val project = event.project
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE))
            val visible = project != null && entry != null &&
                AppleWorkspaceService.getInstance(project).isActive(entry)
            event.presentation.isEnabledAndVisible = visible
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            AppleWorkspaceService.getInstance(project).refreshAll()
        }
    }

    class OpenInXcodePopupAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val project = event.project
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE))
            event.presentation.isEnabledAndVisible = project != null && entry != null
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE)) ?: return
            AppleWorkspaceService.getInstance(project).openInXcode(entry)
        }
    }

    class RemoveWorkspacePopupAction : DumbAwareAction() {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(event: AnActionEvent) {
            val project = event.project
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE))
            val visible = project != null && entry != null &&
                AppleWorkspaceService.getInstance(project).isConfigured(entry)
            event.presentation.isEnabledAndVisible = visible
        }

        override fun actionPerformed(event: AnActionEvent) {
            val project = event.project ?: return
            val entry = resolveEntry(event.getData(CommonDataKeys.VIRTUAL_FILE)) ?: return
            AppleWorkspaceService.getInstance(project).removeEntry(entry)
        }
    }

    class Startup : ProjectActivity {
        override suspend fun execute(project: Project) {
            AppleWorkspaceService.getInstance(project).restoreAll()
            AndroidDeviceSelectorCoordinator.installStartupSync(project)
            AppleDeviceService.getInstance().refreshAsync(project)
        }
    }
}
