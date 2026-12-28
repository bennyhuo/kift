package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.lsp.SourceKitLspNavigation
import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.ide.hierarchy.CallHierarchyBrowserBase
import com.intellij.ide.hierarchy.HierarchyBrowser
import com.intellij.ide.hierarchy.HierarchyBrowserBaseEx
import com.intellij.ide.hierarchy.HierarchyNodeDescriptor
import com.intellij.ide.hierarchy.HierarchyProvider
import com.intellij.ide.hierarchy.HierarchyTreeStructure
import com.intellij.ide.util.treeView.NodeDescriptor
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ui.util.CompositeAppearance
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.FakePsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.ui.SimpleTextAttributes
import org.eclipse.lsp4j.CallHierarchyItem
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import java.util.Objects
import javax.swing.Icon
import javax.swing.JTree
import kotlin.math.min

/**
 * Cross-language Call Hierarchy (`Ctrl+Option+H`) provider spanning Kotlin, Swift, and Objective-C.
 *
 * Bridges IntelliJ's Kotlin caller/callee view with `KmpBridgeUsages` (Swift call sites calling
 * Kotlin/Native exports) and `sourcekit-lsp` `callHierarchy` requests for Apple sources.
 */
class KmpCallHierarchyProvider : HierarchyProvider {

    override fun getTarget(dataContext: DataContext): PsiElement? {
        val project = CommonDataKeys.PROJECT.getData(dataContext) ?: return null
        if (project.isDisposed || DumbService.isDumb(project)) return null

        val psiFile = CommonDataKeys.PSI_FILE.getData(dataContext) ?: return null
        val editor = CommonDataKeys.EDITOR.getData(dataContext)
        val caretElement = CommonDataKeys.PSI_ELEMENT.getData(dataContext)
        val offset = editor?.caretModel?.offset ?: caretElement?.textOffset ?: return null

        if (psiFile is KtFile) {
            // Only intercept Kotlin call hierarchy when at least one Apple workspace is mounted;
            // otherwise let Android Studio's built-in `KotlinCallHierarchyProvider` handle pure Kotlin projects.
            if (AppleWorkspaceService.getInstance(project).snapshots().isEmpty()) return null
            val decl = resolveKotlinCallableAt(psiFile, caretElement, offset) ?: return null
            if (!KmpBridgeNavigation.isExported(decl) || decl.containingKtFile.isCompiled) return null
            return decl
        }

        val vf = psiFile.virtualFile ?: return null
        if (!SourceKitLspNavigation.isSupportedFile(vf)) return null

        val text = psiFile.viewProvider.contents
        val wordRange = SourceKitLspNavigation.identifierRangeAt(text, offset, true) ?: return null
        val word = text.subSequence(wordRange.startOffset, wordRange.endOffset).toString()
        if (SourceKitLspNavigation.isNonNavigableKeyword(word)) return null

        resolveAppleToExportedKotlinCallable(project, psiFile, vf, text, wordRange.startOffset, word)?.let {
            return it
        }

        val enclosing = SourceScanner.findEnclosingAppleCallable(
            text = text,
            offset = wordRange.startOffset,
            isSwift = AppleWorkspaceModel.isSwiftExtension(vf.extension)
        )
        return AppleCallTarget(
            file = psiFile,
            displayName = enclosing?.takeIf { it.shortName == word }?.displayName ?: word,
            detail = vf.name,
            navigationOffset = wordRange.startOffset,
            declOffset = enclosing?.takeIf { it.shortName == word }?.declOffset ?: wordRange.startOffset,
            lspItem = null
        )
    }

    override fun createHierarchyBrowser(target: PsiElement): HierarchyBrowser =
        KmpCallHierarchyBrowser(target.project, target)

    override fun browserActivated(hierarchyBrowser: HierarchyBrowser) {
        (hierarchyBrowser as? HierarchyBrowserBaseEx)?.changeView(CallHierarchyBrowserBase.getCallerType())
    }

    class AppleCallTarget(
        val file: PsiFile,
        val displayName: String,
        val detail: String?,
        val navigationOffset: Int,
        val declOffset: Int,
        val lspItem: CallHierarchyItem? = null
    ) : FakePsiElement() {

        override fun getParent(): PsiElement = file

        override fun getContainingFile(): PsiFile = file

        override fun getName(): String = displayName

        override fun getTextOffset(): Int = navigationOffset

        override fun isValid(): Boolean = file.isValid

        override fun canNavigate(): Boolean = file.isValid && file.virtualFile != null

        override fun canNavigateToSource(): Boolean = canNavigate()

        override fun navigate(focus: Boolean) {
            val vf = file.virtualFile ?: return
            OpenFileDescriptor(file.project, vf, navigationOffset).navigate(focus)
        }

        override fun getIcon(flags: Int): Icon? = file.fileType.icon

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AppleCallTarget) return false
            return declOffset == other.declOffset &&
                displayName == other.displayName &&
                file.virtualFile?.path == other.file.virtualFile?.path
        }

        override fun hashCode(): Int = Objects.hash(file.virtualFile?.path, declOffset, displayName)
    }

    internal data class AppleCallSiteInput<T>(
        val payload: T,
        val filePath: String,
        val fileName: String,
        val content: CharSequence,
        val isSwift: Boolean,
        val callOffset: Int,
        val fallbackLineOneBased: Int
    )

    internal data class GroupedAppleCaller<T>(
        val payload: T,
        val fileName: String,
        val displayName: String,
        val firstCallOffset: Int,
        val declOffset: Int,
        val usageCount: Int
    )

    private class KmpCallHierarchyBrowser(
        project: Project,
        target: PsiElement
    ) : CallHierarchyBrowserBase(project, target) {

        override fun createTrees(trees: MutableMap<in String, in JTree>) {
            trees[getCallerType()] = createTree(false)
            trees[getCalleeType()] = createTree(false)
        }

        override fun getElementFromDescriptor(descriptor: HierarchyNodeDescriptor): PsiElement? =
            (descriptor as? KmpCallHierarchyNodeDescriptor)?.psiElement

        override fun isApplicableElement(element: PsiElement): Boolean =
            element is KtNamedFunction || element is KtProperty || element is AppleCallTarget

        override fun createHierarchyTreeStructure(typeName: String, psiElement: PsiElement): HierarchyTreeStructure? =
            when (typeName) {
                getCallerType() -> KmpCallerTreeStructure(myProject, psiElement, currentScopeType)
                getCalleeType() -> KmpCalleeTreeStructure(myProject, psiElement, currentScopeType)
                else -> null
            }

        override fun getComparator(): Comparator<NodeDescriptor<*>> =
            Comparator.comparing<NodeDescriptor<*>, String> { it.toString() }
    }

    private class KmpCallHierarchyNodeDescriptor(
        project: Project,
        parent: HierarchyNodeDescriptor?,
        element: PsiElement,
        isBase: Boolean,
        private val usageCount: Int = 1
    ) : HierarchyNodeDescriptor(project, parent, element, isBase) {

        override fun update(): Boolean {
            var changes = super.update()
            val element = psiElement
            if (element == null || !element.isValid) {
                return changes
            }

            val prevText = myHighlightedText.text
            val highlighted = CompositeAppearance()
            val packageAttrs = getPackageNameAttributes()
            when (element) {
                is KtNamedDeclaration -> {
                    val mainText = buildString {
                        append(element.name ?: "<anonymous>")
                        if (element is KtNamedFunction) append("()")
                    }
                    highlighted.ending.addText(mainText, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    val fileName = element.containingFile?.name
                    if (!fileName.isNullOrBlank()) {
                        highlighted.ending.addText("  ($fileName)", packageAttrs)
                    }
                    installIcon(element, changes)
                }

                is AppleCallTarget -> {
                    highlighted.ending.addText(element.displayName, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    val location = formatAppleLocation(element)
                    if (location.isNotEmpty()) {
                        highlighted.ending.addText("  ($location)", packageAttrs)
                    }
                    installIcon(element.file.fileType.icon, changes)
                }

                else -> {
                    highlighted.ending.addText(element.text.take(60), SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    installIcon(element, changes)
                }
            }

            if (usageCount > 1) {
                highlighted.ending.addText("  ($usageCount usages)", getUsageCountPrefixAttributes())
            }
            if (highlighted.text != prevText) {
                changes = true
            }
            myHighlightedText = highlighted
            myName = highlighted.text
            return changes
        }

        private fun formatAppleLocation(target: AppleCallTarget): String {
            val vf = target.file.virtualFile ?: return target.detail.orEmpty()
            val doc = FileDocumentManager.getInstance().getDocument(vf)
            val line = doc?.let { it.getLineNumber(min(target.navigationOffset, it.textLength)) + 1 }
            return if (line != null) "${vf.name}:$line" else vf.name
        }
    }

    private class KmpCallerTreeStructure(
        project: Project,
        baseElement: PsiElement,
        private val scopeType: String
    ) : HierarchyTreeStructure(project, KmpCallHierarchyNodeDescriptor(project, null, baseElement, true)) {

        override fun isAlwaysShowPlus(): Boolean = true

        override fun buildChildren(descriptor: HierarchyNodeDescriptor): Array<Any> {
            val element = descriptor.psiElement ?: return emptyArray()
            if (!element.isValid) return emptyArray()

            return when (element) {
                is KtNamedFunction, is KtProperty -> buildKotlinCallableCallers(element as KtNamedDeclaration, descriptor)
                is AppleCallTarget -> buildAppleCallers(element, descriptor)
                else -> emptyArray()
            }
        }

        private fun buildKotlinCallableCallers(
            decl: KtNamedDeclaration,
            parentDescriptor: HierarchyNodeDescriptor
        ): Array<Any> {
            val children = ArrayList<Any>()

            // 1. Cross-language Swift/ObjC bridge call sites via KmpBridgeUsages.
            val swiftSearchScope = if (scopeType == HierarchyBrowserBaseEx.SCOPE_CLASS) {
                getSearchScope(scopeType, PsiTreeUtil.getParentOfType(decl, KtClassOrObject::class.java))
            } else {
                GlobalSearchScope.allScope(myProject)
            }
            val bridgeRefs = KmpBridgeUsages.find(decl, swiftSearchScope)
            if (bridgeRefs.isNotEmpty()) {
                val rawSites = ArrayList<AppleCallSiteInput<PsiFile>>(bridgeRefs.size)
                val docMgr = FileDocumentManager.getInstance()
                for (ref in bridgeRefs) {
                    val swiftFile = ref.element
                    val vf = swiftFile.virtualFile ?: continue
                    val offset = ref.rangeInElement.startOffset
                    val doc = docMgr.getDocument(vf)
                    val line1 = doc?.let { it.getLineNumber(min(offset, it.textLength)) + 1 } ?: 1
                    rawSites.add(
                        AppleCallSiteInput(
                            payload = swiftFile,
                            filePath = vf.path,
                            fileName = vf.name,
                            content = swiftFile.viewProvider.contents,
                            isSwift = AppleWorkspaceModel.isSwiftExtension(vf.extension),
                            callOffset = offset,
                            fallbackLineOneBased = line1
                        )
                    )
                }
                for (grouped in groupAppleCallSites(rawSites)) {
                    val target = AppleCallTarget(
                        file = grouped.payload,
                        displayName = grouped.displayName,
                        detail = grouped.fileName,
                        navigationOffset = grouped.firstCallOffset,
                        declOffset = grouped.declOffset
                    )
                    children.add(
                        KmpCallHierarchyNodeDescriptor(
                            myProject,
                            parentDescriptor,
                            target,
                            isBase = false,
                            usageCount = grouped.usageCount
                        )
                    )
                }
            }

            // 2. Kotlin callers via standard ReferencesSearch.
            val kotlinScope = getSearchScope(scopeType, PsiTreeUtil.getParentOfType(decl, KtClassOrObject::class.java))
            val kotlinCounts = LinkedHashMap<KtNamedDeclaration, Int>()
            ReferencesSearch.search(decl, kotlinScope).forEach { ref ->
                val refElem = ref.element
                if (refElem !is KtElement) return@forEach
                if (PsiTreeUtil.getParentOfType(refElem, KDoc::class.java, false) != null) return@forEach
                val enclosing = findEnclosingKotlinCaller(refElem) ?: return@forEach
                if (decl.manager.areElementsEquivalent(decl, enclosing)) return@forEach
                kotlinCounts[enclosing] = (kotlinCounts[enclosing] ?: 0) + 1
            }
            for ((caller, count) in kotlinCounts) {
                children.add(
                    KmpCallHierarchyNodeDescriptor(
                        myProject,
                        parentDescriptor,
                        caller,
                        isBase = false,
                        usageCount = count
                    )
                )
            }

            return children.toTypedArray()
        }

        private fun buildAppleCallers(
            target: AppleCallTarget,
            parentDescriptor: HierarchyNodeDescriptor
        ): Array<Any> {
            val vf = target.file.virtualFile ?: return emptyArray()
            val text = target.file.viewProvider.contents

            // If this AppleCallTarget was created on EDT as the root over a KMP call site before caches warmed up,
            // resolve the underlying exported Kotlin declaration first and show all cross-language callers.
            if (parentDescriptor.parentDescriptor == null && target.lspItem == null) {
                val wordRange = SourceKitLspNavigation.identifierRangeAt(text, target.declOffset, true)
                val word = wordRange?.let { text.subSequence(it.startOffset, it.endOffset).toString() }
                if (!word.isNullOrBlank()) {
                    val redirected = resolveAppleToExportedKotlinCallable(
                        myProject,
                        target.file,
                        vf,
                        text,
                        target.declOffset,
                        word
                    )
                    if (redirected != null) {
                        return buildKotlinCallableCallers(redirected, parentDescriptor)
                    }
                }
            }

            val item = target.lspItem ?: SourceKitLspNavigation.prepareCallHierarchy(
                myProject,
                vf,
                text,
                target.declOffset
            ).firstOrNull()?.item ?: return emptyArray()

            val incoming = SourceKitLspNavigation.queryIncomingCalls(myProject, vf, item)
            if (incoming.isEmpty()) return emptyArray()

            val psiManager = PsiManager.getInstance(myProject)
            val counts = LinkedHashMap<AppleCallTarget, Int>()
            for (entry in incoming) {
                val callerVf = entry.targetFile ?: continue
                val callerPsi = psiManager.findFile(callerVf) ?: continue
                val callOffset = SourceKitLspNavigation.resolveTargetOffset(callerVf, entry.callSiteLine, entry.callSiteCol)
                val declOffset = SourceKitLspNavigation.resolveTargetOffset(callerVf, entry.declLine, entry.declCol)
                val callTarget = AppleCallTarget(
                    file = callerPsi,
                    displayName = entry.item.name ?: callerVf.name,
                    detail = entry.item.detail,
                    navigationOffset = callOffset,
                    declOffset = declOffset,
                    lspItem = entry.item
                )
                counts[callTarget] = (counts[callTarget] ?: 0) + 1
            }

            return counts.entries.map { (callTarget, count) ->
                KmpCallHierarchyNodeDescriptor(
                    myProject,
                    parentDescriptor,
                    callTarget,
                    isBase = false,
                    usageCount = count
                )
            }.toTypedArray()
        }
    }

    private class KmpCalleeTreeStructure(
        project: Project,
        baseElement: PsiElement,
        private val scopeType: String
    ) : HierarchyTreeStructure(project, KmpCallHierarchyNodeDescriptor(project, null, baseElement, true)) {

        override fun isAlwaysShowPlus(): Boolean = true

        override fun buildChildren(descriptor: HierarchyNodeDescriptor): Array<Any> {
            val element = descriptor.psiElement ?: return emptyArray()
            if (!element.isValid) return emptyArray()

            return when (element) {
                is KtNamedFunction, is KtProperty -> buildKotlinCallees(element as KtNamedDeclaration, descriptor)
                is AppleCallTarget -> buildAppleCallees(element, descriptor)
                else -> emptyArray()
            }
        }

        private fun buildKotlinCallees(
            decl: KtNamedDeclaration,
            parentDescriptor: HierarchyNodeDescriptor
        ): Array<Any> {
            val kotlinCounts = LinkedHashMap<KtNamedDeclaration, Int>()
            val appleCounts = LinkedHashMap<AppleCallTarget, Int>()

            for (call in PsiTreeUtil.findChildrenOfType(decl, KtCallExpression::class.java)) {
                val refExpr = call.calleeExpression as? KtNameReferenceExpression ?: continue
                var resolvedKt: KtNamedDeclaration? = null
                for (ref in refExpr.references) {
                    val target = ref.resolve()
                    if (target is KtNamedFunction || target is KtProperty) {
                        val ktTarget = target as KtNamedDeclaration
                        if (!ktTarget.containingKtFile.isCompiled) {
                            resolvedKt = ktTarget
                            break
                        }
                    }
                }
                if (resolvedKt != null && !decl.manager.areElementsEquivalent(decl, resolvedKt)) {
                    kotlinCounts[resolvedKt] = (kotlinCounts[resolvedKt] ?: 0) + 1
                    continue
                }
                // Check Swift @_cdecl exports for unresolved calls.
                for (hit in KmpBridgeIndex.hits(myProject, "c:${refExpr.getReferencedName()}")) {
                    val vf = hit.file.virtualFile ?: continue
                    val isSwift = AppleWorkspaceModel.isSwiftExtension(vf.extension)
                    val firstOffset = hit.offsets.firstOrNull() ?: continue
                    val enclosing = SourceScanner.findEnclosingAppleCallable(
                        hit.file.viewProvider.contents,
                        firstOffset,
                        isSwift
                    )
                    val target = AppleCallTarget(
                        file = hit.file,
                        displayName = enclosing?.displayName ?: refExpr.getReferencedName(),
                        detail = vf.name,
                        navigationOffset = firstOffset,
                        declOffset = enclosing?.declOffset ?: firstOffset
                    )
                    appleCounts[target] = (appleCounts[target] ?: 0) + 1
                }
            }

            val children = ArrayList<Any>(kotlinCounts.size + appleCounts.size)
            for ((callee, count) in kotlinCounts) {
                children.add(KmpCallHierarchyNodeDescriptor(myProject, parentDescriptor, callee, false, count))
            }
            for ((callee, count) in appleCounts) {
                children.add(KmpCallHierarchyNodeDescriptor(myProject, parentDescriptor, callee, false, count))
            }
            return children.toTypedArray()
        }

        private fun buildAppleCallees(
            target: AppleCallTarget,
            parentDescriptor: HierarchyNodeDescriptor
        ): Array<Any> {
            val vf = target.file.virtualFile ?: return emptyArray()
            val text = target.file.viewProvider.contents

            if (parentDescriptor.parentDescriptor == null && target.lspItem == null) {
                val wordRange = SourceKitLspNavigation.identifierRangeAt(text, target.declOffset, true)
                val word = wordRange?.let { text.subSequence(it.startOffset, it.endOffset).toString() }
                if (!word.isNullOrBlank()) {
                    resolveAppleToExportedKotlinCallable(myProject, target.file, vf, text, target.declOffset, word)?.let {
                        return buildKotlinCallees(it, parentDescriptor)
                    }
                }
            }

            val item = target.lspItem ?: SourceKitLspNavigation.prepareCallHierarchy(
                myProject,
                vf,
                text,
                target.declOffset
            ).firstOrNull()?.item ?: return emptyArray()

            val outgoing = SourceKitLspNavigation.queryOutgoingCalls(myProject, vf, item)
            if (outgoing.isEmpty()) return emptyArray()

            val psiManager = PsiManager.getInstance(myProject)
            val kotlinCounts = LinkedHashMap<KtNamedDeclaration, Int>()
            val appleCounts = LinkedHashMap<AppleCallTarget, Int>()

            for (entry in outgoing) {
                val kmpHeader = KmpHeaderResolver.inspectHeader(entry.targetPath)
                if (kmpHeader.isKmpHeader) {
                    val lspLoc = SourceKitLspNavigation.LspTargetLocation(
                        targetFile = entry.targetFile,
                        targetPath = entry.targetPath,
                        targetRange = entry.item.selectionRange ?: entry.item.range,
                        zeroBasedLine = entry.declLine,
                        zeroBasedCol = entry.declCol,
                        originSelectionRange = null
                    )
                    val ktTargets = KmpBridgeNavigation.redirectLspLocationsToKotlin(
                        project = myProject,
                        lspLocations = listOf(lspLoc),
                        sourceWord = entry.item.name?.substringBefore('('),
                        swiftContext = null
                    )
                    val ktCallee = ktTargets?.firstOrNull { it is KtNamedFunction || it is KtProperty } as? KtNamedDeclaration
                    if (ktCallee != null) {
                        kotlinCounts[ktCallee] = (kotlinCounts[ktCallee] ?: 0) + 1
                        continue
                    }
                }

                val calleeVf = entry.targetFile ?: continue
                val calleePsi = psiManager.findFile(calleeVf) ?: continue
                val callOffset = SourceKitLspNavigation.resolveTargetOffset(calleeVf, entry.callSiteLine, entry.callSiteCol)
                val declOffset = SourceKitLspNavigation.resolveTargetOffset(calleeVf, entry.declLine, entry.declCol)
                val calleeTarget = AppleCallTarget(
                    file = calleePsi,
                    displayName = entry.item.name ?: calleeVf.name,
                    detail = entry.item.detail,
                    navigationOffset = callOffset,
                    declOffset = declOffset,
                    lspItem = entry.item
                )
                appleCounts[calleeTarget] = (appleCounts[calleeTarget] ?: 0) + 1
            }

            val children = ArrayList<Any>(kotlinCounts.size + appleCounts.size)
            for ((callee, count) in kotlinCounts) {
                children.add(KmpCallHierarchyNodeDescriptor(myProject, parentDescriptor, callee, false, count))
            }
            for ((callee, count) in appleCounts) {
                children.add(KmpCallHierarchyNodeDescriptor(myProject, parentDescriptor, callee, false, count))
            }
            return children.toTypedArray()
        }
    }

    companion object {
        private fun resolveKotlinCallableAt(
            file: KtFile,
            caretElement: PsiElement?,
            offset: Int
        ): KtNamedDeclaration? {
            val leaf = caretElement ?: file.findElementAt(offset) ?: return null
            val refExpr = PsiTreeUtil.getParentOfType(leaf, KtNameReferenceExpression::class.java, false)
            if (refExpr != null) {
                for (ref in refExpr.references) {
                    val resolved = ref.resolve()
                    if (resolved is KtNamedFunction || resolved is KtProperty) {
                        return resolved as KtNamedDeclaration
                    }
                }
            }
            val namedDecl = PsiTreeUtil.getParentOfType(leaf, KtNamedDeclaration::class.java, false)
            return if (namedDecl is KtNamedFunction || namedDecl is KtProperty) namedDecl else null
        }

        private fun findEnclosingKotlinCaller(element: PsiElement): KtNamedDeclaration? {
            var cur = PsiTreeUtil.getParentOfType(element, KtNamedDeclaration::class.java, false)
            while (cur != null) {
                if (cur is KtNamedFunction || cur is KtProperty) {
                    return cur
                }
                if (cur is KtClassOrObject) {
                    return cur
                }
                cur = PsiTreeUtil.getParentOfType(cur, KtNamedDeclaration::class.java, true)
            }
            return null
        }

        private fun resolveAppleToExportedKotlinCallable(
            project: Project,
            psiFile: PsiFile,
            vf: VirtualFile,
            text: CharSequence,
            offset: Int,
            word: String
        ): KtNamedDeclaration? {
            val isSwift = AppleWorkspaceModel.isSwiftExtension(vf.extension)
            val swiftContext = if (isSwift) SourceScanner.extractSwiftContextAt(text, offset) else null

            val lspLocations = SourceKitLspNavigation.queryDefinitions(project, vf, text, offset)
            if (lspLocations.isNotEmpty()) {
                val kotlinTargets = KmpBridgeNavigation.redirectLspLocationsToKotlin(
                    project = project,
                    lspLocations = lspLocations,
                    sourceWord = word,
                    swiftContext = swiftContext
                )
                val match = kotlinTargets?.firstOrNull { it is KtNamedFunction || it is KtProperty } as? KtNamedDeclaration
                if (match != null) return match
            }

            if (isSwift) {
                val fallback = KmpBridgeNavigation.resolveUnbuiltSwiftBridge(psiFile, offset)
                val match = fallback?.firstOrNull { it is KtNamedFunction || it is KtProperty } as? KtNamedDeclaration
                if (match != null) return match
            }
            return null
        }

        /**
         * Groups raw cross-language Apple call sites by enclosing Swift/ObjC callable so repeated calls
         * inside the same method or computed property collapse into one caller node with a usage count.
         */
        internal fun <T> groupAppleCallSites(sites: List<AppleCallSiteInput<T>>): List<GroupedAppleCaller<T>> {
            if (sites.isEmpty()) return emptyList()
            data class GroupKey(val filePath: String, val declOffset: Int, val displayName: String)
            data class Acc<T>(
                val payload: T,
                val fileName: String,
                val displayName: String,
                val firstCallOffset: Int,
                val declOffset: Int,
                var count: Int
            )

            val grouped = LinkedHashMap<GroupKey, Acc<T>>()
            for (site in sites.sortedWith(compareBy<AppleCallSiteInput<T>> { it.filePath }.thenBy { it.callOffset })) {
                val enclosing = SourceScanner.findEnclosingAppleCallable(
                    text = site.content,
                    offset = site.callOffset,
                    isSwift = site.isSwift
                )
                val displayName = enclosing?.displayName ?: "${site.fileName}:${site.fallbackLineOneBased}"
                val declOffset = enclosing?.declOffset ?: site.callOffset
                val key = GroupKey(site.filePath, declOffset, displayName)
                val existing = grouped[key]
                if (existing == null) {
                    grouped[key] = Acc(
                        payload = site.payload,
                        fileName = site.fileName,
                        displayName = displayName,
                        firstCallOffset = site.callOffset,
                        declOffset = declOffset,
                        count = 1
                    )
                } else {
                    existing.count++
                }
            }
            return grouped.values.map { acc ->
                GroupedAppleCaller(
                    payload = acc.payload,
                    fileName = acc.fileName,
                    displayName = acc.displayName,
                    firstCallOffset = acc.firstCallOffset,
                    declOffset = acc.declOffset,
                    usageCount = acc.count
                )
            }
        }
    }
}
