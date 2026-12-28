package com.bennyhuo.kift.debug

import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpointTypeBase
import com.intellij.xdebugger.evaluation.EvaluationMode
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import java.util.Locale

/**
 * Minimal plain-text [XDebuggerEditorsProvider] used by [AppleLineBreakpointType] and
 * [LldbDapDebugProcess] for LLDB expression evaluation and breakpoint conditions.
 */
object LldbDapEditorsProvider : XDebuggerEditorsProvider() {
    override fun getFileType(): FileType = PlainTextFileType.INSTANCE

    override fun createDocument(
        project: Project,
        expression: XExpression,
        sourcePosition: XSourcePosition?,
        mode: EvaluationMode
    ): Document = EditorFactory.getInstance().createDocument(expression.expression)
}

/**
 * Line breakpoint type covering Swift, Objective-C, Objective-C++, and C/C++ sources when no other
 * installed debugger plugin already claims the file line.
 */
class AppleLineBreakpointType : XLineBreakpointTypeBase(
    "kift-apple-line",
    "Apple (Swift/ObjC/C) Line Breakpoints",
    LldbDapEditorsProvider
) {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean {
        if (line < 0) return false
        val ext = file.extension?.lowercase(Locale.ROOT) ?: return false
        if (ext !in SUPPORTED_EXTENSIONS) return false

        // Guard against recursive calls while probing sibling breakpoint types.
        if (inCanPutAtCheck.get()) return false
        inCanPutAtCheck.set(true)
        return try {
            val claimedByOther = XBreakpointType.EXTENSION_POINT_NAME.extensionList.any { other ->
                other !== this &&
                    other.javaClass != javaClass &&
                    other is XLineBreakpointType<*> &&
                    safeCanPutAt(other, file, line, project)
            }
            !claimedByOther
        } finally {
            inCanPutAtCheck.set(false)
        }
    }

    private fun safeCanPutAt(
        other: XLineBreakpointType<*>,
        file: VirtualFile,
        line: Int,
        project: Project
    ): Boolean = try {
        other.canPutAt(file, line, project)
    } catch (_: Throwable) {
        false
    }

    companion object {
        internal val SUPPORTED_EXTENSIONS = setOf(
            "swift", "m", "mm", "c", "cc", "cpp", "cxx", "h", "hpp", "hh"
        )

        private val inCanPutAtCheck = ThreadLocal.withInitial { false }
    }
}
