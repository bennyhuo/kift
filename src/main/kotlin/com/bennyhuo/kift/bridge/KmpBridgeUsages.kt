package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.openapi.application.QueryExecutorBase
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty

/**
 * Finds Swift bridge call sites for exported Kotlin top-level, object, and companion declarations.
 */
class KmpBridgeUsages : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {
    override fun processQuery(
        parameters: ReferencesSearch.SearchParameters,
        consumer: Processor<in PsiReference>
    ) {
        val decl = parameters.elementToSearch as? KtNamedDeclaration ?: return
        if (decl !is KtNamedFunction && decl !is KtProperty) return
        for (ref in find(decl, parameters.effectiveSearchScope)) {
            if (!consumer.process(ref)) return
        }
    }

    class SwiftBridgeReference(
        file: PsiFile,
        range: TextRange,
        private val target: KtNamedDeclaration
    ) : PsiReferenceBase<PsiFile>(file, range, true) {
        override fun resolve(): PsiElement? = if (target.isValid) target else null

        override fun handleElementRename(newElementName: String): PsiElement =
            // Do not crash Kotlin Rename refactorings when a Swift bridge usage is present.
            element

        override fun bindToElement(element: PsiElement): PsiElement = getElement()
    }

    companion object {
        fun find(declaration: KtNamedDeclaration, scope: SearchScope): List<SwiftBridgeReference> {
            val project = declaration.project
            if (!KmpBridgeNavigation.isExported(declaration) || DumbService.isDumb(project)) {
                return emptyList()
            }
            val kotlin = declaration.containingKtFile
            if (kotlin.isCompiled) return emptyList()

            val kind: SourceScanner.BridgeKind
            val kotlinOwner: String
            if ((declaration is KtNamedFunction && declaration.isTopLevel) ||
                (declaration is KtProperty && declaration.isTopLevel)
            ) {
                kind = SourceScanner.BridgeKind.FILE_FACADE
                kotlinOwner = KmpNameMapper.facadeName(kotlin.name)
            } else {
                val obj = KmpBridgeNavigation.memberObject(declaration) ?: return emptyList()
                if (obj.isCompanion()) {
                    val parentClass = PsiTreeUtil.getParentOfType(obj, KtClassOrObject::class.java)
                    val parentName = parentClass?.name ?: return emptyList()
                    kind = SourceScanner.BridgeKind.COMPANION
                    kotlinOwner = parentName
                } else {
                    val objName = obj.name ?: return emptyList()
                    kind = SourceScanner.BridgeKind.SHARED_OBJECT
                    kotlinOwner = objName
                }
            }

            val memberNames = LinkedHashSet<String>()
            declaration.name?.let { memberNames.add(it) }
            memberNames.addAll(KmpBridgeIndex.extractObjCNames(declaration))

            val prefixes = AppleWorkspaceService.getInstance(project).kmpFrameworkNames()
            val ownerCandidates = LinkedHashSet<String>()
            ownerCandidates.add(kotlinOwner)
            for (prefix in prefixes) {
                if (prefix.isNotEmpty()) ownerCandidates.add("$prefix$kotlinOwner")
            }

            val results = ArrayList<SwiftBridgeReference>()
            val seenOffsets = HashSet<String>()
            for (owner in ownerCandidates) {
                for (member in memberNames) {
                    for (hit in KmpBridgeIndex.hits(project, KmpBridgeIndex.swiftUsageKey(kind, owner, member))) {
                        ProgressManager.checkCanceled()
                        val swift = hit.file
                        if (!scope.contains(swift.virtualFile)) continue
                        for (call in SourceScanner.extractSwiftBridgeCalls(swift.viewProvider.contents)) {
                            if (call.kind != kind || call.owner != owner || call.member != member) continue
                            if (call.memberOffset !in hit.offsets) continue
                            val range = TextRange.from(call.memberOffset, member.length)
                            if (scope is LocalSearchScope && scope.scope.none { el ->
                                    swift == el.containingFile && el.textRange.contains(range)
                                }
                            ) {
                                continue
                            }
                            val targets = KmpBridgeNavigation.kotlinBridgeTargets(
                                project,
                                kind,
                                owner,
                                member,
                                call.labels,
                                prefixes
                            )
                            if (targets != null && targets.any { t ->
                                    declaration.manager.areElementsEquivalent(declaration, t)
                                }
                            ) {
                                val dedupKey = "${swift.virtualFile.path}:${call.memberOffset}"
                                if (seenOffsets.add(dedupKey)) {
                                    results.add(SwiftBridgeReference(swift, range, declaration))
                                }
                            }
                        }
                    }
                }
            }

            results.sortWith(
                compareBy<SwiftBridgeReference> { it.element.virtualFile.path }
                    .thenBy { it.rangeInElement.startOffset }
            )
            return results
        }
    }
}
