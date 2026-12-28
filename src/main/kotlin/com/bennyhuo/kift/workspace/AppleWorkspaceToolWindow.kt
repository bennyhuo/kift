package com.bennyhuo.kift.workspace

import com.bennyhuo.kift.AppleIcons
import com.bennyhuo.kift.run.XcodeIndexBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import java.awt.Color
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * Tool window displaying configured Apple workspaces (active & inactive), projects, targets,
 * Xcode index status, and sourcekit-lsp controls.
 */
class AppleWorkspaceToolWindow : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val root = DefaultMutableTreeNode("Root")
        val model = DefaultTreeModel(root)
        val tree = Tree(model).apply {
            isRootVisible = false
            showsRootHandles = true
            emptyText.text = "No Xcode or SwiftPM workspace imported. Click + to import."
            cellRenderer = CellRenderer()
        }

        val service = AppleWorkspaceService.getInstance(project)
        val reload = Runnable { rebuildTree(root, model, tree, service) }
        service.addListener(reload, toolWindow.disposable)
        reload.run()

        installMouseSupport(project, tree, service)

        val actions = DefaultActionGroup().apply {
            add(object : DumbAwareAction(
                "Import Workspace",
                "Import an Xcode workspace, project, or Package.swift",
                AllIcons.General.Add
            ) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
                override fun actionPerformed(e: AnActionEvent) {
                    AppleWorkspaceActions.chooseAndImport(project)
                }
            })
            add(object : DumbAwareAction(
                "Refresh Workspaces",
                "Reload active Apple workspaces",
                AllIcons.Actions.Refresh
            ) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = service.workspaceStates().isNotEmpty()
                }

                override fun actionPerformed(e: AnActionEvent) {
                    service.refreshAll()
                }
            })
            add(object : DumbAwareAction(
                "Remove Selected",
                "Remove selected workspace",
                AllIcons.General.Remove
            ) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = directSelectedWorkspace(tree) != null
                }

                override fun actionPerformed(e: AnActionEvent) {
                    directSelectedWorkspace(tree)?.let { service.removeEntry(it.entry) }
                }
            })
            addSeparator()
            add(object : ToggleAction(
                "Show LSP Diagnostics",
                "Toggle sourcekit-lsp errors and warnings",
                AllIcons.General.InspectionsOK
            ) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = service.isDiagnosticsEnabled
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    service.setDiagnosticsEnabled(state)
                }
            })
            add(object : DumbAwareAction(
                "Restart sourcekit-lsp",
                "Restart sourcekit-lsp servers",
                AllIcons.Actions.Restart
            ) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
                override fun actionPerformed(e: AnActionEvent) {
                    service.restartLspServers()
                }
            })
        }

        val toolbar = ActionManager.getInstance().createActionToolbar("KiftAppleWorkspace", actions, true)
        val panel = SimpleToolWindowPanel(true, true)
        toolbar.targetComponent = panel
        panel.toolbar = toolbar.component
        panel.setContent(JBScrollPane(tree))

        val content = toolWindow.contentManager.factory.createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
    }

    private fun installMouseSupport(project: Project, tree: Tree, service: AppleWorkspaceService) {
        tree.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.isPopupTrigger) showContextMenu(e)
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger) showContextMenu(e)
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && !e.isPopupTrigger) {
                    val ws = directSelectedWorkspace(tree) ?: return
                    if (!ws.active) {
                        service.activateEntry(ws.entry)
                    }
                }
            }

            private fun showContextMenu(e: MouseEvent) {
                val path = tree.getPathForLocation(e.x, e.y) ?: return
                tree.selectionPath = path
                // Workspace context actions apply strictly to top-level workspace nodes, not child projects or targets.
                val ws = directWorkspace(path) ?: return

                val popupGroup = DefaultActionGroup().apply {
                    if (ws.active) {
                        add(object : DumbAwareAction("Deactivate Workspace") {
                            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                            override fun actionPerformed(ev: AnActionEvent) {
                                service.deactivateEntry(ws.entry)
                            }
                        })
                        add(object : DumbAwareAction("Refresh Compile DB", null, AllIcons.Actions.Refresh) {
                            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                            override fun actionPerformed(ev: AnActionEvent) {
                                service.refreshAll()
                            }
                        })
                    } else {
                        add(object : DumbAwareAction("Activate Workspace") {
                            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                            override fun actionPerformed(ev: AnActionEvent) {
                                service.activateEntry(ws.entry)
                            }
                        })
                    }
                    if (XcodeIndexBuilder.isSupportedEntry(ws.entry)) {
                        add(object : DumbAwareAction(
                            "Build Xcode Index",
                            "Build shared Xcode DerivedData index and refresh Compile DB",
                            AllIcons.Actions.Compile
                        ) {
                            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                            override fun actionPerformed(ev: AnActionEvent) {
                                XcodeIndexBuilder.buildIndex(project, ws.entry)
                            }
                        })
                    }
                    add(object : DumbAwareAction("Open in Xcode") {
                        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                        override fun actionPerformed(ev: AnActionEvent) {
                            service.openInXcode(ws.entry)
                        }
                    })
                    addSeparator()
                    add(object : DumbAwareAction("Remove Workspace", null, AllIcons.General.Remove) {
                        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                        override fun actionPerformed(ev: AnActionEvent) {
                            service.removeEntry(ws.entry)
                        }
                    })
                }
                ActionManager.getInstance()
                    .createActionPopupMenu("KiftAppleWorkspacePopup", popupGroup)
                    .component
                    .show(tree, e.x, e.y)
            }
        })
    }

    private fun directSelectedWorkspace(tree: Tree): AppleWorkspaceService.ConfiguredWorkspace? =
        directWorkspace(tree.selectionPath)

    private fun directWorkspace(path: TreePath?): AppleWorkspaceService.ConfiguredWorkspace? {
        val node = path?.lastPathComponent as? DefaultMutableTreeNode ?: return null
        return node.userObject as? AppleWorkspaceService.ConfiguredWorkspace
    }

    private fun rebuildTree(
        root: DefaultMutableTreeNode,
        model: DefaultTreeModel,
        tree: Tree,
        service: AppleWorkspaceService
    ) {
        root.removeAllChildren()
        for (ws in service.configuredWorkspaces()) {
            val wsNode = DefaultMutableTreeNode(ws)
            val state = ws.state
            if (ws.active && state != null) {
                for (project in state.snapshot.projects) {
                    val projNode = DefaultMutableTreeNode(project)
                    for (target in project.targets) {
                        projNode.add(DefaultMutableTreeNode(target))
                    }
                    wsNode.add(projNode)
                }
            }
            root.add(wsNode)
        }
        model.reload()
        for (i in 0 until tree.rowCount) {
            tree.expandRow(i)
        }
    }

    private class CellRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean
        ) {
            val node = value as? DefaultMutableTreeNode ?: return
            when (val userObject = node.userObject) {
                is AppleWorkspaceService.ConfiguredWorkspace -> {
                    icon = AppleIcons.forWorkspaceEntry(userObject.entry)
                    val state = userObject.state
                    if (userObject.active && state != null) {
                        val snap = state.snapshot
                        append(snap.displayName, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        append("  [${state.compileDb.mode.label}]", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        if (AppleWorkspaceService.hasMissingXcodeIndex(snap, state.compileDb)) {
                            append("  [No Xcode Index]", WARNING_ATTRIBUTES)
                        } else if (snap.preferredIndexStorePath() != null) {
                            append("  [Xcode Index]", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        }
                    } else {
                        append(userObject.displayName, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        append("  [Inactive]", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                        userObject.entry.parent?.let { parent ->
                            append("  ($parent)", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                        }
                    }
                }
                is AppleWorkspaceModel.ProjectInfo -> {
                    icon = AppleIcons.forWorkspaceEntry(userObject.entry)
                    append(userObject.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    if (userObject.remoteCheckoutDirs.isNotEmpty()) {
                        append("  (${userObject.remoteCheckoutDirs.size} checkout root)", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
                is AppleWorkspaceModel.TargetInfo -> {
                    icon = AppleIcons.forProductKind(userObject.productKind)
                    append(userObject.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    append(
                        "  (${userObject.swiftFiles.size} Swift, ${userObject.cLikeFiles.size} C/ObjC)",
                        SimpleTextAttributes.GRAYED_ATTRIBUTES
                    )
                }
            }
        }
    }

    private companion object {
        private val WARNING_ATTRIBUTES = SimpleTextAttributes(
            SimpleTextAttributes.STYLE_PLAIN,
            JBColor(Color(0xB26A00), Color(0xE5A93B))
        )
    }
}
