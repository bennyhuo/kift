package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Resolves and extracts the exported Objective-C / Swift header declaration for a Kotlin symbol
 * from compiled Kotlin/Native framework umbrella headers.
 */
object KmpExportedApiFinder {
    data class ExportedApiMatch(
        val frameworkName: String,
        val headerFile: Path,
        val zeroBasedLine: Int,
        val objcSnippet: String,
        val swiftNameHint: String?
    )

    private val SWIFT_NAME_REGEX = Regex(
        """(?:__attribute__\s*\(\(\s*swift_name\s*\(\s*"([^"]+)"\s*\)\s*\)\)|NS_SWIFT_NAME\s*\(\s*([^)]+)\s*\))"""
    )

    fun discoverKmpHeaders(project: Project): List<Pair<Path, KmpHeaderResolver.HeaderInfo>> {
        val candidates = LinkedHashSet<Path>()
        val service = project.getService(AppleWorkspaceService::class.java)
        if (service != null) {
            for (snap in service.snapshots()) {
                for (dir in snap.kmpFrameworkDirs) {
                    collectFrameworkHeaders(dir, candidates, maxDepth = 4)
                }
                for (proj in snap.projects) {
                    for (dir in proj.derivedProductDirs) {
                        collectFrameworkHeaders(dir, candidates, maxDepth = 4)
                    }
                    for (target in proj.targets) {
                        for (fwDir in target.frameworkSearchPaths) {
                            collectFrameworkHeaders(fwDir, candidates, maxDepth = 3)
                        }
                    }
                }
            }
        }
        project.basePath?.let { base ->
            val root = Path.of(base)
            for (sub in listOf("build/bin", "build/XCFrameworks", "shared/build/bin", "shared/build/XCFrameworks")) {
                collectFrameworkHeaders(root.resolve(sub), candidates, maxDepth = 5)
            }
        }

        return candidates.mapNotNull { path ->
            val info = KmpHeaderResolver.inspectHeader(path)
            if (info.isKmpHeader) path to info else null
        }
    }

    private fun collectFrameworkHeaders(dir: Path, out: MutableSet<Path>, maxDepth: Int) {
        if (!Files.isDirectory(dir)) return
        try {
            Files.walk(dir, maxDepth).use { stream ->
                stream.filter { p ->
                    val name = p.fileName?.toString().orEmpty()
                    name.endsWith(".h") &&
                        p.parent?.fileName?.toString() == "Headers" &&
                        p.parent?.parent?.fileName?.toString()?.endsWith(".framework") == true
                }.forEach { out.add(it.toAbsolutePath().normalize()) }
            }
        } catch (_: Exception) {
        }
    }

    fun findInHeader(
        headerFile: Path,
        headerInfo: KmpHeaderResolver.HeaderInfo,
        ownerKotlinName: String,
        memberName: String?
    ): ExportedApiMatch? {
        val text = try {
            Files.readString(headerFile, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        return findInHeaderText(headerFile, headerInfo, text, ownerKotlinName, memberName)
    }

    internal fun findInHeaderText(
        headerFile: Path,
        headerInfo: KmpHeaderResolver.HeaderInfo,
        headerText: String,
        ownerKotlinName: String,
        memberName: String?
    ): ExportedApiMatch? {
        val lines = headerText.split('\n')
        val prefix = headerInfo.classPrefix
        val expectedObjcNames = linkedSetOf(
            "$prefix$ownerKotlinName",
            ownerKotlinName,
            "${prefix}${ownerKotlinName}Kt",
            "${ownerKotlinName}Kt"
        )

        var blockStart = -1
        var blockEnd = -1
        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("@interface ") || trimmed.startsWith("@protocol ")) {
                val tokens = trimmed.split(Regex("[\\s:<(]+"))
                val declName = tokens.getOrNull(1).orEmpty()
                val swiftName = extractSwiftName(lines, i)
                val matchesOwner = declName in expectedObjcNames ||
                    swiftName.equals(ownerKotlinName, ignoreCase = false)
                if (matchesOwner) {
                    blockStart = includeLeadingAttributes(lines, i)
                    blockEnd = findBlockEnd(lines, i)
                    break
                }
            }
        }
        if (blockStart < 0) return null

        if (memberName.isNullOrBlank()) {
            val maxLines = minOf(blockEnd, blockStart + 60)
            val snippet = lines.subList(blockStart, maxLines + 1).joinToString("\n") +
                if (blockEnd > maxLines) "\n// ... (${blockEnd - maxLines} more lines)" else ""
            val swiftHint = extractSwiftName(lines, blockStart, minOf(blockEnd, blockStart + 5))
            return ExportedApiMatch(headerInfo.frameworkName, headerFile, blockStart, snippet, swiftHint)
        }

        // Find the specific member (method or property) inside the matched @interface/@protocol block.
        val memberRegex = Regex("""\b${Regex.escape(memberName)}(?:[A-Z_]|[:;\s(]|$)""")
        for (i in blockStart..blockEnd) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("@property") || trimmed.startsWith("-") || trimmed.startsWith("+")) {
                if (memberRegex.containsMatchIn(trimmed)) {
                    val mStart = includeLeadingAttributes(lines, i)
                    var mEnd = i
                    while (mEnd < blockEnd && !lines[mEnd].contains(';')) {
                        mEnd++
                    }
                    val ownerHeaderLine = lines.subList(blockStart, minOf(blockEnd + 1, blockStart + 4))
                        .firstOrNull { it.trim().startsWith("@interface ") || it.trim().startsWith("@protocol ") }
                        .orEmpty()
                    val memberSnippet = lines.subList(mStart, mEnd + 1).joinToString("\n")
                    val fullSnippet = if (ownerHeaderLine.isNotBlank()) {
                        "$ownerHeaderLine\n...\n$memberSnippet\n@end"
                    } else {
                        memberSnippet
                    }
                    val swiftHint = extractSwiftNameInRange(lines, mStart, mEnd)
                    return ExportedApiMatch(headerInfo.frameworkName, headerFile, mStart, fullSnippet, swiftHint)
                }
            }
        }

        // Fallback to showing the enclosing owner declaration if exact member name was mangled.
        val maxLines = minOf(blockEnd, blockStart + 40)
        val snippet = lines.subList(blockStart, maxLines + 1).joinToString("\n")
        return ExportedApiMatch(headerInfo.frameworkName, headerFile, blockStart, snippet, extractSwiftNameInRange(lines, blockStart, minOf(blockEnd, blockStart + 3)))
    }

    private fun includeLeadingAttributes(lines: List<String>, declIndex: Int): Int {
        var idx = declIndex
        while (idx > 0) {
            val prev = lines[idx - 1].trim()
            if (prev.startsWith("__attribute__") || prev.startsWith("NS_") || prev.startsWith("/**") || prev.startsWith("*")) {
                idx--
            } else {
                break
            }
        }
        return idx
    }

    private fun findBlockEnd(lines: List<String>, startIdx: Int): Int {
        for (i in startIdx until lines.size) {
            if (lines[i].trim() == "@end") return i
        }
        return minOf(lines.lastIndex, startIdx + 30)
    }

    private fun extractSwiftName(lines: List<String>, fromIdx: Int, toIdx: Int = fromIdx): String? {
        val lo = includeLeadingAttributes(lines, fromIdx)
        return extractSwiftNameInRange(lines, lo, toIdx)
    }

    private fun extractSwiftNameInRange(lines: List<String>, fromIdx: Int, toIdx: Int): String? {
        val lo = fromIdx.coerceAtLeast(0)
        val hi = toIdx.coerceAtMost(lines.lastIndex)
        for (i in lo..hi) {
            val m = SWIFT_NAME_REGEX.find(lines[i]) ?: continue
            val captured = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
            if (captured.isNotEmpty()) return captured
        }
        return null
    }
}

/**
 * Editor popup action on Kotlin declarations showing the exported Objective-C / Swift header
 * signature from compiled Kotlin/Native `.framework` headers.
 */
class KmpExportedApiPreviewAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val psiFile = e.getData(CommonDataKeys.PSI_FILE)
        val isKotlin = psiFile is KtFile
        e.presentation.isEnabledAndVisible = isKotlin
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val ktFile = e.getData(CommonDataKeys.PSI_FILE) as? KtFile ?: return
        val elem = ktFile.findElementAt(editor.caretModel.offset) ?: return
        val (ownerName, memberName, titleLabel) = resolveKotlinTarget(ktFile, elem) ?: return

        ApplicationManager.getApplication().executeOnPooledThread {
            val headers = KmpExportedApiFinder.discoverKmpHeaders(project)
            val match = headers.firstNotNullOfOrNull { (path, info) ->
                KmpExportedApiFinder.findInHeader(path, info, ownerName, memberName)
            }
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (match == null) {
                    Messages.showInfoMessage(
                        project,
                        "No exported Objective-C header declaration was found for '$titleLabel'.\n" +
                            "Build the iOS framework once so *.framework/Headers/*.h is up to date.",
                        "Exported ObjC / Swift API (Kift)"
                    )
                } else {
                    KmpExportedApiPreviewDialog(project, titleLabel, match).show()
                }
            }
        }
    }

    private fun resolveKotlinTarget(ktFile: KtFile, elem: PsiElement): Triple<String, String?, String>? {
        val decl = PsiTreeUtil.getParentOfType(elem, KtDeclaration::class.java, false)
        val enclosingClass = PsiTreeUtil.getParentOfType(elem, KtClassOrObject::class.java, false)
        return when (decl) {
            is KtClassOrObject -> {
                val name = decl.name ?: return null
                Triple(name, null, name)
            }
            is KtNamedFunction -> {
                val fnName = decl.name ?: return null
                val owner = enclosingClass?.name ?: ktFile.name.removeSuffix(".kt")
                Triple(owner, fnName, "$owner.$fnName()")
            }
            is KtProperty -> {
                val propName = decl.name ?: return null
                val owner = enclosingClass?.name ?: ktFile.name.removeSuffix(".kt")
                Triple(owner, propName, "$owner.$propName")
            }
            else -> {
                val owner = enclosingClass?.name ?: ktFile.name.removeSuffix(".kt")
                Triple(owner, null, owner)
            }
        }
    }
}

private class KmpExportedApiPreviewDialog(
    private val project: Project,
    symbolTitle: String,
    private val match: KmpExportedApiFinder.ExportedApiMatch
) : DialogWrapper(project, true) {

    private val document = EditorFactory.getInstance().createDocument(match.objcSnippet)
    private val viewer = EditorFactory.getInstance().createViewer(document, project)

    init {
        title = "Exported ObjC / Swift API — $symbolTitle"
        setOKButtonText("Close")
        val cType = FileTypeManager.getInstance().getFileTypeByExtension("h")
        (viewer as? EditorEx)?.highlighter =
            EditorHighlighterFactory.getInstance().createEditorHighlighter(project, cType)
        init()
    }

    override fun createActions() = arrayOf(okAction)

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            preferredSize = Dimension(JBUI.scale(760), JBUI.scale(380))
        }
        val swiftText = match.swiftNameHint?.let { "   |   Swift name: $it" }.orEmpty()
        val infoLabel = JBLabel("Framework: ${match.frameworkName}.framework   |   ${match.headerFile.fileName}:${match.zeroBasedLine + 1}$swiftText")

        val openButton = JButton("Open Header", AllIcons.Actions.EditSource).apply {
            addActionListener {
                val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(match.headerFile)
                if (vf != null) {
                    OpenFileDescriptor(project, vf, match.zeroBasedLine, 0).navigate(true)
                    close(OK_EXIT_CODE)
                }
            }
        }
        val copyButton = JButton("Copy", AllIcons.Actions.Copy).apply {
            addActionListener {
                CopyPasteManager.getInstance().setContents(StringSelection(match.objcSnippet))
            }
        }

        val topBar = JPanel(BorderLayout()).apply {
            add(infoLabel, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                add(copyButton)
                add(openButton)
            }, BorderLayout.EAST)
        }
        root.add(topBar, BorderLayout.NORTH)
        root.add(viewer.component, BorderLayout.CENTER)
        return root
    }

    override fun dispose() {
        if (!viewer.isDisposed) {
            EditorFactory.getInstance().releaseEditor(viewer)
        }
        super.dispose()
    }
}
