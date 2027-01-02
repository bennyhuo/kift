package com.bennyhuo.kift.lsp

import com.bennyhuo.kift.bridge.CinteropReverseNavigation
import com.bennyhuo.kift.bridge.KmpBridgeNavigation
import com.bennyhuo.kift.bridge.SourceScanner
import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.intellij.injected.editor.VirtualFileWindow
import com.intellij.model.Pointer
import com.intellij.model.Symbol
import com.intellij.model.psi.ImplicitReferenceProvider
import com.intellij.model.psi.PsiSymbolReference
import com.intellij.navigation.NavigatableSymbol
import com.intellij.navigation.NavigationItem
import com.intellij.navigation.SymbolNavigationService
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.navigation.NavigationRequest
import com.intellij.platform.backend.navigation.NavigationTarget
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import org.eclipse.lsp4j.Position
import java.util.Objects

/**
 * Provides implicit references for Swift, Objective-C, and `.swiftinterface` symbols so that
 * Cmd-hover underlines symbols with a hand cursor and Cmd-click / Cmd-B resolves through the
 * shared `sourcekit-lsp` definition cache (with KMP framework-to-Kotlin bridge redirection).
 */
@Suppress("UnstableApiUsage")
class SourceKitLspImplicitReferenceProvider : ImplicitReferenceProvider {
    override fun getImplicitReference(element: PsiElement, offset: Int): PsiSymbolReference? {
        val psiFile = element as? PsiFile ?: return null
        val project = psiFile.project
        if (project.isDefault) return null

        val vf = psiFile.virtualFile
        if (vf == null || vf is VirtualFileWindow || !vf.isValid || !vf.isInLocalFileSystem) {
            return null
        }
        if (!SourceKitLspNavigation.isSupportedFile(vf)) return null

        val text = psiFile.viewProvider.contents
        val wordRange = SourceKitLspNavigation.identifierRangeAt(text, offset, false) ?: return null

        val word = text.subSequence(wordRange.startOffset, wordRange.endOffset).toString()
        if (SourceKitLspNavigation.isNonNavigableKeyword(word)) return null

        val notDumb = !DumbService.isDumb(project)
        val doc = FileDocumentManager.getInstance().getCachedDocument(vf)

        // 1. Direct navigation from inside a Kotlin/Native umbrella header (`*.framework/Headers/*.h`).
        if (notDumb && !AppleWorkspaceModel.isSwiftExtension(vf.extension)) {
            val headerTargets = KmpBridgeNavigation.resolveInsideKmpHeader(psiFile, offset)
            if (!headerTargets.isNullOrEmpty()) {
                val symbols = wrapPsiElements(project, headerTargets)
                if (symbols.isNotEmpty()) {
                    return SourceKitSymbolReference(psiFile, wordRange, symbols)
                }
            }
        }

        // 2. Consult `sourcekit-lsp` (cached across hover + click).
        val lspLocations = SourceKitLspNavigation.queryDefinitions(project, vf, text, offset)
        if (lspLocations.isNotEmpty()) {
            if (notDumb) {
                val swiftContext = if (AppleWorkspaceModel.isSwiftExtension(vf.extension)) {
                    SourceScanner.extractSwiftContextAt(text, offset)
                } else {
                    null
                }
                val kotlinTargets = KmpBridgeNavigation.redirectLspLocationsToKotlin(
                    project = project,
                    lspLocations = lspLocations,
                    sourceWord = word,
                    swiftContext = swiftContext
                )
                if (!kotlinTargets.isNullOrEmpty()) {
                    val symbols = wrapPsiElements(project, kotlinTargets)
                    if (symbols.isNotEmpty()) {
                        return SourceKitSymbolReference(psiFile, wordRange, symbols)
                    }
                }
            }

            val preferredLocations = SourceKitLspNavigation.preferRealSourceLocations(lspLocations)
            val highlightRange = resolveHighlightRange(doc, preferredLocations, offset, wordRange)
            val isSelf = preferredLocations.isNotEmpty() &&
                preferredLocations.all { SourceKitLspNavigation.isSelfLocation(vf, doc, highlightRange, it) }
            val reverseKotlinSymbols = if (notDumb && CinteropReverseNavigation.isHeaderFile(vf)) {
                CinteropReverseNavigation.resolveObjCDeclarationToKotlin(psiFile, offset)
                    ?.let { wrapPsiElements(project, it) }
                    .orEmpty()
            } else {
                emptyList()
            }
            if (isSelf) {
                return if (reverseKotlinSymbols.isNotEmpty()) {
                    SourceKitSymbolReference(psiFile, wordRange, reverseKotlinSymbols)
                } else {
                    val declLine = preferredLocations.first().zeroBasedLine
                    val summary = SourceKitLspNavigation.extractDeclarationSummary(vf, declLine, word)
                    val locationText = SourceKitLspNavigation.relativeLocationString(project, vf, declLine)
                    val declSymbol = SourceKitDeclarationSymbol(
                        project = project,
                        file = vf,
                        symbolName = word,
                        declarationOffset = highlightRange.startOffset,
                        summary = summary,
                        locationText = locationText
                    )
                    SourceKitSymbolReference(psiFile, highlightRange, listOf(declSymbol))
                }
            }

            val symbols = ArrayList<Symbol>(preferredLocations.size + reverseKotlinSymbols.size)
            val seen = LinkedHashSet<Symbol>()
            for (loc in preferredLocations) {
                val targetFile = loc.targetFile
                if (targetFile == null || !targetFile.isValid) continue
                val fallback = targetFile.name
                val summary = SourceKitLspNavigation.extractDeclarationSummary(targetFile, loc.zeroBasedLine, fallback)
                val locationText = SourceKitLspNavigation.relativeLocationString(project, targetFile, loc.zeroBasedLine)
                val symbol = SourceKitNavigatableSymbol(
                    project, targetFile, loc.zeroBasedLine, loc.zeroBasedCol, -1, summary, locationText
                )
                if (seen.add(symbol)) {
                    symbols.add(symbol)
                }
            }
            for (kotlinSymbol in reverseKotlinSymbols) {
                if (seen.add(kotlinSymbol)) {
                    symbols.add(kotlinSymbol)
                }
            }
            if (symbols.isNotEmpty()) {
                return SourceKitSymbolReference(psiFile, highlightRange, symbols)
            }
        }

        // 3. Fallback when `sourcekit-lsp` is unavailable or returned no definition.
        if (notDumb && AppleWorkspaceModel.isSwiftExtension(vf.extension)) {
            val bridgeTargets = KmpBridgeNavigation.resolveUnbuiltSwiftBridge(psiFile, offset)
            if (!bridgeTargets.isNullOrEmpty()) {
                val symbols = wrapPsiElements(project, bridgeTargets)
                if (symbols.isNotEmpty()) {
                    return SourceKitSymbolReference(psiFile, wordRange, symbols)
                }
            }
        } else if (notDumb && CinteropReverseNavigation.isHeaderFile(vf)) {
            val reverseTargets = CinteropReverseNavigation.resolveObjCDeclarationToKotlin(psiFile, offset)
            if (!reverseTargets.isNullOrEmpty()) {
                val symbols = wrapPsiElements(project, reverseTargets)
                if (symbols.isNotEmpty()) {
                    return SourceKitSymbolReference(psiFile, wordRange, symbols)
                }
            }
        }

        return null
    }

    private fun resolveHighlightRange(
        doc: Document?,
        locations: List<SourceKitLspNavigation.LspTargetLocation>,
        offset: Int,
        fallback: TextRange
    ): TextRange {
        if (doc == null || doc.lineCount == 0) return fallback
        for (loc in locations) {
            val origin = loc.originSelectionRange ?: continue
            val originStart = origin.start ?: continue
            val originEnd = origin.end ?: continue
            val start = positionToOffset(doc, originStart)
            val end = positionToOffset(doc, originEnd)
            if (start >= 0 && end > start && offset in start..end) {
                return TextRange.create(start, end)
            }
        }
        return fallback
    }

    private fun positionToOffset(doc: Document, pos: Position): Int {
        val line = pos.line
        if (line < 0 || line >= doc.lineCount) return -1
        val lineStart = doc.getLineStartOffset(line)
        val lineEnd = doc.getLineEndOffset(line)
        return minOf(lineStart + maxOf(0, pos.character), lineEnd)
    }

    private fun wrapPsiElements(project: Project, elements: Array<PsiElement>): List<Symbol> {
        val result = ArrayList<Symbol>(elements.size)
        val seen = HashSet<Symbol>()
        for (elem in elements) {
            if (!elem.isValid) continue
            val wrapped = wrapSinglePsiElement(project, elem)
            if (wrapped != null && seen.add(wrapped)) {
                result.add(wrapped)
            }
        }
        return result.toList()
    }

    private fun wrapSinglePsiElement(project: Project, elem: PsiElement): Symbol? {
        if (elem is KmpBridgeNavigation.SourceTarget) {
            val targetPsi = elem.containingFile
            val targetVf = targetPsi?.virtualFile
            if (targetVf == null || !targetVf.isValid) return null
            val targetOffset = maxOf(0, elem.textOffset)
            var line = 0
            val doc = FileDocumentManager.getInstance().getDocument(targetVf)
            if (doc != null && doc.textLength > 0) {
                line = doc.getLineNumber(minOf(targetOffset, doc.textLength))
            }
            val pres = elem.presentation
            val name = pres.presentableText ?: targetVf.name
            val summary = SourceKitLspNavigation.extractDeclarationSummary(targetVf, line, name)
            val location = pres.locationString
                ?: SourceKitLspNavigation.relativeLocationString(project, targetVf, line)
            return SourceKitNavigatableSymbol(project, targetVf, line, 0, targetOffset, summary, location)
        }
        if (elem.isPhysical) {
            val ptr = SmartPointerManager.getInstance(project).createSmartPsiElementPointer(elem)
            val presentation = buildPsiTargetPresentation(project, elem)
            return PsiElementNavigatableSymbol(ptr, presentation)
        }
        return null
    }

    private fun buildPsiTargetPresentation(project: Project, elem: PsiElement): TargetPresentation {
        val navPres = (elem as? NavigationItem)?.presentation
        val targetVf = elem.containingFile?.virtualFile
        val name = navPres?.presentableText
            ?: (elem as? PsiNamedElement)?.name
            ?: targetVf?.name
            ?: elem.text.lines().firstOrNull()?.take(80).orEmpty().ifBlank { "Symbol" }
        val icon = navPres?.getIcon(false) ?: elem.getIcon(0) ?: targetVf?.fileType?.icon
        val location = navPres?.locationString ?: targetVf?.let { vf ->
            val doc = FileDocumentManager.getInstance().getDocument(vf)
            val line = if (doc != null && doc.textLength > 0) {
                doc.getLineNumber(elem.textOffset.coerceIn(0, doc.textLength))
            } else {
                0
            }
            SourceKitLspNavigation.relativeLocationString(project, vf, line)
        }
        return TargetPresentation.builder(name)
            .icon(icon)
            .apply {
                if (!location.isNullOrBlank()) {
                    locationText(location, targetVf?.fileType?.icon)
                }
            }
            .presentation()
    }

    private class SourceKitSymbolReference(
        private val psiFile: PsiFile,
        private val rangeInFile: TextRange,
        private val resolveResults: List<Symbol>
    ) : PsiSymbolReference {
        override fun getElement(): PsiElement = psiFile

        override fun getRangeInElement(): TextRange = rangeInFile

        override fun resolveReference(): Collection<Symbol> = resolveResults
    }

    internal class SourceKitNavigatableSymbol(
        private val project: Project,
        private val targetFile: VirtualFile,
        private val zeroBasedLine: Int,
        private val zeroBasedCol: Int,
        private val explicitOffset: Int,
        private val summary: String,
        private val locationText: String
    ) : NavigatableSymbol, DocumentationTarget {

        override fun createPointer(): Pointer<SourceKitNavigatableSymbol> = Pointer {
            if (targetFile.isValid && !project.isDisposed) {
                SourceKitNavigatableSymbol(
                    project, targetFile, zeroBasedLine, zeroBasedCol, explicitOffset, summary, locationText
                )
            } else {
                null
            }
        }

        override fun computePresentation(): TargetPresentation {
            val icon = targetFile.fileType.icon
            return TargetPresentation.builder(summary)
                .icon(icon)
                .locationText(locationText, icon)
                .presentation()
        }

        override fun computeDocumentationHint(): String = "$summary ($locationText)"

        override fun getNavigationTargets(project: Project): Collection<NavigationTarget> =
            listOf(
                SourceKitNavigationTarget(
                    project, targetFile, zeroBasedLine, zeroBasedCol, explicitOffset, computePresentation()
                )
            )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SourceKitNavigatableSymbol) return false
            return zeroBasedLine == other.zeroBasedLine &&
                zeroBasedCol == other.zeroBasedCol &&
                explicitOffset == other.explicitOffset &&
                targetFile == other.targetFile
        }

        override fun hashCode(): Int = Objects.hash(targetFile, zeroBasedLine, zeroBasedCol, explicitOffset)
    }

    private class SourceKitNavigationTarget(
        private val project: Project,
        private val targetFile: VirtualFile,
        private val zeroBasedLine: Int,
        private val zeroBasedCol: Int,
        private val explicitOffset: Int,
        private val presentation: TargetPresentation
    ) : NavigationTarget {

        override fun createPointer(): Pointer<out NavigationTarget> = Pointer {
            if (targetFile.isValid && !project.isDisposed) {
                SourceKitNavigationTarget(
                    project, targetFile, zeroBasedLine, zeroBasedCol, explicitOffset, presentation
                )
            } else {
                null
            }
        }

        override fun computePresentation(): TargetPresentation = presentation

        override fun navigationRequest(): NavigationRequest? {
            if (!targetFile.isValid) return null
            val offset = if (explicitOffset >= 0) {
                explicitOffset
            } else {
                ReadAction.computeBlocking<Int, RuntimeException> {
                    SourceKitLspNavigation.resolveTargetOffset(targetFile, zeroBasedLine, zeroBasedCol)
                }
            }
            return NavigationRequest.sourceNavigationRequest(project, targetFile, offset)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SourceKitNavigationTarget) return false
            return zeroBasedLine == other.zeroBasedLine &&
                zeroBasedCol == other.zeroBasedCol &&
                explicitOffset == other.explicitOffset &&
                targetFile == other.targetFile
        }

        override fun hashCode(): Int = Objects.hash(targetFile, zeroBasedLine, zeroBasedCol, explicitOffset)
    }

    private class PsiElementNavigatableSymbol(
        private val pointer: SmartPsiElementPointer<PsiElement>,
        private val presentation: TargetPresentation
    ) : NavigatableSymbol, DocumentationTarget {

        override fun createPointer(): Pointer<PsiElementNavigatableSymbol> = Pointer {
            val elem = ReadAction.computeBlocking<PsiElement?, RuntimeException> { pointer.element }
            if (elem == null || !elem.isValid) null else PsiElementNavigatableSymbol(pointer, presentation)
        }

        override fun computePresentation(): TargetPresentation = presentation

        override fun computeDocumentationHint(): String = buildString {
            append(presentation.presentableText)
            val container = presentation.containerText
            if (!container.isNullOrBlank()) {
                append("  ").append(container)
            }
            val location = presentation.locationText
            if (!location.isNullOrBlank()) {
                append(" (").append(location).append(')')
            }
        }

        override fun getNavigationTargets(project: Project): Collection<NavigationTarget> {
            val target = ReadAction.computeBlocking<NavigationTarget?, RuntimeException> {
                val elem = pointer.element
                if (elem == null || !elem.isValid) null
                else SymbolNavigationService.getInstance().psiElementNavigationTarget(elem)
            }
            return if (target == null) emptyList() else listOf(target)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PsiElementNavigatableSymbol) return false
            return pointer == other.pointer
        }

        override fun hashCode(): Int = Objects.hash(pointer)
    }
}
