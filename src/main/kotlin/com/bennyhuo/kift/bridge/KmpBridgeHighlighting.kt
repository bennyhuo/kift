package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.lsp.SwiftColors
import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile

/**
 * Lightweight annotator that highlights resolved KMP bridge calls in Swift files.
 */
class KmpBridgeHighlighting : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        val file = element as? PsiFile ?: return
        val vf = file.virtualFile ?: return
        if (!AppleWorkspaceModel.isSwiftExtension(vf.extension)) return
        val project = file.project
        if (DumbService.isDumb(project)) return

        val prefixes = AppleWorkspaceService.getInstance(project).kmpFrameworkNames()
        val calls = SourceScanner.extractSwiftBridgeCalls(file.viewProvider.contents)
        for (call in calls) {
            if (KmpBridgeNavigation.kotlinBridgeTargets(
                    project,
                    call.kind,
                    call.owner,
                    call.member,
                    call.labels,
                    prefixes
                ) == null
            ) {
                continue
            }
            holder.newSilentAnnotation(HighlightSeverity.TEXT_ATTRIBUTES)
                .range(TextRange.from(call.ownerOffset, call.owner.length))
                .textAttributes(SwiftColors.KOTLIN_TYPE)
                .create()
            holder.newSilentAnnotation(HighlightSeverity.TEXT_ATTRIBUTES)
                .range(TextRange.from(call.memberOffset, call.member.length))
                .textAttributes(SwiftColors.KOTLIN_FUNCTION)
                .create()
        }
    }
}
