package com.bennyhuo.kift.lsp

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.intellij.ide.highlighter.custom.CustomFileHighlighter
import com.intellij.ide.highlighter.custom.SyntaxTable
import com.intellij.lang.Language
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.fileTypes.SingleLazyInstanceSyntaxHighlighterFactory
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.fileTypes.impl.FileTypeOverrider
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileWithAssignedFileType
import javax.swing.Icon

private val SWIFT_LANGUAGE = object : Language("KiftSwift") {
    override fun getDisplayName(): String = "Swift"
}

/**
 * Fallback Swift file type and basic lexical highlighter used only when the host IDE
 * has not already associated `.swift` with TextMate or another plugin.
 */
object SwiftFileType : LanguageFileType(SWIFT_LANGUAGE) {
    private val ICON: Icon = IconLoader.getIcon("/icons/swift.svg", SwiftFileType::class.java)

    private val SYNTAX = SyntaxTable().apply {
        setLineComment("//")
        setStartComment("/*")
        setEndComment("*/")
        setHasStringEscapes(true)
        setHasBraces(true)
        setHasBrackets(true)
        setHasParens(true)
        setHexPrefix("0x")
        val keywords = (
            "actor any as associatedtype async await borrowing break case catch class consuming convenience continue deinit defer " +
                "distributed do dynamic each else enum extension fallthrough false fileprivate final for func get guard if import " +
                "in indirect infix init inout internal is isolated lazy let macro mutating nil nonisolated nonmutating open " +
                "operator optional override package postfix precedencegroup prefix private protocol public repeat required " +
                "rethrows return self Self sending set some static struct subscript super switch throw throws true " +
                "try typealias unowned var weak where while willSet didSet"
            ).split(" ")
        for (kw in keywords) {
            addKeyword1(kw)
        }
    }

    override fun getName(): String = "Kift Swift"

    override fun getDescription(): String = "Swift source (Kift)"

    override fun getDefaultExtension(): String = "swift"

    override fun getIcon(): Icon = ICON

    fun supportsFallbackExtension(extension: String?): Boolean =
        AppleWorkspaceModel.isSwiftExtension(extension) ||
            AppleWorkspaceModel.isSwiftInterfaceExtension(extension)

    class BasicHighlighter : SingleLazyInstanceSyntaxHighlighterFactory() {
        override fun createHighlighter(): SyntaxHighlighter = CustomFileHighlighter(SYNTAX)
    }

    class Fallback : FileTypeOverrider {
        override fun getOverriddenFileType(file: VirtualFile): FileType? {
            if (file.isDirectory || !supportsFallbackExtension(file.extension)) return null
            if (file is VirtualFileWithAssignedFileType && file.assignedFileType != null) {
                return null
            }
            val association = FileTypeRegistry.getInstance().getFileTypeByFileName(file.nameSequence)
            if (association !== UnknownFileType.INSTANCE) return null
            return INSTANCE
        }
    }

    // Explicit alias retained alongside Kotlin's `object` singleton `INSTANCE` field referenced by `plugin.xml`.
    private val INSTANCE: SwiftFileType get() = this
}
