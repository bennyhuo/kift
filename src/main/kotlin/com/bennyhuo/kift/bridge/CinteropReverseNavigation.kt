package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.lsp.SourceKitLspNavigation
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.ProjectScope
import com.intellij.psi.search.searches.DefinitionsScopedSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import org.jetbrains.kotlin.idea.stubindex.KotlinClassShortNameIndex
import org.jetbrains.kotlin.idea.stubindex.KotlinFunctionShortNameIndex
import org.jetbrains.kotlin.idea.stubindex.KotlinPropertyShortNameIndex
import org.jetbrains.kotlin.idea.stubindex.KotlinTypeAliasShortNameIndex
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSuperTypeListEntry
import org.jetbrains.kotlin.psi.KtTypeAlias
import java.util.function.LongSupplier

/**
 * Symbol-based reverse navigation from Objective-C / C header declarations (`.h` / `.hpp`)
 * exported via Kotlin/Native cinterop `.klib` artifacts back to Kotlin implementations and usages.
 *
 * Uses Kotlin Stub Indices verified by [CinteropKlibInspector] and IntelliJ's semantic
 * [DefinitionsScopedSearch] / [ReferencesSearch] instead of text or regex scanning.
 */
object CinteropReverseNavigation {
    private const val MAX_RESULTS = 64
    private const val MAX_CACHE_ENTRIES = 64
    private const val NON_EMPTY_TTL_MS = 5_000L
    private const val EMPTY_TTL_MS = 800L

    private data class ReverseCacheKey(
        val filePath: String,
        val modStamp: Long,
        val wordStart: Int,
        val wordEnd: Int,
        val implementationsOnly: Boolean
    )

    private sealed class CachedTarget {
        data class SourceLocation(val file: VirtualFile, val label: String, val offset: Int) : CachedTarget()
        data class PhysicalElement(val file: VirtualFile, val offset: Int) : CachedTarget()
    }

    private val CACHE = SourceKitLspNavigation.TtlCache<ReverseCacheKey, List<CachedTarget>>(
        MAX_CACHE_ENTRIES, NON_EMPTY_TTL_MS, EMPTY_TTL_MS, LongSupplier { System.currentTimeMillis() }
    )

    fun isHeaderFile(vf: VirtualFile?): Boolean {
        val ext = vf?.extension ?: return false
        return ext.equals("h", ignoreCase = true) || ext.equals("hpp", ignoreCase = true)
    }

    fun resolveObjCDeclarationToKotlin(file: PsiFile, offset: Int): Array<PsiElement>? =
        resolve(file, offset, implementationsOnly = false)

    fun resolveObjCImplementationsToKotlin(file: PsiFile, offset: Int): Array<PsiElement>? =
        resolve(file, offset, implementationsOnly = true)

    private fun resolve(file: PsiFile, offset: Int, implementationsOnly: Boolean): Array<PsiElement>? {
        val project = file.project
        if (project.isDefault || DumbService.isDumb(project)) return null
        val vf = file.virtualFile ?: return null
        if (!vf.isValid || !vf.isInLocalFileSystem || !isHeaderFile(vf)) return null

        // KMP-generated umbrella headers are handled directly by `KmpBridgeNavigation.resolveInsideKmpHeader`.
        val isKmpHeader = try {
            KmpHeaderResolver.inspectHeader(vf.toNioPath()).isKmpHeader
        } catch (_: UnsupportedOperationException) {
            false
        }
        if (isKmpHeader) return null

        val text = file.viewProvider.contents
        val wordRange = SourceKitLspNavigation.identifierRangeAt(text, offset, false) ?: return null
        val doc = FileDocumentManager.getInstance().getCachedDocument(vf)
        val modStamp = doc?.modificationStamp ?: vf.modificationStamp
        val cacheKey = ReverseCacheKey(vf.path, modStamp, wordRange.startOffset, wordRange.endOffset, implementationsOnly)

        CACHE.get(cacheKey)?.let { cached ->
            return materializeCachedTargets(project, cached)
        }

        val headerDecl = SourceScanner.extractObjCHeaderDeclarationAt(text, offset) ?: return null
        val cinteropDecls = findCinteropDeclarations(project, headerDecl)
        if (cinteropDecls.isEmpty()) {
            CACHE.put(cacheKey, emptyList(), empty = true)
            return null
        }

        val sourceScope = GlobalSearchScope.projectScope(project)
        val implEntries = ArrayList<CachedTarget.PhysicalElement>()
        val usageEntries = ArrayList<CachedTarget.SourceLocation>()
        val importEntries = ArrayList<CachedTarget.SourceLocation>()
        val seenLines = HashSet<String>()

        // 1. Collect Kotlin overrides / subclasses / protocol implementations via symbol-based search.
        for (cinteropDecl in cinteropDecls) {
            ProgressManager.checkCanceled()
            if (implEntries.size >= MAX_RESULTS) break
            DefinitionsScopedSearch.search(cinteropDecl, sourceScope).forEach(Processor { elem ->
                ProgressManager.checkCanceled()
                val ktFile = elem.containingFile as? KtFile ?: return@Processor true
                if (ktFile.isCompiled) return@Processor true
                val targetVf = ktFile.virtualFile ?: return@Processor true
                val navOffset = (elem as? KtNamedDeclaration)?.nameIdentifier?.textOffset ?: elem.textOffset
                val lineKey = lineDedupKey(targetVf, navOffset)
                if (seenLines.add(lineKey)) {
                    implEntries.add(CachedTarget.PhysicalElement(targetVf, navOffset))
                }
                implEntries.size < MAX_RESULTS
            })
        }

        // 2. Collect Kotlin references / usages with `ignoreAccessScope = true` because KMP commonizer
        //    `.knm` metadata and target-specific `.klib` declarations often carry a `useScope` restricted
        //    to the root or leaf target module, excluding intermediate source sets like `iosMain`.
        //    References appearing in a `KtSuperTypeListEntry` are promoted to `implEntries` so both
        //    Go to Declaration and Go to Implementation work reliably in shared Apple source sets.
        for (cinteropDecl in cinteropDecls) {
            ProgressManager.checkCanceled()
            if (implEntries.size + usageEntries.size >= MAX_RESULTS) break
            val params = ReferencesSearch.SearchParameters(cinteropDecl, sourceScope, /* ignoreAccessScope = */ true)
            ReferencesSearch.search(params).forEach(Processor { ref ->
                ProgressManager.checkCanceled()
                val refElem = ref.element
                val ktFile = refElem.containingFile as? KtFile ?: return@Processor true
                if (ktFile.isCompiled) return@Processor true
                val targetVf = ktFile.virtualFile ?: return@Processor true
                val superEntry = PsiTreeUtil.getParentOfType(refElem, KtSuperTypeListEntry::class.java, false)
                val subClass = superEntry?.let { PsiTreeUtil.getParentOfType(it, KtClassOrObject::class.java, true) }
                if (subClass != null) {
                    val navOffset = subClass.nameIdentifier?.textOffset ?: subClass.textOffset
                    val lineKey = lineDedupKey(targetVf, navOffset)
                    if (seenLines.add(lineKey)) {
                        implEntries.add(CachedTarget.PhysicalElement(targetVf, navOffset))
                    }
                    return@Processor implEntries.size + usageEntries.size < MAX_RESULTS
                }
                if (implementationsOnly) {
                    return@Processor implEntries.size < MAX_RESULTS
                }
                val isImport = PsiTreeUtil.getParentOfType(refElem, KtImportDirective::class.java) != null
                val targetOffset = refElem.textRange?.startOffset ?: refElem.textOffset
                val lineKey = lineDedupKey(targetVf, targetOffset)
                if (isImport) {
                    if (importEntries.size < MAX_RESULTS) {
                        importEntries.add(CachedTarget.SourceLocation(targetVf, headerDecl.name, targetOffset))
                    }
                } else if (seenLines.add(lineKey)) {
                    usageEntries.add(CachedTarget.SourceLocation(targetVf, headerDecl.name, targetOffset))
                }
                implEntries.size + usageEntries.size < MAX_RESULTS
            })
        }

        usageEntries.sortWith(
            compareBy<CachedTarget.SourceLocation> { it.file.path }.thenBy { it.offset }
        )
        val combined = ArrayList<CachedTarget>(MAX_RESULTS)
        combined.addAll(implEntries)
        for (usage in usageEntries) {
            if (combined.size >= MAX_RESULTS) break
            combined.add(usage)
        }
        if (combined.isEmpty() && importEntries.isNotEmpty()) {
            importEntries.sortWith(
                compareBy<CachedTarget.SourceLocation> { it.file.path }.thenBy { it.offset }
            )
            val seenImportLines = HashSet<String>()
            for (imp in importEntries) {
                if (combined.size >= MAX_RESULTS) break
                if (seenImportLines.add(lineDedupKey(imp.file, imp.offset))) {
                    combined.add(imp)
                }
            }
        }

        CACHE.put(cacheKey, combined, combined.isEmpty())
        return materializeCachedTargets(project, combined)
    }

    private fun materializeCachedTargets(project: Project, cached: List<CachedTarget>): Array<PsiElement>? {
        if (cached.isEmpty()) return null
        val psiManager = PsiManager.getInstance(project)
        val results = ArrayList<PsiElement>(cached.size)
        for (entry in cached) {
            when (entry) {
                is CachedTarget.PhysicalElement -> {
                    if (!entry.file.isValid) continue
                    val ktFile = psiManager.findFile(entry.file) as? KtFile ?: continue
                    val elem = ktFile.findElementAt(entry.offset.coerceIn(0, maxOf(0, ktFile.textLength - 1)))
                    val decl = PsiTreeUtil.getParentOfType(elem, KtNamedDeclaration::class.java, false)
                    results.add(decl ?: KmpBridgeNavigation.SourceTarget(ktFile, ktFile.name, entry.offset))
                }

                is CachedTarget.SourceLocation -> {
                    if (!entry.file.isValid) continue
                    val ktFile = psiManager.findFile(entry.file) ?: continue
                    results.add(KmpBridgeNavigation.SourceTarget(ktFile, entry.label, entry.offset))
                }
            }
        }
        return if (results.isEmpty()) null else results.toTypedArray()
    }

    private fun lineDedupKey(vf: VirtualFile, offset: Int): String {
        val doc = FileDocumentManager.getInstance().getCachedDocument(vf)
        val line = if (doc != null && doc.textLength > 0) {
            doc.getLineNumber(offset.coerceIn(0, doc.textLength))
        } else {
            offset
        }
        return "${vf.path}:$line"
    }

    private fun findCinteropDeclarations(
        project: Project,
        decl: SourceScanner.ObjCHeaderDeclAtCaret
    ): List<KtNamedDeclaration> {
        val libScope = ProjectScope.getLibrariesScope(project)
        val results = LinkedHashSet<KtNamedDeclaration>()
        when (decl.kind) {
            SourceScanner.ObjCHeaderDeclKind.OBJC_PROTOCOL -> {
                for (cls in findOwnerClasses(project, libScope, decl.name, SourceScanner.ObjCKind.PROTOCOL, true)) {
                    results.add(cls)
                }
            }

            SourceScanner.ObjCHeaderDeclKind.OBJC_CLASS -> {
                for (cls in findOwnerClasses(project, libScope, decl.name, SourceScanner.ObjCKind.CLASS, true)) {
                    results.add(cls)
                }
            }

            SourceScanner.ObjCHeaderDeclKind.OBJC_PROPERTY -> {
                val ownerName = decl.ownerName ?: return emptyList()
                val ownerKind = decl.ownerKind ?: SourceScanner.ObjCKind.CLASS
                val owners = findOwnerClasses(project, libScope, ownerName, ownerKind, includeMeta = true)
                for (owner in owners) {
                    collectMatchingPropertyMembers(owner.declarations, decl, results)
                    if (owner is KtClass) {
                        for (companion in owner.companionObjects) {
                            collectMatchingPropertyMembers(companion.declarations, decl, results)
                        }
                    }
                }
                if (decl.isCategoryOwner || results.isEmpty()) {
                    collectCategoryPropertyExtensions(project, libScope, ownerName, ownerKind, decl, results)
                }
            }

            SourceScanner.ObjCHeaderDeclKind.OBJC_METHOD -> {
                val ownerName = decl.ownerName ?: return emptyList()
                val ownerKind = decl.ownerKind ?: SourceScanner.ObjCKind.CLASS
                val owners = findOwnerClasses(project, libScope, ownerName, ownerKind, includeMeta = decl.isClassMethod)
                for (owner in owners) {
                    collectMatchingMethodMembers(owner.declarations, decl, results)
                    if (decl.isClassMethod && owner is KtClass) {
                        for (companion in owner.companionObjects) {
                            collectMatchingMethodMembers(companion.declarations, decl, results)
                        }
                    }
                    if (decl.objcSelector?.startsWith("init") == true && owner is KtClass) {
                        for (ctor in owner.secondaryConstructors) {
                            val ctorSel = CinteropKlibInspector.extractObjCSelector(ctor)
                            if (ctorSel == decl.objcSelector) {
                                results.add(ctor)
                            }
                        }
                    }
                }
                if (decl.isCategoryOwner || results.isEmpty()) {
                    collectCategoryMethodExtensions(project, libScope, ownerName, ownerKind, decl, results)
                }
            }

            SourceScanner.ObjCHeaderDeclKind.C_SYMBOL -> {
                for (cls in KotlinClassShortNameIndex.Helper.get(decl.name, project, libScope)) {
                    if (CinteropKlibInspector.inspectDeclaration(cls) != null) results.add(cls)
                }
                for (alias in KotlinTypeAliasShortNameIndex.Helper.get(decl.name, project, libScope)) {
                    if (CinteropKlibInspector.inspectDeclaration(alias) != null) results.add(alias)
                }
                for (fn in KotlinFunctionShortNameIndex.Helper.get(decl.name, project, libScope)) {
                    if (CinteropKlibInspector.inspectDeclaration(fn) != null) results.add(fn)
                }
                for (prop in KotlinPropertyShortNameIndex.Helper.get(decl.name, project, libScope)) {
                    if (CinteropKlibInspector.inspectDeclaration(prop) != null) results.add(prop)
                }
            }
        }
        return results.toList()
    }

    private fun findOwnerClasses(
        project: Project,
        libScope: GlobalSearchScope,
        ownerName: String,
        ownerKind: SourceScanner.ObjCKind,
        includeMeta: Boolean
    ): List<KtClassOrObject> {
        val candidates = candidateOwnerClassNames(ownerName, ownerKind, includeMeta)
        val matched = LinkedHashSet<KtClassOrObject>()
        for (name in candidates) {
            for (cls in KotlinClassShortNameIndex.Helper.get(name, project, libScope)) {
                val info = CinteropKlibInspector.inspectDeclaration(cls) ?: continue
                if (info.nativeName != ownerName) continue
                if (ownerKind == SourceScanner.ObjCKind.PROTOCOL &&
                    info.kind != CinteropKlibInspector.NativeSymbolKind.OBJC_PROTOCOL
                ) {
                    continue
                }
                matched.add(cls)
            }
        }
        return matched.toList()
    }

    private fun collectMatchingPropertyMembers(
        declarations: List<KtDeclaration>,
        decl: SourceScanner.ObjCHeaderDeclAtCaret,
        out: MutableSet<KtNamedDeclaration>
    ) {
        for (member in declarations) {
            when (member) {
                is KtProperty -> {
                    val memberName = member.name ?: continue
                    if (matchesCinteropPropertyMember(
                            isProperty = true,
                            memberName = memberName,
                            getterSelector = CinteropKlibInspector.extractObjCSelector(member),
                            setterSelector = CinteropKlibInspector.extractObjCSetterSelector(member),
                            decl = decl
                        )
                    ) {
                        out.add(member)
                    }
                }

                is KtNamedFunction -> {
                    val memberName = member.name ?: continue
                    if (matchesCinteropPropertyMember(
                            isProperty = false,
                            memberName = memberName,
                            getterSelector = CinteropKlibInspector.extractObjCSelector(member),
                            setterSelector = null,
                            decl = decl
                        )
                    ) {
                        out.add(member)
                    }
                }
            }
        }
    }

    private fun collectMatchingMethodMembers(
        declarations: List<KtDeclaration>,
        decl: SourceScanner.ObjCHeaderDeclAtCaret,
        out: MutableSet<KtNamedDeclaration>
    ) {
        for (member in declarations) {
            if (member !is KtNamedFunction) continue
            val memberName = member.name ?: continue
            if (matchesCinteropMethodMember(
                    memberName = memberName,
                    memberSelector = CinteropKlibInspector.extractObjCSelector(member),
                    decl = decl
                )
            ) {
                out.add(member)
            }
        }
    }

    private fun collectCategoryPropertyExtensions(
        project: Project,
        libScope: GlobalSearchScope,
        ownerName: String,
        ownerKind: SourceScanner.ObjCKind,
        decl: SourceScanner.ObjCHeaderDeclAtCaret,
        out: MutableSet<KtNamedDeclaration>
    ) {
        val propNames = LinkedHashSet<String>()
        propNames.add(decl.name)
        decl.objcSelector?.let { propNames.add(it) }
        for (name in propNames) {
            for (elem in KotlinPropertyShortNameIndex.Helper.get(name, project, libScope)) {
                val prop = elem as? KtProperty ?: continue
                if (!prop.isTopLevel) continue
                if (!CinteropKlibInspector.isCinteropVirtualFile(prop.containingKtFile.virtualFile)) continue
                if (!matchesExtensionReceiver(prop.receiverTypeReference?.text, ownerName, ownerKind)) continue
                val memberName = prop.name ?: continue
                if (matchesCinteropPropertyMember(
                        isProperty = true,
                        memberName = memberName,
                        getterSelector = CinteropKlibInspector.extractObjCSelector(prop),
                        setterSelector = CinteropKlibInspector.extractObjCSetterSelector(prop),
                        decl = decl
                    )
                ) {
                    out.add(prop)
                }
            }
        }

        val fnNames = LinkedHashSet<String>(propNames)
        decl.setterSelector?.removeSuffix(":")?.let { fnNames.add(it) }
        for (name in fnNames) {
            for (fn in KotlinFunctionShortNameIndex.Helper.get(name, project, libScope)) {
                if (!fn.isTopLevel) continue
                if (!CinteropKlibInspector.isCinteropVirtualFile(fn.containingKtFile.virtualFile)) continue
                if (!matchesExtensionReceiver(fn.receiverTypeReference?.text, ownerName, ownerKind)) continue
                val memberName = fn.name ?: continue
                if (matchesCinteropPropertyMember(
                        isProperty = false,
                        memberName = memberName,
                        getterSelector = CinteropKlibInspector.extractObjCSelector(fn),
                        setterSelector = null,
                        decl = decl
                    )
                ) {
                    out.add(fn)
                }
            }
        }
    }

    private fun collectCategoryMethodExtensions(
        project: Project,
        libScope: GlobalSearchScope,
        ownerName: String,
        ownerKind: SourceScanner.ObjCKind,
        decl: SourceScanner.ObjCHeaderDeclAtCaret,
        out: MutableSet<KtNamedDeclaration>
    ) {
        for (fn in KotlinFunctionShortNameIndex.Helper.get(decl.name, project, libScope)) {
            if (!fn.isTopLevel) continue
            if (!CinteropKlibInspector.isCinteropVirtualFile(fn.containingKtFile.virtualFile)) continue
            if (!matchesExtensionReceiver(fn.receiverTypeReference?.text, ownerName, ownerKind)) continue
            val memberName = fn.name ?: continue
            if (matchesCinteropMethodMember(
                    memberName = memberName,
                    memberSelector = CinteropKlibInspector.extractObjCSelector(fn),
                    decl = decl
                )
            ) {
                out.add(fn)
            }
        }
    }

    internal fun candidateOwnerClassNames(
        ownerName: String,
        ownerKind: SourceScanner.ObjCKind,
        includeMeta: Boolean
    ): List<String> = buildList {
        if (ownerKind == SourceScanner.ObjCKind.PROTOCOL) {
            add("${ownerName}Protocol")
            if (includeMeta) add("${ownerName}ProtocolMeta")
            add(ownerName)
        } else {
            add(ownerName)
            if (includeMeta) add("${ownerName}Meta")
        }
    }

    internal fun matchesExtensionReceiver(
        receiverText: String?,
        ownerName: String,
        ownerKind: SourceScanner.ObjCKind
    ): Boolean {
        if (receiverText.isNullOrBlank()) return false
        val cleaned = receiverText.trim()
            .removeSuffix("?")
            .substringBefore('<')
            .substringAfterLast('.')
        return cleaned in candidateOwnerClassNames(ownerName, ownerKind, includeMeta = true)
    }

    internal fun matchesCinteropPropertyMember(
        isProperty: Boolean,
        memberName: String,
        getterSelector: String?,
        setterSelector: String?,
        decl: SourceScanner.ObjCHeaderDeclAtCaret
    ): Boolean {
        val expectedGetter = decl.objcSelector
        val expectedSetter = decl.setterSelector
        if (isProperty) {
            if (memberName == decl.name) return true
            if (expectedGetter != null && getterSelector == expectedGetter) return true
            if (expectedSetter != null && setterSelector == expectedSetter) return true
            if (expectedGetter != null && isBooleanPrefixMatch(memberName, expectedGetter)) return true
            if (isBooleanPrefixMatch(memberName, decl.name)) return true
            return false
        }
        if (memberName == decl.name) return true
        if (expectedGetter != null && (memberName == expectedGetter || getterSelector == expectedGetter)) return true
        if (expectedSetter != null) {
            if (getterSelector == expectedSetter || memberName == expectedSetter.removeSuffix(":")) return true
        }
        return false
    }

    internal fun matchesCinteropMethodMember(
        memberName: String,
        memberSelector: String?,
        decl: SourceScanner.ObjCHeaderDeclAtCaret
    ): Boolean {
        val expectedSelector = decl.objcSelector
        if (memberSelector != null && expectedSelector != null) {
            return memberSelector == expectedSelector
        }
        return memberName == decl.name
    }

    private fun isBooleanPrefixMatch(a: String, b: String): Boolean {
        if (a.startsWith("is") && a.length > 2) {
            val stripped = a[2].lowercaseChar() + a.substring(3)
            if (stripped == b) return true
        }
        if (b.startsWith("is") && b.length > 2) {
            val stripped = b[2].lowercaseChar() + b.substring(3)
            if (stripped == a) return true
        }
        return false
    }
}
