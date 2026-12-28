package com.bennyhuo.kift.explorer

import com.bennyhuo.kift.AppleIcons
import com.bennyhuo.kift.run.AppleDeviceService
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.DefaultComboBoxModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.DocumentEvent
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * Right-side tool window providing an Android Studio Device Explorer–style browser for iOS
 * Simulator and physical device app sandboxes (`Documents/`, `Library/`, `tmp/`), binary
 * `.plist` preview, file upload/download/delete, Finder reveal, and Simulator quick actions.
 */
class AppleDeviceExplorerToolWindow : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val controller = ExplorerController(project)
        val content = toolWindow.contentManager.factory.createContent(controller.panel, "", false)
        toolWindow.contentManager.addContent(content)
    }

    private sealed class NodeData {
        data class AppNode(val app: AppleDeviceFileSystem.InstalledApp, var loaded: Boolean = false) : NodeData()
        data class FileNode(
            val app: AppleDeviceFileSystem.InstalledApp,
            val entry: AppleDeviceFileSystem.DeviceFileEntry,
            var loaded: Boolean = false
        ) : NodeData()
        data class PlaceholderNode(val text: String) : NodeData()
    }

    private class ExplorerController(private val project: Project) {
        private val deviceCombo = ComboBox<AppleDeviceService.AppleDevice>()
        private val searchField = SearchTextField(false)
        private val statusLabel = JBLabel("Select a booted simulator or connected iOS device.")
        private val rootNode = DefaultMutableTreeNode("Root")
        private val treeModel = DefaultTreeModel(rootNode)
        private val tree = Tree(treeModel)
        private val cacheDir: Path = Path.of(System.getProperty("java.io.tmpdir"), "kift-device-explorer")

        private var userAppsOnly: Boolean = true
        private var currentApps: List<AppleDeviceFileSystem.InstalledApp> = emptyList()
        private var suppressDeviceEvents: Boolean = false
        private var darkModeNext: Boolean = true

        val panel: SimpleToolWindowPanel = SimpleToolWindowPanel(true, true)

        init {
            deviceCombo.renderer = object : ColoredListCellRenderer<AppleDeviceService.AppleDevice>() {
                override fun customizeCellRenderer(
                    list: JList<out AppleDeviceService.AppleDevice>,
                    value: AppleDeviceService.AppleDevice?,
                    index: Int,
                    selected: Boolean,
                    hasFocus: Boolean
                ) {
                    if (value == null) {
                        append("No iOS device available", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        return
                    }
                    icon = if (value.isPhysical) AppleIcons.IosDevice else AppleIcons.IosSimulator
                    append(value.displayLabel())
                }
            }
            deviceCombo.addActionListener {
                if (!suppressDeviceEvents) {
                    reloadAppsForSelectedDevice()
                }
            }

            searchField.textEditor.emptyText.text = "Filter apps by name or bundle ID…"
            searchField.addDocumentListener(object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) {
                    rebuildAppTree()
                }
            })

            tree.apply {
                isRootVisible = false
                showsRootHandles = true
                emptyText.text = "No apps loaded. Boot a simulator or connect a device and click Refresh."
                cellRenderer = ExplorerCellRenderer()
            }
            tree.addTreeWillExpandListener(object : TreeWillExpandListener {
                override fun treeWillExpand(event: TreeExpansionEvent) {
                    val node = event.path.lastPathComponent as? DefaultMutableTreeNode ?: return
                    loadChildrenIfNeeded(node)
                }

                override fun treeWillCollapse(event: TreeExpansionEvent) {}
            })
            installMouseSupport()

            val actions = DefaultActionGroup().apply {
                add(object : DumbAwareAction("Refresh Devices & Apps", "Reload devices and app containers", AllIcons.Actions.Refresh) {
                    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
                    override fun actionPerformed(e: AnActionEvent) {
                        reloadDevicesAndApps(forceDeviceRefresh = true)
                    }
                })
                add(object : ToggleAction("User Apps Only", "Hide built-in com.apple.* system apps", AllIcons.General.Filter) {
                    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                    override fun isSelected(e: AnActionEvent): Boolean = userAppsOnly
                    override fun setSelected(e: AnActionEvent, state: Boolean) {
                        userAppsOnly = state
                        rebuildAppTree()
                    }
                })
                addSeparator()
                add(object : DumbAwareAction("Take Screenshot", "Capture iOS Simulator screenshot and open it", AllIcons.Actions.Preview) {
                    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                    override fun update(e: AnActionEvent) {
                        val dev = selectedDevice()
                        e.presentation.isEnabled = dev != null && !dev.isPhysical && dev.isBooted
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        captureScreenshot()
                    }
                })
                add(object : DumbAwareAction("Open URL / Deep Link…", "Send a URL or Universal Link to the simulator", AllIcons.Ide.External_link_arrow) {
                    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                    override fun update(e: AnActionEvent) {
                        val dev = selectedDevice()
                        e.presentation.isEnabled = dev != null && !dev.isPhysical && dev.isBooted
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        promptAndOpenUrl()
                    }
                })
                add(object : DumbAwareAction("Toggle Dark / Light Mode", "Switch iOS Simulator appearance", AllIcons.Actions.SwapPanels) {
                    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                    override fun update(e: AnActionEvent) {
                        val dev = selectedDevice()
                        e.presentation.isEnabled = dev != null && !dev.isPhysical && dev.isBooted
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        toggleAppearance()
                    }
                })
            }

            val toolbar = ActionManager.getInstance().createActionToolbar("KiftAppleDeviceExplorer", actions, true)
            toolbar.targetComponent = panel

            val header = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                border = JBUI.Borders.empty(4, 6)
                add(deviceCombo, BorderLayout.NORTH)
                add(searchField, BorderLayout.CENTER)
            }
            val topContainer = JPanel(BorderLayout()).apply {
                add(toolbar.component, BorderLayout.NORTH)
                add(header, BorderLayout.CENTER)
            }
            val statusBar = JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(3, 8)
                add(statusLabel, BorderLayout.WEST)
            }
            val body = JPanel(BorderLayout()).apply {
                add(JBScrollPane(tree), BorderLayout.CENTER)
                add(statusBar, BorderLayout.SOUTH)
            }

            panel.toolbar = topContainer
            panel.setContent(body)

            reloadDevicesAndApps(forceDeviceRefresh = false)
        }

        private fun selectedDevice(): AppleDeviceService.AppleDevice? =
            deviceCombo.selectedItem as? AppleDeviceService.AppleDevice

        private fun reloadDevicesAndApps(forceDeviceRefresh: Boolean) {
            statusLabel.text = "Loading iOS devices…"
            ApplicationManager.getApplication().executeOnPooledThread {
                val service = AppleDeviceService.getInstance()
                val devices = if (forceDeviceRefresh || !service.hasLoadedOnce) {
                    service.listDevicesBlocking()
                } else {
                    service.getCachedDevices(project)
                }
                // Show connected physical devices and booted simulators first, then other simulators.
                val sorted = devices.filter { !it.isPhysical || it.isConnected }
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    val previousUdid = selectedDevice()?.udid
                    suppressDeviceEvents = true
                    try {
                        val model = DefaultComboBoxModel<AppleDeviceService.AppleDevice>()
                        for (dev in sorted) model.addElement(dev)
                        deviceCombo.model = model
                        val restored = sorted.firstOrNull { it.udid == previousUdid }
                            ?: sorted.firstOrNull { it.isConnected || it.isBooted }
                            ?: sorted.firstOrNull()
                        deviceCombo.selectedItem = restored
                    } finally {
                        suppressDeviceEvents = false
                    }
                    reloadAppsForSelectedDevice()
                }
            }
        }

        private fun reloadAppsForSelectedDevice() {
            val device = selectedDevice()
            if (device == null) {
                currentApps = emptyList()
                rebuildAppTree()
                statusLabel.text = "No booted simulator or connected iOS device."
                return
            }
            if (!device.isPhysical && !device.isBooted) {
                currentApps = emptyList()
                rebuildAppTree()
                statusLabel.text = "${device.name} is shutdown. Boot the simulator to browse app sandboxes."
                return
            }
            statusLabel.text = "Loading installed apps on ${device.name}…"
            ApplicationManager.getApplication().executeOnPooledThread {
                val result = AppleDeviceFileSystem.listInstalledApps(device)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    result.onSuccess { apps ->
                        currentApps = apps
                        rebuildAppTree()
                        val userCount = apps.count { !it.isSystemApp }
                        statusLabel.text = "${device.name}: $userCount user app(s) (${apps.size} total)"
                    }.onFailure { err ->
                        currentApps = emptyList()
                        rebuildAppTree()
                        statusLabel.text = "Failed to load apps: ${err.message}"
                    }
                }
            }
        }

        private fun rebuildAppTree() {
            val query = searchField.text.trim().lowercase(Locale.ROOT)
            rootNode.removeAllChildren()
            val visibleApps = currentApps.filter { app ->
                (!userAppsOnly || !app.isSystemApp) &&
                    (query.isEmpty() ||
                        app.displayName.lowercase(Locale.ROOT).contains(query) ||
                        app.bundleId.lowercase(Locale.ROOT).contains(query))
            }
            for (app in visibleApps) {
                val appNode = DefaultMutableTreeNode(NodeData.AppNode(app))
                appNode.add(DefaultMutableTreeNode(NodeData.PlaceholderNode("Loading…")))
                rootNode.add(appNode)
            }
            treeModel.reload()
        }

        private fun loadChildrenIfNeeded(node: DefaultMutableTreeNode, forceReload: Boolean = false) {
            val device = selectedDevice() ?: return
            val (app, relPath, alreadyLoaded) = when (val data = node.userObject) {
                is NodeData.AppNode -> Triple(data.app, "", data.loaded)
                is NodeData.FileNode -> {
                    if (!data.entry.isDirectory) return
                    Triple(data.app, data.entry.relativePath, data.loaded)
                }
                else -> return
            }
            if (alreadyLoaded && !forceReload) return

            node.removeAllChildren()
            node.add(DefaultMutableTreeNode(NodeData.PlaceholderNode("Loading…")))
            treeModel.reload(node)

            ApplicationManager.getApplication().executeOnPooledThread {
                val result = AppleDeviceFileSystem.listDirectory(device, app, relPath)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    when (val data = node.userObject) {
                        is NodeData.AppNode -> data.loaded = true
                        is NodeData.FileNode -> data.loaded = true
                    }
                    node.removeAllChildren()
                    result.onSuccess { entries ->
                        if (entries.isEmpty()) {
                            node.add(DefaultMutableTreeNode(NodeData.PlaceholderNode("(empty)")))
                        } else {
                            for (entry in entries) {
                                val child = DefaultMutableTreeNode(NodeData.FileNode(app, entry))
                                if (entry.isDirectory) {
                                    child.add(DefaultMutableTreeNode(NodeData.PlaceholderNode("Loading…")))
                                }
                                node.add(child)
                            }
                        }
                    }.onFailure { err ->
                        node.add(DefaultMutableTreeNode(NodeData.PlaceholderNode("Error: ${err.message}")))
                    }
                    treeModel.reload(node)
                }
            }
        }

        private fun installMouseSupport() {
            tree.addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (e.isPopupTrigger) showContextMenu(e)
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (e.isPopupTrigger) showContextMenu(e)
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2 && !e.isPopupTrigger) {
                        val path = tree.getPathForLocation(e.x, e.y) ?: return
                        val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
                        val fileData = node.userObject as? NodeData.FileNode ?: return
                        if (!fileData.entry.isDirectory) {
                            openFileInEditor(fileData.app, fileData.entry)
                        }
                    }
                }
            })
        }

        private fun showContextMenu(e: MouseEvent) {
            val path = tree.getPathForLocation(e.x, e.y) ?: return
            tree.selectionPath = path
            val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
            val device = selectedDevice() ?: return

            val group = DefaultActionGroup()
            when (val data = node.userObject) {
                is NodeData.AppNode -> {
                    val app = data.app
                    if (app.dataContainerPath != null) {
                        group.add(simpleAction("Reveal Data Container in Finder", AllIcons.Actions.MenuOpen) {
                            AppleDeviceFileSystem.revealInFinder(app.dataContainerPath)
                        })
                    }
                    if (app.bundlePath != null) {
                        group.add(simpleAction("Reveal App Bundle in Finder", AllIcons.Nodes.Folder) {
                            AppleDeviceFileSystem.revealInFinder(app.bundlePath)
                        })
                    }
                    group.add(simpleAction("Upload File to Container Root…", AllIcons.Actions.Upload) {
                        uploadIntoDirectory(app, "", node)
                    })
                    if (!device.isPhysical) {
                        group.add(simpleAction("New Folder…", AllIcons.Actions.NewFolder) {
                            createFolderIn(app, "", node)
                        })
                        group.add(simpleAction("Terminate App", AllIcons.Actions.Suspend) {
                            ApplicationManager.getApplication().executeOnPooledThread {
                                AppleDeviceFileSystem.terminateApp(device, app.bundleId)
                            }
                        })
                    }
                    group.addSeparator()
                    group.add(simpleAction("Copy Bundle ID", AllIcons.Actions.Copy) {
                        CopyPasteManager.getInstance().setContents(StringSelection(app.bundleId))
                    })
                    if (app.dataContainerPath != null) {
                        group.add(simpleAction("Copy Container Path", AllIcons.Actions.Copy) {
                            CopyPasteManager.getInstance().setContents(StringSelection(app.dataContainerPath.toString()))
                        })
                    }
                    group.add(simpleAction("Refresh", AllIcons.Actions.Refresh) {
                        loadChildrenIfNeeded(node, forceReload = true)
                    })
                }
                is NodeData.FileNode -> {
                    val app = data.app
                    val entry = data.entry
                    if (!entry.isDirectory) {
                        group.add(simpleAction("Open in Editor", AllIcons.Actions.EditSource) {
                            openFileInEditor(app, entry)
                        })
                        group.add(simpleAction("Save As…", AllIcons.Actions.Download) {
                            saveFileAs(app, entry)
                        })
                    } else {
                        group.add(simpleAction("Upload File Here…", AllIcons.Actions.Upload) {
                            uploadIntoDirectory(app, entry.relativePath, node)
                        })
                        if (!device.isPhysical) {
                            group.add(simpleAction("New Folder…", AllIcons.Actions.NewFolder) {
                                createFolderIn(app, entry.relativePath, node)
                            })
                        }
                    }
                    if (entry.localPath != null) {
                        group.add(simpleAction("Reveal in Finder", AllIcons.Actions.MenuOpen) {
                            AppleDeviceFileSystem.revealInFinder(entry.localPath)
                        })
                    }
                    group.addSeparator()
                    group.add(simpleAction("Copy Path", AllIcons.Actions.Copy) {
                        val text = entry.localPath?.toString() ?: entry.relativePath
                        CopyPasteManager.getInstance().setContents(StringSelection(text))
                    })
                    group.add(simpleAction("Delete…", AllIcons.Actions.GC) {
                        deleteNode(app, entry, node)
                    })
                    if (entry.isDirectory) {
                        group.add(simpleAction("Refresh", AllIcons.Actions.Refresh) {
                            loadChildrenIfNeeded(node, forceReload = true)
                        })
                    }
                }
                else -> return
            }

            ActionManager.getInstance()
                .createActionPopupMenu("KiftAppleDeviceExplorerPopup", group)
                .component
                .show(tree, e.x, e.y)
        }

        private fun openFileInEditor(app: AppleDeviceFileSystem.InstalledApp, entry: AppleDeviceFileSystem.DeviceFileEntry) {
            val device = selectedDevice() ?: return
            statusLabel.text = "Opening ${entry.name}…"
            ApplicationManager.getApplication().executeOnPooledThread {
                val result = AppleDeviceFileSystem.materializeToLocal(device, app, entry, cacheDir)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    result.onSuccess { localPath ->
                        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(localPath)
                        if (vf != null) {
                            vf.refresh(false, false)
                            FileEditorManager.getInstance(project).openFile(vf, true)
                            statusLabel.text = "Opened ${entry.relativePath}"
                        } else {
                            statusLabel.text = "Could not load ${localPath.fileName} into IDE."
                        }
                    }.onFailure { err ->
                        statusLabel.text = "Failed to open ${entry.name}: ${err.message}"
                    }
                }
            }
        }

        private fun saveFileAs(app: AppleDeviceFileSystem.InstalledApp, entry: AppleDeviceFileSystem.DeviceFileEntry) {
            val device = selectedDevice() ?: return
            val saver = FileChooserFactory.getInstance()
                .createSaveFileDialog(FileSaverDescriptor("Save File From iOS Sandbox", "Choose destination"), project)
            val destWrapper = saver.save(entry.name) ?: return
            val destPath = destWrapper.file.toPath()
            ApplicationManager.getApplication().executeOnPooledThread {
                val res = AppleDeviceFileSystem.materializeToLocal(device, app, entry, cacheDir).mapCatching { src ->
                    Files.copy(src, destPath, StandardCopyOption.REPLACE_EXISTING)
                }
                ApplicationManager.getApplication().invokeLater {
                    statusLabel.text = res.fold(
                        onSuccess = { "Saved ${entry.name} to $destPath" },
                        onFailure = { "Save failed: ${it.message}" }
                    )
                }
            }
        }

        private fun uploadIntoDirectory(
            app: AppleDeviceFileSystem.InstalledApp,
            dirRelPath: String,
            dirNode: DefaultMutableTreeNode
        ) {
            val device = selectedDevice() ?: return
            val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
                .withTitle("Upload File to iOS Sandbox")
            val chosen = FileChooser.chooseFile(descriptor, project, null) ?: return
            val srcPath = chosen.toNioPath()
            ApplicationManager.getApplication().executeOnPooledThread {
                val res = AppleDeviceFileSystem.uploadFile(device, app, dirRelPath, srcPath)
                ApplicationManager.getApplication().invokeLater {
                    statusLabel.text = res.fold(
                        onSuccess = {
                            loadChildrenIfNeeded(dirNode, forceReload = true)
                            "Uploaded ${srcPath.fileName}"
                        },
                        onFailure = { "Upload failed: ${it.message}" }
                    )
                }
            }
        }

        private fun createFolderIn(
            app: AppleDeviceFileSystem.InstalledApp,
            parentRelPath: String,
            dirNode: DefaultMutableTreeNode
        ) {
            val device = selectedDevice() ?: return
            val folderName = Messages.showInputDialog(project, "Folder name:", "New Sandbox Folder", null)?.trim()
            if (folderName.isNullOrEmpty()) return
            ApplicationManager.getApplication().executeOnPooledThread {
                val res = AppleDeviceFileSystem.createDirectory(device, app, parentRelPath, folderName)
                ApplicationManager.getApplication().invokeLater {
                    statusLabel.text = res.fold(
                        onSuccess = {
                            loadChildrenIfNeeded(dirNode, forceReload = true)
                            "Created folder $folderName"
                        },
                        onFailure = { "Create folder failed: ${it.message}" }
                    )
                }
            }
        }

        private fun deleteNode(
            app: AppleDeviceFileSystem.InstalledApp,
            entry: AppleDeviceFileSystem.DeviceFileEntry,
            node: DefaultMutableTreeNode
        ) {
            val device = selectedDevice() ?: return
            val confirm = Messages.showYesNoDialog(
                project,
                "Delete '${entry.relativePath}' from ${app.bundleId}?",
                "Delete Sandbox Item",
                Messages.getWarningIcon()
            )
            if (confirm != Messages.YES) return
            val parentNode = node.parent as? DefaultMutableTreeNode
            ApplicationManager.getApplication().executeOnPooledThread {
                val res = AppleDeviceFileSystem.deleteEntry(device, app, entry)
                ApplicationManager.getApplication().invokeLater {
                    statusLabel.text = res.fold(
                        onSuccess = {
                            if (parentNode != null) loadChildrenIfNeeded(parentNode, forceReload = true)
                            "Deleted ${entry.name}"
                        },
                        onFailure = { "Delete failed: ${it.message}" }
                    )
                }
            }
        }

        private fun captureScreenshot() {
            val device = selectedDevice() ?: return
            val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
            val targetPng = cacheDir.resolve("screenshots").resolve("${device.name.replace(' ', '_')}-$ts.png")
            statusLabel.text = "Capturing screenshot from ${device.name}…"
            ApplicationManager.getApplication().executeOnPooledThread {
                val res = AppleDeviceFileSystem.takeSimulatorScreenshot(device, targetPng)
                ApplicationManager.getApplication().invokeLater {
                    res.onSuccess { png ->
                        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(png)
                        if (vf != null) {
                            FileEditorManager.getInstance(project).openFile(vf, true)
                        }
                        statusLabel.text = "Saved screenshot: $png"
                    }.onFailure { err ->
                        statusLabel.text = "Screenshot failed: ${err.message}"
                    }
                }
            }
        }

        private fun promptAndOpenUrl() {
            val device = selectedDevice() ?: return
            val url = Messages.showInputDialog(
                project,
                "Enter Deep Link or Universal Link URL:",
                "Open URL on ${device.name}",
                null
            )?.trim()
            if (url.isNullOrEmpty()) return
            ApplicationManager.getApplication().executeOnPooledThread {
                val res = AppleDeviceFileSystem.openSimulatorUrl(device, url)
                ApplicationManager.getApplication().invokeLater {
                    statusLabel.text = res.fold(
                        onSuccess = { "Opened URL on ${device.name}: $url" },
                        onFailure = { "Open URL failed: ${it.message}" }
                    )
                }
            }
        }

        private fun toggleAppearance() {
            val device = selectedDevice() ?: return
            val dark = darkModeNext
            darkModeNext = !darkModeNext
            ApplicationManager.getApplication().executeOnPooledThread {
                val res = AppleDeviceFileSystem.setSimulatorAppearance(device, dark)
                ApplicationManager.getApplication().invokeLater {
                    statusLabel.text = res.fold(
                        onSuccess = { "Switched ${device.name} to ${if (dark) "Dark" else "Light"} Mode" },
                        onFailure = { "Appearance switch failed: ${it.message}" }
                    )
                }
            }
        }

        private fun simpleAction(text: String, icon: javax.swing.Icon?, onPerform: () -> Unit): DumbAwareAction =
            object : DumbAwareAction(text, null, icon) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    onPerform()
                }
            }
    }

    private class ExplorerCellRenderer : ColoredTreeCellRenderer() {
        private val dateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)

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
            when (val data = node.userObject) {
                is NodeData.AppNode -> {
                    icon = AppleIcons.TargetApplication
                    append(data.app.displayName, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append("  ${data.app.bundleId}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    if (data.app.version.isNotBlank()) {
                        append("  v${data.app.version}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    }
                }
                is NodeData.FileNode -> {
                    val entry = data.entry
                    icon = if (entry.isDirectory) {
                        AllIcons.Nodes.Folder
                    } else {
                        FileTypeManager.getInstance().getFileTypeByFileName(entry.name).icon ?: AllIcons.FileTypes.Any_type
                    }
                    append(entry.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    if (!entry.isDirectory) {
                        append("  ${AppleDeviceFileSystem.formatFileSize(entry.sizeBytes)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    if (entry.modifiedEpochMs > 0L) {
                        append("  ${dateFormat.format(Date(entry.modifiedEpochMs))}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    }
                }
                is NodeData.PlaceholderNode -> {
                    append(data.text, SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                }
            }
        }
    }
}
