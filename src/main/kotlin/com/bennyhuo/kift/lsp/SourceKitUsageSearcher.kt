package com.bennyhuo.kift.lsp

import com.intellij.find.usages.api.PsiUsage
import com.intellij.find.usages.api.SearchTarget
import com.intellij.find.usages.api.Usage
import com.intellij.find.usages.api.UsageHandler
import com.intellij.find.usages.api.UsageSearchParameters
import com.intellij.find.usages.api.UsageSearcher
import com.intellij.find.usages.symbol.SearchTargetSymbol
import com.intellij.model.Pointer
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.SearchScope
import com.intellij.util.AbstractQuery
import com.intellij.util.Processor
import com.intellij.util.Query
import java.util.Objects

/**
 * Search target for a Swift / Objective-C declaration resolved via `sourcekit-lsp`.
 * Enables Cmd+Click / Cmd+B on declarations to invoke IntelliJ's native Show Usages flow
 * instead of failing with "Cannot find declaration to go to".
 */
@Suppress("UnstableApiUsage")
internal class SourceKitSearchTarget(
    val project: Project,
    val file: VirtualFile,
    val symbolName: String,
    val declarationOffset: Int,
    private val locationText: String
) : SearchTarget {

    override fun createPointer(): Pointer<out SearchTarget> = Pointer {
        if (file.isValid && !project.isDisposed) this else null
    }

    override val maximalSearchScope: SearchScope
        get() = GlobalSearchScope.everythingScope(project)

    override fun presentation(): TargetPresentation {
        val icon = file.fileType.icon
        return TargetPresentation.builder(symbolName)
            .icon(icon)
            .locationText(locationText, icon)
            .presentation()
    }

    override val usageHandler: UsageHandler = UsageHandler.createEmptyUsageHandler(symbolName)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceKitSearchTarget) return false
        return declarationOffset == other.declarationOffset &&
            symbolName == other.symbolName &&
            file == other.file
    }

    override fun hashCode(): Int = Objects.hash(file, declarationOffset, symbolName)
}

/**
 * Non-navigatable symbol returned when `sourcekit-lsp` resolves `textDocument/definition`
 * back to the declaration under the caret itself. Because it implements [SearchTargetSymbol]
 * without implementing `NavigatableSymbol`, IntelliJ's Go to Declaration or Usages action
 * underlines the declaration on Cmd+Hover and triggers Show Usages on Cmd+Click / Cmd+B.
 */
@Suppress("UnstableApiUsage")
internal class SourceKitDeclarationSymbol(
    private val project: Project,
    private val file: VirtualFile,
    private val symbolName: String,
    private val declarationOffset: Int,
    private val summary: String,
    private val locationText: String
) : SearchTargetSymbol, DocumentationTarget {

    override val searchTarget: SearchTarget =
        SourceKitSearchTarget(project, file, symbolName, declarationOffset, locationText)

    override fun createPointer(): Pointer<SourceKitDeclarationSymbol> = Pointer {
        if (file.isValid && !project.isDisposed) this else null
    }

    override fun computePresentation(): TargetPresentation = searchTarget.presentation()

    override fun computeDocumentationHint(): String = "$summary ($locationText)"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceKitDeclarationSymbol) return false
        return declarationOffset == other.declarationOffset &&
            symbolName == other.symbolName &&
            file == other.file
    }

    override fun hashCode(): Int = Objects.hash(file, declarationOffset, symbolName)
}

/**
 * Executes `sourcekit-lsp` `textDocument/references` searches for [SourceKitSearchTarget].
 */
@Suppress("UnstableApiUsage")
class SourceKitUsageSearcher : UsageSearcher {
    override fun collectSearchRequest(parameters: UsageSearchParameters): Query<out Usage>? {
        val target = parameters.target as? SourceKitSearchTarget ?: return null
        val scope = parameters.searchScope
        return object : AbstractQuery<Usage>() {
            override fun processResults(consumer: Processor<in Usage>): Boolean {
                val project = target.project
                if (project.isDisposed || !target.file.isValid) return true

                val text = ReadAction.computeBlocking<CharSequence?, RuntimeException> {
                    if (project.isDisposed || !target.file.isValid) return@computeBlocking null
                    val cached = FileDocumentManager.getInstance().getCachedDocument(target.file)
                    if (cached != null) return@computeBlocking cached.charsSequence
                    PsiManager.getInstance(project).findFile(target.file)?.viewProvider?.contents
                } ?: return true

                val locations = SourceKitLspNavigation.queryReferences(
                    project = project,
                    file = target.file,
                    text = text,
                    offset = target.declarationOffset,
                    includeDeclaration = false
                )
                if (locations.isEmpty()) return true

                val usages = ReadAction.computeBlocking<List<Usage>, RuntimeException> {
                    if (project.isDisposed) return@computeBlocking emptyList()
                    val psiManager = PsiManager.getInstance(project)
                    val collected = ArrayList<Usage>(locations.size)
                    for (loc in locations) {
                        val vf = loc.targetFile
                        if (vf == null || !vf.isValid || !scope.contains(vf)) continue
                        val psiFile = psiManager.findFile(vf) ?: continue
                        val range = SourceKitLspNavigation.resolveUsageRange(
                            psiFile.viewProvider.contents,
                            loc.targetRange,
                            loc.zeroBasedLine,
                            loc.zeroBasedCol
                        )
                        collected.add(PsiUsage.textUsage(psiFile, range))
                    }
                    collected
                }
                for (usage in usages) {
                    if (!consumer.process(usage)) return false
                }
                return true
            }
        }
    }
}
