package com.bennyhuo.kift.lsp

import com.bennyhuo.kift.bridge.CinteropReverseNavigation
import com.bennyhuo.kift.bridge.KmpBridgeNavigation
import com.intellij.codeInsight.CodeInsightActionHandler
import com.intellij.codeInsight.navigation.GotoTargetHandler
import com.intellij.codeInsight.navigation.actions.GotoImplementationAction
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager

/**
 * Overrides `GotoImplementation` (`Cmd+Option+B`) for Swift and Objective-C
 * files handled by `sourcekit-lsp`, delegating all other languages to the platform handler.
 */
class SourceKitGotoImplementationAction : GotoImplementationAction() {

    override fun getHandler(): CodeInsightActionHandler {
        val defaultHandler = super.getHandler()
        return object : CodeInsightActionHandler {
            override fun startInWriteAction(): Boolean = false

            override fun invoke(project: Project, editor: Editor, psiFile: PsiFile) {
                val vf = psiFile.virtualFile
                if (vf != null && (SourceKitLspNavigation.findRunningClient(project, vf) != null ||
                        CinteropReverseNavigation.isHeaderFile(vf))
                ) {
                    SourceKitGotoImplementationHandler().invoke(project, editor, psiFile)
                    return
                }
                defaultHandler.invoke(project, editor, psiFile)
            }
        }
    }

    private class SourceKitGotoImplementationHandler : GotoTargetHandler() {
        private var lastSymbolName = "symbol"

        override fun getFeatureUsedKey(): String = "navigation.goto.implementation"

        override fun getNotFoundMessage(project: Project, editor: Editor, file: PsiFile): String =
            "No implementations found"

        override fun getChooserTitle(
            sourceElement: PsiElement,
            name: String?,
            length: Int,
            finished: Boolean
        ): String = "Choose Implementation of $lastSymbolName ($length found)"

        override fun getSourceAndTargetElements(editor: Editor, file: PsiFile): GotoData {
            val project = file.project
            val vf = file.virtualFile
            val text = editor.document.charsSequence
            val offset = editor.caretModel.offset
            val wordRange = SourceKitLspNavigation.identifierRangeAt(text, offset, true)
            val sourceElement = findSourceElement(file, wordRange, offset)

            if (vf == null || wordRange == null) {
                return GotoData(sourceElement, PsiElement.EMPTY_ARRAY, emptyList())
            }

            val symbolName = text.subSequence(wordRange.startOffset, wordRange.endOffset).toString()
            if (SourceKitLspNavigation.isNonNavigableKeyword(symbolName)) {
                return GotoData(sourceElement, PsiElement.EMPTY_ARRAY, emptyList())
            }
            lastSymbolName = symbolName

            val queryOffset = wordRange.startOffset
            val targets = ProgressManager.getInstance().runProcessWithProgressSynchronously<Array<PsiElement>, RuntimeException>(
                {
                    val impls = SourceKitLspNavigation.queryImplementations(project, vf, text, queryOffset)
                    ReadAction.computeBlocking<Array<PsiElement>, RuntimeException> {
                        val merged = LinkedHashSet<PsiElement>()
                        val seenKeys = HashSet<String>()
                        for (el in toSourceTargets(project, impls)) {
                            val key = "${el.containingFile?.virtualFile?.path}:${el.textOffset}"
                            if (seenKeys.add(key)) merged.add(el)
                        }
                        if (CinteropReverseNavigation.isHeaderFile(vf)) {
                            CinteropReverseNavigation.resolveObjCImplementationsToKotlin(file, queryOffset)
                                ?.forEach { el ->
                                    val key = "${el.containingFile?.virtualFile?.path}:${el.textOffset}"
                                    if (seenKeys.add(key)) merged.add(el)
                                }
                        }
                        if (merged.isEmpty()) PsiElement.EMPTY_ARRAY else merged.toTypedArray()
                    }
                },
                "Searching for Implementations",
                true,
                project
            )

            return GotoData(
                sourceElement,
                targets ?: PsiElement.EMPTY_ARRAY,
                emptyList()
            )
        }

        private fun toSourceTargets(
            project: Project,
            impls: List<SourceKitLspNavigation.LspTargetLocation>
        ): Array<PsiElement> {
            val psiManager = PsiManager.getInstance(project)
            val results = ArrayList<PsiElement>(impls.size)
            for (loc in impls) {
                val targetVf = loc.targetFile
                if (targetVf == null || !targetVf.isValid) continue
                val targetPsi = psiManager.findFile(targetVf) ?: continue
                val targetOffset = SourceKitLspNavigation.resolveTargetOffset(
                    targetVf, loc.zeroBasedLine, loc.zeroBasedCol
                )
                val summary = SourceKitLspNavigation.extractDeclarationSummary(
                    targetVf, loc.zeroBasedLine, targetVf.name
                )
                results.add(KmpBridgeNavigation.SourceTarget(targetPsi, summary, targetOffset))
            }
            return if (results.isEmpty()) PsiElement.EMPTY_ARRAY else results.toTypedArray()
        }

        private fun findSourceElement(
            file: PsiFile,
            wordRange: TextRange?,
            caretOffset: Int
        ): PsiElement {
            val len = file.textLength
            if (len <= 0) return file
            val probe = wordRange?.startOffset ?: caretOffset
            val clamped = probe.coerceIn(0, len - 1)
            return file.findElementAt(clamped) ?: file
        }
    }
}
