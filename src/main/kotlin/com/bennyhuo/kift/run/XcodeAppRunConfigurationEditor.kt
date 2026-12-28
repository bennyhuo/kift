package com.bennyhuo.kift.run

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextBrowseFolderListener
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/**
 * Settings editor UI for [XcodeAppRunConfiguration].
 */
class XcodeAppRunConfigurationEditor(private val project: Project) :
    SettingsEditor<XcodeAppRunConfiguration>() {

    private val workspaceField = TextFieldWithBrowseButton()
    private val activeWorkspacesCombo = ComboBox<String>()
    private val schemeCombo = ComboBox<String>().apply { isEditable = true }
    private val configurationCombo = ComboBox(arrayOf("Debug", "Release")).apply { isEditable = true }
    private val extraBuildArgsField = javax.swing.JTextField()
    private val launchArgsField = javax.swing.JTextField()

    private val panel: JPanel
    private var suppressWorkspaceEvents = false
    private var schemesByName: Map<String, XcodeSchemeReader.SchemeInfo> = emptyMap()

    init {
        val descriptor = FileChooserDescriptor(false, true, false, false, false, false)
            .withFileFilter { file ->
                file != null && file.isInLocalFileSystem && (
                    file.name.endsWith(".xcworkspace", ignoreCase = true) ||
                        file.name.endsWith(".xcodeproj", ignoreCase = true)
                    )
            }
            .withTitle("Select Xcode Workspace or Project")
            .withDescription("Choose an .xcworkspace or .xcodeproj directory.")
        descriptor.isForcedToUseIdeaFileChooser = true
        workspaceField.addBrowseFolderListener(TextBrowseFolderListener(descriptor, project))
        workspaceField.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!suppressWorkspaceEvents) {
                    refreshSchemesAsync(workspaceField.text.trim(), keepCurrent = true)
                }
            }
        })

        populateActiveWorkspaces()
        activeWorkspacesCombo.addActionListener {
            if (suppressWorkspaceEvents) return@addActionListener
            val chosen = activeWorkspacesCombo.selectedItem as? String ?: return@addActionListener
            if (chosen.isNotBlank() && chosen != workspaceField.text.trim()) {
                workspaceField.text = chosen
                refreshSchemesAsync(chosen, keepCurrent = false)
            }
        }

        val workspacePanel = JPanel(BorderLayout(6, 0)).apply {
            add(workspaceField, BorderLayout.CENTER)
            if (activeWorkspacesCombo.itemCount > 1) {
                add(activeWorkspacesCombo, BorderLayout.SOUTH)
            }
        }

        val deviceNote = JBLabel(
            "Target device or simulator is selected from the main toolbar device selector.",
            UIUtil.ComponentStyle.SMALL,
            UIUtil.FontColor.BRIGHTER
        )

        panel = FormBuilder.createFormBuilder()
            .addLabeledComponent("Workspace / Project:", workspacePanel, 1, false)
            .addLabeledComponent("Scheme:", schemeCombo, 1, false)
            .addLabeledComponent("Build Configuration:", configurationCombo, 1, false)
            .addLabeledComponent("Target Device:", deviceNote, 1, false)
            .addLabeledComponent("Extra xcodebuild args:", extraBuildArgsField, 1, false)
            .addLabeledComponent("App launch args:", launchArgsField, 1, false)
            .panel
    }

    private fun populateActiveWorkspaces() {
        val model = DefaultComboBoxModel<String>()
        model.addElement("")
        val snapshots = project.getService(AppleWorkspaceService::class.java)
            ?.snapshots()
            ?.filter { it.kind != AppleWorkspaceModel.Kind.SWIFT_PACKAGE }
            .orEmpty()
        for (snap in snapshots) {
            model.addElement(snap.entry.toString())
        }
        activeWorkspacesCombo.model = model
    }

    override fun createEditor(): JComponent = panel

    override fun resetEditorFrom(s: XcodeAppRunConfiguration) {
        suppressWorkspaceEvents = true
        try {
            workspaceField.text = s.workspacePath
            activeWorkspacesCombo.selectedItem = s.workspacePath
            setComboText(schemeCombo, s.scheme)
            setComboText(configurationCombo, s.configuration)
            extraBuildArgsField.text = s.extraBuildArgs
            launchArgsField.text = s.launchArgs
        } finally {
            suppressWorkspaceEvents = false
        }
        if (s.workspacePath.isNotBlank()) {
            refreshSchemesAsync(s.workspacePath, keepCurrent = true)
        }
    }

    override fun applyEditorTo(s: XcodeAppRunConfiguration) {
        val prevWorkspace = s.workspacePath
        val prevScheme = s.scheme
        val prevConfig = s.configuration
        val prevExtra = s.extraBuildArgs
        val prevLaunch = s.launchArgs

        s.workspacePath = workspaceField.text.trim()
        s.scheme = (schemeCombo.editor.item?.toString() ?: schemeCombo.selectedItem?.toString()).orEmpty().trim()
        s.configuration = (configurationCombo.editor.item?.toString() ?: configurationCombo.selectedItem?.toString())
            .orEmpty().trim().ifEmpty { "Debug" }
        schemesByName[s.scheme]?.let { s.productKind = it.productKind }
        s.extraBuildArgs = extraBuildArgsField.text.trim()
        s.launchArgs = launchArgsField.text.trim()

        if (s.workspacePath != prevWorkspace ||
            s.scheme != prevScheme ||
            s.configuration != prevConfig ||
            s.extraBuildArgs != prevExtra ||
            s.launchArgs != prevLaunch
        ) {
            // Preserve user-customized run configurations across workspace re-syncs.
            s.autoManaged = false
        }
    }

    private fun refreshSchemesAsync(rawPath: String, keepCurrent: Boolean) {
        if (rawPath.isBlank()) return
        val base = project.basePath?.let { Path.of(it) }
        val resolved = AppleWorkspaceService.resolveEntryPath(base, rawPath)
        ApplicationManager.getApplication().executeOnPooledThread {
            val schemes = if (Files.exists(resolved)) {
                XcodeSchemeReader.discoverRunnableSchemes(resolved, includeHiddenPods = true)
            } else {
                emptyList()
            }
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                schemesByName = schemes.associateBy { it.name }
                val currentText = schemeCombo.editor.item?.toString().orEmpty().trim()
                val model = DefaultComboBoxModel<String>()
                for (scheme in schemes) {
                    model.addElement(scheme.name)
                }
                if (keepCurrent && currentText.isNotEmpty() && schemes.none { it.name == currentText }) {
                    model.insertElementAt(currentText, 0)
                }
                schemeCombo.model = model
                if (keepCurrent && currentText.isNotEmpty()) {
                    setComboText(schemeCombo, currentText)
                } else if (schemes.isNotEmpty()) {
                    setComboText(schemeCombo, schemes.first().name)
                }
            }
        }
    }

    private fun setComboText(combo: ComboBox<String>, text: String) {
        combo.selectedItem = text
        combo.editor.item = text
    }
}
