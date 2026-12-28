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
import javax.swing.JTextField
import javax.swing.event.DocumentEvent

/**
 * Settings editor UI for [XcodeTestRunConfiguration].
 */
class XcodeTestRunConfigurationEditor(private val project: Project) :
    SettingsEditor<XcodeTestRunConfiguration>() {

    private val workspaceField = TextFieldWithBrowseButton()
    private val activeWorkspacesCombo = ComboBox<String>()
    private val schemeCombo = ComboBox<String>().apply { isEditable = true }
    private val testPlanCombo = ComboBox<String>().apply { isEditable = true }
    private val configurationCombo = ComboBox(arrayOf("Debug", "Release")).apply { isEditable = true }
    private val onlyTestingField = JTextField().apply {
        toolTipText = "Optional comma/space-separated specifiers, e.g. MyTests/LoginTests/testSuccess"
    }
    private val skipTestingField = JTextField().apply {
        toolTipText = "Optional comma/space-separated specifiers to skip"
    }
    private val extraBuildArgsField = JTextField()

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
        schemeCombo.addActionListener {
            if (!suppressWorkspaceEvents) {
                val chosenScheme = (schemeCombo.editor.item?.toString() ?: schemeCombo.selectedItem?.toString()).orEmpty().trim()
                updateTestPlanCombo(chosenScheme, keepCurrent = false)
            }
        }

        val workspacePanel = JPanel(BorderLayout(6, 0)).apply {
            add(workspaceField, BorderLayout.CENTER)
            if (activeWorkspacesCombo.itemCount > 1) {
                add(activeWorkspacesCombo, BorderLayout.SOUTH)
            }
        }

        val deviceNote = JBLabel(
            "Target simulator or physical device is selected from the main toolbar device selector.",
            UIUtil.ComponentStyle.SMALL,
            UIUtil.FontColor.BRIGHTER
        )

        panel = FormBuilder.createFormBuilder()
            .addLabeledComponent("Workspace / Project:", workspacePanel, 1, false)
            .addLabeledComponent("Scheme:", schemeCombo, 1, false)
            .addLabeledComponent("Test Plan (optional):", testPlanCombo, 1, false)
            .addLabeledComponent("Build Configuration:", configurationCombo, 1, false)
            .addLabeledComponent("Target Device:", deviceNote, 1, false)
            .addLabeledComponent("Only testing (-only-testing):", onlyTestingField, 1, false)
            .addLabeledComponent("Skip testing (-skip-testing):", skipTestingField, 1, false)
            .addLabeledComponent("Extra xcodebuild args:", extraBuildArgsField, 1, false)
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

    override fun resetEditorFrom(s: XcodeTestRunConfiguration) {
        suppressWorkspaceEvents = true
        try {
            workspaceField.text = s.workspacePath
            activeWorkspacesCombo.selectedItem = s.workspacePath
            setComboText(schemeCombo, s.scheme)
            setComboText(testPlanCombo, s.testPlan)
            setComboText(configurationCombo, s.configuration)
            onlyTestingField.text = s.onlyTesting
            skipTestingField.text = s.skipTesting
            extraBuildArgsField.text = s.extraBuildArgs
        } finally {
            suppressWorkspaceEvents = false
        }
        if (s.workspacePath.isNotBlank()) {
            refreshSchemesAsync(s.workspacePath, keepCurrent = true)
        }
    }

    override fun applyEditorTo(s: XcodeTestRunConfiguration) {
        val prev = listOf(s.workspacePath, s.scheme, s.testPlan, s.configuration, s.onlyTesting, s.skipTesting, s.extraBuildArgs)
        s.workspacePath = workspaceField.text.trim()
        s.scheme = (schemeCombo.editor.item?.toString() ?: schemeCombo.selectedItem?.toString()).orEmpty().trim()
        s.testPlan = (testPlanCombo.editor.item?.toString() ?: testPlanCombo.selectedItem?.toString()).orEmpty().trim()
        s.configuration = (configurationCombo.editor.item?.toString() ?: configurationCombo.selectedItem?.toString())
            .orEmpty().trim().ifEmpty { "Debug" }
        s.onlyTesting = onlyTestingField.text.trim()
        s.skipTesting = skipTestingField.text.trim()
        s.extraBuildArgs = extraBuildArgsField.text.trim()

        val next = listOf(s.workspacePath, s.scheme, s.testPlan, s.configuration, s.onlyTesting, s.skipTesting, s.extraBuildArgs)
        if (next != prev) {
            s.autoManaged = false
        }
    }

    private fun refreshSchemesAsync(rawPath: String, keepCurrent: Boolean) {
        if (rawPath.isBlank()) return
        val base = project.basePath?.let { Path.of(it) }
        val resolved = AppleWorkspaceService.resolveEntryPath(base, rawPath)
        ApplicationManager.getApplication().executeOnPooledThread {
            val testable = if (Files.exists(resolved)) {
                XcodeSchemeReader.discoverTestableSchemes(resolved, includeHiddenPods = true)
            } else {
                emptyList()
            }
            val schemes = testable.ifEmpty {
                if (Files.exists(resolved)) {
                    XcodeSchemeReader.discoverRunnableSchemes(resolved, includeHiddenPods = true)
                } else {
                    emptyList()
                }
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
                suppressWorkspaceEvents = true
                try {
                    schemeCombo.model = model
                    val selectedScheme = if (keepCurrent && currentText.isNotEmpty()) {
                        currentText
                    } else {
                        schemes.firstOrNull()?.name.orEmpty()
                    }
                    if (selectedScheme.isNotEmpty()) {
                        setComboText(schemeCombo, selectedScheme)
                    }
                    updateTestPlanCombo(selectedScheme, keepCurrent = keepCurrent)
                } finally {
                    suppressWorkspaceEvents = false
                }
            }
        }
    }

    private fun updateTestPlanCombo(schemeName: String, keepCurrent: Boolean) {
        val currentPlan = testPlanCombo.editor.item?.toString().orEmpty().trim()
        val plans = schemesByName[schemeName]?.testPlans.orEmpty()
        val model = DefaultComboBoxModel<String>()
        model.addElement("")
        for (plan in plans) {
            model.addElement(plan)
        }
        if (keepCurrent && currentPlan.isNotEmpty() && currentPlan !in plans) {
            model.addElement(currentPlan)
        }
        testPlanCombo.model = model
        setComboText(testPlanCombo, if (keepCurrent) currentPlan else "")
    }

    private fun setComboText(combo: ComboBox<String>, text: String) {
        combo.selectedItem = text
        combo.editor.item = text
    }
}
