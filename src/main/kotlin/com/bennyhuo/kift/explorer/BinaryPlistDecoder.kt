package com.bennyhuo.kift.explorer

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Decodes Apple binary Property List files (`bplist00` / `bplist01`) to human-readable XML
 * using macOS's `/usr/bin/plutil`.
 */
object BinaryPlistDecoder {
    private val BPLIST_MAGIC = "bplist".toByteArray(StandardCharsets.US_ASCII)

    fun isBinaryPlist(bytes: ByteArray): Boolean {
        if (bytes.size < BPLIST_MAGIC.size) return false
        for (i in BPLIST_MAGIC.indices) {
            if (bytes[i] != BPLIST_MAGIC[i]) return false
        }
        return true
    }

    fun isBinaryPlist(path: Path): Boolean {
        if (!Files.isRegularFile(path)) return false
        return try {
            Files.newInputStream(path).use { input ->
                val header = ByteArray(BPLIST_MAGIC.size)
                val read = input.read(header)
                read == header.size && isBinaryPlist(header)
            }
        } catch (_: IOException) {
            false
        }
    }

    fun decodeToXml(path: Path): Result<String> {
        if (!Files.isRegularFile(path)) {
            return Result.failure(IOException("File does not exist: $path"))
        }
        return try {
            val process = ProcessBuilder("/usr/bin/plutil", "-convert", "xml1", "-o", "-", path.toString())
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            if (!process.waitFor(10L, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return Result.failure(IOException("plutil timed out decoding ${path.fileName}"))
            }
            if (process.exitValue() != 0) {
                return Result.failure(IOException(output.ifBlank { "plutil failed with exit ${process.exitValue()}" }))
            }
            Result.success(output)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}

/**
 * Automatically shows a syntax-highlighted XML preview tab whenever a binary Apple `.plist`
 * (e.g. from an iOS app sandbox `Library/Preferences/` or Xcode `.app` bundle) is opened.
 */
class BinaryPlistFileEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean {
        if (!file.isInLocalFileSystem || file.isDirectory) return false
        val name = file.name.lowercase()
        if (!name.endsWith(".plist") && !name.endsWith(".strings") && !name.endsWith(".xcprivacy")) {
            return false
        }
        return try {
            BinaryPlistDecoder.isBinaryPlist(file.toNioPath())
        } catch (_: Throwable) {
            false
        }
    }

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        BinaryPlistFileEditor(project, file)

    override fun getEditorTypeId(): String = "kift-binary-plist-preview"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.PLACE_BEFORE_DEFAULT_EDITOR
}

private class BinaryPlistFileEditor(
    private val project: Project,
    private val virtualFile: VirtualFile
) : UserDataHolderBase(), FileEditor {

    private val document = EditorFactory.getInstance().createDocument("Decoding binary plist...")
    private val editor = EditorFactory.getInstance().createViewer(document, project)
    private val statusLabel = JBLabel("Binary Property List (decoded via plutil)")
    private val rootPanel = JPanel(BorderLayout())

    init {
        val xmlType = FileTypeManager.getInstance().getFileTypeByExtension("xml")
        (editor as? EditorEx)?.highlighter =
            EditorHighlighterFactory.getInstance().createEditorHighlighter(project, xmlType)

        val copyButton = JButton("Copy XML", AllIcons.Actions.Copy).apply {
            addActionListener {
                CopyPasteManager.getInstance().setContents(StringSelection(document.text))
            }
        }
        val refreshButton = JButton("Reload", AllIcons.Actions.Refresh).apply {
            addActionListener { reloadAsync() }
        }
        val toolbar = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.empty(4, 8)
            add(statusLabel, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                add(copyButton)
                add(refreshButton)
            }, BorderLayout.EAST)
        }
        rootPanel.add(toolbar, BorderLayout.NORTH)
        rootPanel.add(editor.component, BorderLayout.CENTER)
        reloadAsync()
    }

    private fun reloadAsync() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = try {
                BinaryPlistDecoder.decodeToXml(virtualFile.toNioPath())
            } catch (t: Throwable) {
                Result.failure(t)
            }
            ApplicationManager.getApplication().invokeLater {
                if (editor.isDisposed) return@invokeLater
                val text = result.fold(
                    onSuccess = { it.replace("\r\n", "\n") },
                    onFailure = { "<!-- Failed to decode binary plist: ${it.message} -->" }
                )
                ApplicationManager.getApplication().runWriteAction {
                    document.setText(text)
                }
            }
        }
    }

    override fun getComponent(): JComponent = rootPanel
    override fun getPreferredFocusedComponent(): JComponent = editor.contentComponent
    override fun getName(): String = "Plist Preview"
    override fun setState(state: FileEditorState) {}
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = virtualFile.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getFile(): VirtualFile = virtualFile

    override fun dispose() {
        if (!editor.isDisposed) {
            EditorFactory.getInstance().releaseEditor(editor)
        }
    }
}
