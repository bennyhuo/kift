package com.bennyhuo.kift.lsp

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientDescriptor
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspDiagnosticsCustomizer
import com.intellij.platform.lsp.api.customization.LspDiagnosticsDisabled
import com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
import com.intellij.platform.lsp.api.customization.LspFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspGoToDefinitionCustomizer
import com.intellij.platform.lsp.api.customization.LspGoToDefinitionDisabled
import com.intellij.platform.lsp.api.customization.LspRenameCustomizer
import com.intellij.platform.lsp.api.customization.LspRenameDisabled
import com.intellij.platform.lsp.api.customization.LspSemanticTokensCustomizer
import com.intellij.platform.lsp.api.customization.LspSemanticTokensSupport
import com.intellij.platform.lsp.api.lsWidget.LspClientWidgetItem
import com.intellij.psi.PsiFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale

/**
 * Integrates Apple's `sourcekit-lsp` with Android Studio's built-in LSP platform
 * for Swift, Objective-C, Objective-C++, C, and C++ files inside imported workspaces
 * or discovered SwiftPM/Xcode roots.
 */
class SourceKitLspServerSupportProvider : LspIntegrationProvider {
    override fun fileOpened(
        project: Project,
        file: VirtualFile,
        clientStarter: LspIntegrationProvider.LspClientStarter
    ) {
        if (!isSupportedExtension(file)) return
        val service = AppleWorkspaceService.getInstance(project)
        val owner = service.findOwner(file)

        val snapshot: AppleWorkspaceModel.WorkspaceSnapshot
        val compileDb: CompileCommandsGenerator.Result
        if (owner != null) {
            snapshot = owner.snapshot
            compileDb = owner.compileDb
        } else {
            val entry = findEnclosingManifest(file) ?: return
            try {
                val base = project.basePath?.let { Path.of(it) }
                snapshot = AppleWorkspaceModel.read(entry, base)
                compileDb = CompileCommandsGenerator.prepare(base, snapshot)
            } catch (_: IOException) {
                return
            }
        }

        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        if (lspPath == null) {
            service.notifyMissingToolOnce(
                "Xcode `sourcekit-lsp` was not found via `xcrun --find sourcekit-lsp`. " +
                    "Install Xcode or select an active toolchain with `xcode-select`."
            )
            return
        }

        val roots = resolveRoots(snapshot)
        if (roots.isEmpty()) return

        clientStarter.ensureClientStarted(SourceKitLspDescriptor(project, snapshot, compileDb, lspPath, roots))
    }

    override fun createWidgetItem(lspClient: LspClient, currentFile: VirtualFile?): LspClientWidgetItem =
        LspClientWidgetItem(lspClient, currentFile, SwiftFileType.icon, null)

    private class SourceKitLspDescriptor(
        project: Project,
        private val snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        private val compileDb: CompileCommandsGenerator.Result,
        private val lspPath: String,
        roots: Array<VirtualFile>
    ) : LspClientDescriptor(project, "sourcekit-lsp (${snapshot.displayName})", *roots) {

        override fun isSupportedFile(file: VirtualFile): Boolean {
            if (!isSupportedExtension(file)) return false
            val owner = AppleWorkspaceService.getInstance(project).findOwner(file)
            if (owner != null) {
                return owner.snapshot.entry == snapshot.entry
            }
            return try {
                val path = file.toNioPath()
                snapshot.ownsFile(path) ||
                    snapshot.externalSourceDepth(path) >= 0 ||
                    snapshot.containsTargetSourceFile(path)
            } catch (_: UnsupportedOperationException) {
                false
            }
        }

        override fun findLocalFileByPath(path: String): VirtualFile? {
            val fs = LocalFileSystem.getInstance()
            val vf = fs.findFileByPath(path) ?: return fs.refreshAndFindFileByPath(path)
            if (path.endsWith(".swiftinterface") || vf.length == 0L) {
                try {
                    val nio = Path.of(path)
                    if (Files.isRegularFile(nio) && Files.size(nio) != vf.length) {
                        val async = ApplicationManager.getApplication().isReadAccessAllowed
                        vf.refresh(async, false)
                    }
                } catch (_: IOException) {
                } catch (_: InvalidPathException) {
                }
            }
            return vf
        }

        override fun createCommandLine(): GeneralCommandLine {
            val cmd = GeneralCommandLine(lspPath)
            cmd.withWorkDirectory(snapshot.workspaceRoot.toFile())
            // `--bypass-workspace-trust` was introduced in Xcode 27's sourcekit-lsp; omit it on Xcode 26 and earlier.
            if (CompileCommandsGenerator.supportsSourceKitBypassWorkspaceTrust(lspPath)) {
                cmd.addParameter("--bypass-workspace-trust")
            }
            if (compileDb.mode == CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB &&
                compileDb.relativeSearchPath != null
            ) {
                cmd.addParameter("--default-workspace-type")
                cmd.addParameter("compilationDatabase")
                cmd.addParameter("--compilation-db-search-path")
                cmd.addParameter(compileDb.relativeSearchPath)
            } else if (compileDb.mode == CompileCommandsGenerator.Mode.SWIFT_PM &&
                snapshot.preferredSdkPlatform() == "iphonesimulator"
            ) {
                val sdk = CompileCommandsGenerator.findSdkPath("iphonesimulator")
                if (sdk != null) {
                    val arch = if (System.getProperty("os.arch", "").contains("aarch64")) "arm64" else "x86_64"
                    val triple = CompileCommandsGenerator.targetTriple(
                        arch,
                        "iphonesimulator",
                        snapshot.preferredDeploymentTarget("iphonesimulator")
                    )
                    cmd.addParameters(
                        "-Xswiftc", "-sdk", "-Xswiftc", sdk,
                        "-Xswiftc", "-target", "-Xswiftc", triple,
                        "-Xcc", "-isysroot", "-Xcc", sdk,
                        "-Xcc", "-target", "-Xcc", triple
                    )
                }
            }
            return cmd
        }

        override fun getLanguageId(file: VirtualFile): String {
            val ext = file.extension ?: return "plaintext"
            return when (ext.lowercase(Locale.ROOT)) {
                "swift", "swiftinterface" -> "swift"
                "m" -> "objective-c"
                "mm" -> "objective-cpp"
                "h" -> "objective-c"
                "c" -> "c"
                "cpp", "cc", "cxx", "hpp", "hh", "hxx" -> "cpp"
                else -> super.getLanguageId(file)
            }
        }

        override val lspCustomization: LspCustomization
            get() {
                val diagnostics = AppleWorkspaceService.getInstance(project).isDiagnosticsEnabled
                return object : LspCustomization() {
                    override val goToDefinitionCustomizer: LspGoToDefinitionCustomizer
                        get() = LspGoToDefinitionDisabled

                    override val semanticTokensCustomizer: LspSemanticTokensCustomizer
                        get() = SwiftSemanticTokensSupport()

                    override val diagnosticsCustomizer: LspDiagnosticsCustomizer
                        get() = if (diagnostics) LspDiagnosticsSupport() else LspDiagnosticsDisabled

                    override val formattingCustomizer: LspFormattingCustomizer
                        get() = LspFormattingDisabled

                    override val renameCustomizer: LspRenameCustomizer
                        get() = LspRenameDisabled
                }
            }
    }

    private class SwiftSemanticTokensSupport : LspSemanticTokensSupport() {
        override fun shouldAskServerForSemanticTokens(psiFile: PsiFile): Boolean {
            val vf = psiFile.virtualFile
            return vf != null && isSupportedExtension(vf)
        }

        override val tokenTypes: List<String>
            get() = SEMANTIC_TOKEN_TYPES

        override val tokenModifiers: List<String>
            get() = SEMANTIC_TOKEN_MODIFIERS

        override fun getTextAttributesKey(tokenType: String, modifiers: List<String>): TextAttributesKey? =
            when (tokenType) {
                "keyword", "modifier" -> SwiftColors.KEYWORD
                "decorator" -> SwiftColors.ATTRIBUTE
                "string" -> SwiftColors.STRING
                "number" -> SwiftColors.NUMBER
                "comment" -> if ("documentation" in modifiers) SwiftColors.DOC_COMMENT else SwiftColors.LINE_COMMENT
                "type", "class", "struct", "enum", "interface", "typeParameter", "namespace" -> SwiftColors.TYPE
                "function", "method" ->
                    if ("declaration" in modifiers || "definition" in modifiers) SwiftColors.FUNCTION else SwiftColors.CALL
                "property", "variable", "parameter", "enumMember" -> SwiftColors.PROPERTY
                "macro" -> SwiftColors.ATTRIBUTE
                else -> null
            }
    }

    companion object {
        private val SEMANTIC_TOKEN_TYPES = listOf(
            "namespace", "type", "class", "enum", "interface", "struct",
            "typeParameter", "parameter", "variable", "property", "enumMember",
            "event", "function", "method", "macro", "keyword", "modifier",
            "comment", "string", "number", "regexp", "operator", "decorator"
        )

        private val SEMANTIC_TOKEN_MODIFIERS = listOf(
            "declaration", "definition", "readonly", "static",
            "deprecated", "abstract", "async", "modification", "documentation", "defaultLibrary"
        )

        internal fun isSupportedExtension(file: VirtualFile): Boolean {
            if (file.isDirectory || !file.isInLocalFileSystem) return false
            val ext = file.extension
            return AppleWorkspaceModel.isSwiftExtension(ext) ||
                "swiftinterface".equals(ext, ignoreCase = true) ||
                AppleWorkspaceModel.isCLikeExtension(ext)
        }

        internal fun lspWorkspaceRoots(snapshot: AppleWorkspaceModel.WorkspaceSnapshot?): List<Path> =
            if (snapshot == null) emptyList() else listOf(snapshot.workspaceRoot)

        private fun resolveRoots(snapshot: AppleWorkspaceModel.WorkspaceSnapshot): Array<VirtualFile> {
            val fs = LocalFileSystem.getInstance()
            val roots = LinkedHashSet<VirtualFile>()
            for (root in lspWorkspaceRoots(snapshot)) {
                addIfValid(fs, root, roots)
            }
            return roots.toTypedArray()
        }

        private fun addIfValid(fs: LocalFileSystem, path: Path?, out: MutableSet<VirtualFile>) {
            if (path == null) return
            val vf = fs.findFileByNioFile(path)
            if (vf != null && vf.isDirectory && vf.isValid) out.add(vf)
        }

        private fun findEnclosingManifest(file: VirtualFile): Path? {
            if (!file.isInLocalFileSystem) return null
            try {
                var dir: Path? = file.toNioPath().toAbsolutePath().normalize().parent
                var depth = 0
                while (dir != null && depth < 8) {
                    val pkg = dir.resolve("Package.swift")
                    if (Files.isRegularFile(pkg)) return pkg
                    try {
                        Files.list(dir).use { children ->
                            val xc = children.filter { p ->
                                val n = p.fileName.toString()
                                n.endsWith(".xcworkspace") || n.endsWith(".xcodeproj")
                            }.findFirst().orElse(null)
                            if (xc != null) return xc
                        }
                    } catch (_: IOException) {
                    }
                    depth++
                    dir = dir.parent
                }
            } catch (_: UnsupportedOperationException) {
            }
            return null
        }
    }
}
