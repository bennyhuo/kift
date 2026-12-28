package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.lsp.SourceKitLspNavigation
import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.FakePsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import javax.swing.Icon
import kotlin.math.max
import kotlin.math.min

/**
 * Bidirectional Goto Declaration bridge between Kotlin/Native (KMP) and Swift / Objective-C.
 * Handles Kotlin-to-Apple navigation directly and provides KMP header/bridge resolution helpers
 * consumed by [com.bennyhuo.kift.lsp.SourceKitLspImplicitReferenceProvider].
 */
class KmpBridgeNavigation : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(source: PsiElement?, offset: Int, editor: Editor?): Array<PsiElement>? {
        if (source == null || DumbService.isDumb(source.project)) return null
        val file = source.containingFile ?: return null
        val vf = file.virtualFile ?: return null

        if (vf.extension == "kt") {
            return resolveKotlinToApple(file, source, offset)
        }
        // Swift and Objective-C navigation is unified under `SourceKitLspImplicitReferenceProvider`
        // so Cmd-hover hyperlinks and Cmd-click share one cached `sourcekit-lsp` query.
        return null
    }

    private data class AppleHit(val psiFile: PsiFile, val offset: Int, val swift: Boolean)

    internal data class CinteropCandidateRank(
        val generatedCopy: Boolean,
        val inImportedWorkspace: Boolean,
        val vcsIgnored: Boolean,
        val sameGradleRoot: Boolean,
        val objcImpl: Boolean,
        val path: String,
        val offset: Int
    )

    class SourceTarget(
        private val file: PsiFile,
        symbol: String?,
        offset: Int
    ) : FakePsiElement() {
        private val symbol: String = symbol ?: ""
        private val offset: Int = max(0, offset)

        override fun getParent(): PsiElement = file

        override fun getName(): String = symbol

        override fun getTextOffset(): Int = offset

        override fun getTextRange(): TextRange {
            val maxLen = file.textLength
            val start = min(offset, maxLen)
            val end = min(start + max(1, symbol.length), maxLen)
            return TextRange.create(start, max(start, end))
        }

        override fun getPresentation(): ItemPresentation = object : ItemPresentation {
            override fun getPresentableText(): String = symbol

            override fun getLocationString(): String = this@SourceTarget.locationString

            override fun getIcon(unused: Boolean): Icon? = file.fileType.icon
        }

        internal fun relativePath(): String {
            val vf = file.virtualFile
            val project = file.project
            val contentRoot = ProjectFileIndex.getInstance(project).getContentRootForFile(vf)
            val basePath = project.basePath
            val relativeTo = when {
                contentRoot != null && contentRoot.path != basePath -> contentRoot.parent
                contentRoot == null && basePath != null -> LocalFileSystem.getInstance().findFileByPath(basePath)
                else -> contentRoot
            }
            val path = relativeTo?.let { VfsUtilCore.getRelativePath(vf, it) }
            return path ?: vf.name
        }

        override fun getLocationString(): String {
            val path = relativePath()
            val document = FileDocumentManager.getInstance().getDocument(file.virtualFile) ?: return path
            val line = document.getLineNumber(min(offset, document.textLength)) + 1
            return "$path:$line"
        }

        override fun canNavigate(): Boolean = file.isValid

        override fun canNavigateToSource(): Boolean = canNavigate()

        override fun navigate(focus: Boolean) {
            OpenFileDescriptor(file.project, file.virtualFile, offset).navigate(focus)
        }
    }

    companion object {
        /**
         * Resolves navigation originating directly inside a Kotlin/Native-generated umbrella header.
         */
        fun resolveInsideKmpHeader(file: PsiFile, offset: Int): Array<PsiElement>? {
            val vf = file.virtualFile ?: return null
            if (!vf.isInLocalFileSystem) return null
            val text = file.viewProvider.contents
            try {
                val currentPath = vf.toNioPath()
                val headerInfo = KmpHeaderResolver.inspectHeader(currentPath)
                if (headerInfo.isKmpHeader) {
                    val line = offsetToLine(vf, text, offset)
                    val headerTarget = KmpHeaderResolver.parseTargetAtLine(text, line, headerInfo.classPrefix)
                    if (headerTarget != null) {
                        return resolveHeaderTargetToKotlin(file.project, headerTarget, headerInfo.classPrefix)
                    }
                }
            } catch (_: UnsupportedOperationException) {
            }
            return null
        }

        /**
         * Redirects `sourcekit-lsp` locations pointing into a KMP framework header back to Gradle Kotlin sources,
         * filtering out stale line-drifted candidates that do not match [sourceWord] / [swiftContext].
         */
        fun redirectLspLocationsToKotlin(
            project: Project,
            lspLocations: List<SourceKitLspNavigation.LspTargetLocation>,
            sourceWord: String? = null,
            swiftContext: SourceScanner.SwiftCaretContext? = null
        ): Array<PsiElement>? {
            val matchedTargets = resolveHeaderTargetsForLocations(lspLocations, sourceWord, swiftContext)
            if (matchedTargets.isEmpty()) return null

            val redirected = LinkedHashSet<PsiElement>()
            for ((target, classPrefix) in matchedTargets) {
                resolveHeaderTargetToKotlin(project, target, classPrefix)?.let {
                    redirected.addAll(it)
                }
            }
            return if (redirected.isEmpty()) null else preferGradleKotlinTargets(project, redirected.toList())
        }

        internal fun resolveHeaderTargetsForLocations(
            lspLocations: List<SourceKitLspNavigation.LspTargetLocation>,
            sourceWord: String?,
            swiftContext: SourceScanner.SwiftCaretContext?
        ): List<Pair<KmpHeaderResolver.HeaderTarget, String>> {
            if (lspLocations.isEmpty()) return emptyList()

            val linesByHeader = LinkedHashMap<Path, Pair<KmpHeaderResolver.HeaderInfo, LinkedHashSet<Int>>>()
            for (loc in lspLocations) {
                val normalizedPath = loc.targetPath.toAbsolutePath().normalize()
                val headerInfo = linesByHeader[normalizedPath]?.first ?: KmpHeaderResolver.inspectHeader(normalizedPath)
                if (!headerInfo.isKmpHeader) continue
                linesByHeader.getOrPut(normalizedPath) { headerInfo to LinkedHashSet() }
                    .second.add(loc.zeroBasedLine)
            }
            if (linesByHeader.isEmpty()) return emptyList()

            val loadedHeaders = ArrayList<Triple<KmpHeaderResolver.HeaderInfo, String, Set<Int>>>(linesByHeader.size)
            val matchedTargets = LinkedHashSet<Pair<KmpHeaderResolver.HeaderTarget, String>>()
            for ((path, entry) in linesByHeader) {
                val (headerInfo, lines) = entry
                val headerText = try {
                    Files.readString(path, StandardCharsets.UTF_8)
                } catch (_: IOException) {
                    continue
                }
                loadedHeaders.add(Triple(headerInfo, headerText, lines))
                for (line in lines) {
                    val target = KmpHeaderResolver.parseTargetAtLine(headerText, line, headerInfo.classPrefix)
                        ?: continue
                    if (KmpHeaderResolver.matchesSourceSymbol(target, sourceWord, swiftContext, headerInfo.classPrefix)) {
                        matchedTargets.add(target to headerInfo.classPrefix)
                    }
                }
            }

            // If all reported LSP lines drifted after header regeneration, recover the symbol by scanning the header.
            if (matchedTargets.isEmpty() && !sourceWord.isNullOrBlank()) {
                for ((headerInfo, headerText, hintLines) in loadedHeaders) {
                    val recovered = KmpHeaderResolver.findMatchingTargetsInHeader(
                        headerText = headerText,
                        sourceWord = sourceWord,
                        swiftContext = swiftContext,
                        classPrefix = headerInfo.classPrefix,
                        hintLines = hintLines
                    )
                    for (target in recovered) {
                        matchedTargets.add(target to headerInfo.classPrefix)
                    }
                }
            }

            return matchedTargets.toList()
        }

        /**
         * Fallback resolution in Swift files when `sourcekit-lsp` is unavailable or yields no definition.
         */
        fun resolveUnbuiltSwiftBridge(file: PsiFile, offset: Int): Array<PsiElement>? {
            val project = file.project
            val text = file.viewProvider.contents
            val ctx = SourceScanner.extractSwiftContextAt(text, offset)
            if (ctx == null || ctx.bridgeKind == null || ctx.owner == null) {
                return null
            }
            val prefixes = AppleWorkspaceService.getInstance(project).kmpFrameworkNames()
            val targets = kotlinBridgeTargets(
                project,
                ctx.bridgeKind,
                ctx.owner,
                ctx.identifier,
                ctx.callLabels,
                prefixes
            )
            if (!targets.isNullOrEmpty()) {
                if (ctx.identifierOffset == ctx.ownerOffset) {
                    return targets.mapNotNull { ownerTarget(it, ctx.bridgeKind) }
                        .distinct()
                        .toTypedArray()
                }
                @Suppress("UNCHECKED_CAST")
                return targets as Array<PsiElement>
            }
            return null
        }

        private fun resolveHeaderTargetToKotlin(
            project: Project,
            target: KmpHeaderResolver.HeaderTarget,
            classPrefix: String?
        ): Array<PsiElement>? {
            val prefixes = LinkedHashSet(AppleWorkspaceService.getInstance(project).kmpFrameworkNames())
            if (!classPrefix.isNullOrEmpty()) prefixes.add(classPrefix)

            val results = ArrayList<PsiElement>()
            when (target.kind) {
                KmpHeaderResolver.TargetKind.FILE_FACADE -> {
                    for (name in ownerCandidates(target, prefixes)) {
                        for (hit in KmpBridgeIndex.hits(project, "f:$name")) {
                            val kt = hit.file as? KtFile ?: continue
                            if (!kt.isCompiled) results.add(kt)
                        }
                    }
                }

                KmpHeaderResolver.TargetKind.PROTOCOL, KmpHeaderResolver.TargetKind.TYPE -> {
                    for (name in ownerCandidates(target, prefixes)) {
                        for (keyPrefix in listOf("t:", "k:", "o:")) {
                            for (hit in KmpBridgeIndex.hits(project, keyPrefix + name)) {
                                val kt = hit.file as? KtFile ?: continue
                                if (kt.isCompiled) continue
                                for (pos in hit.offsets) results.add(declarationAt(kt, pos, name))
                            }
                        }
                    }
                }

                KmpHeaderResolver.TargetKind.OBJECT_SINGLETON -> {
                    for (name in ownerCandidates(target, prefixes)) {
                        for (keyPrefix in listOf("k:", "o:")) {
                            for (hit in KmpBridgeIndex.hits(project, keyPrefix + name)) {
                                val kt = hit.file as? KtFile ?: continue
                                if (kt.isCompiled) continue
                                for (pos in hit.offsets) results.add(declarationAt(kt, pos, name))
                            }
                        }
                    }
                }

                KmpHeaderResolver.TargetKind.COMPANION_SINGLETON -> {
                    for (name in ownerCandidates(target, prefixes)) {
                        for (hit in KmpBridgeIndex.hits(project, "c:$name")) {
                            val kt = hit.file as? KtFile ?: continue
                            if (kt.isCompiled) continue
                            for (pos in hit.offsets) results.add(declarationAt(kt, pos, name))
                        }
                    }
                }

                KmpHeaderResolver.TargetKind.METHOD, KmpHeaderResolver.TargetKind.PROPERTY -> {
                    val memberName = target.memberName ?: ""
                    if (target.ownerIsFacade) {
                        for (owner in ownerCandidates(target, prefixes)) {
                            kotlinBridgeTargets(
                                project,
                                SourceScanner.BridgeKind.FILE_FACADE,
                                owner,
                                memberName,
                                target.swiftLabels,
                                prefixes
                            )?.let { results.addAll(it) }
                        }
                    } else {
                        val matchedMembers = ArrayList<KtNamedDeclaration>()
                        for (owner in ownerCandidates(target, prefixes)) {
                            for (keyPrefix in listOf("t:", "k:", "c:", "o:")) {
                                for (hit in KmpBridgeIndex.hits(project, keyPrefix + owner)) {
                                    val kt = hit.file as? KtFile ?: continue
                                    if (kt.isCompiled) continue
                                    for (pos in hit.offsets) {
                                        val cls = PsiTreeUtil.getParentOfType(
                                            kt.findElementAt(pos),
                                            KtClassOrObject::class.java,
                                            false
                                        ) ?: continue
                                        collectMemberMatches(cls.declarations, memberName, false, matchedMembers)
                                        if (target.isClassMethod && cls is KtClass) {
                                            for (companion in cls.companionObjects) {
                                                collectMemberMatches(
                                                    companion.declarations,
                                                    memberName,
                                                    false,
                                                    matchedMembers
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        results.addAll(narrowByCallLabels(matchedMembers, target.swiftLabels))
                    }
                }
            }
            return preferGradleKotlinTargets(project, results)
        }

        private fun ownerCandidates(
            target: KmpHeaderResolver.HeaderTarget,
            prefixes: Collection<String>
        ): Set<String> {
            val names = LinkedHashSet<String>()
            if (target.ownerKotlinName.isNotEmpty()) {
                names.addAll(KmpNameMapper.candidateKotlinNames(target.ownerKotlinName, prefixes))
            }
            val swiftName = target.ownerSwiftName
            if (!swiftName.isNullOrEmpty()) {
                names.addAll(KmpNameMapper.candidateKotlinNames(swiftName, prefixes))
            }
            if (target.ownerObjCName.isNotEmpty()) {
                names.addAll(KmpNameMapper.candidateKotlinNames(target.ownerObjCName, prefixes))
            }
            return names
        }

        private fun declarationAt(file: KtFile, offset: Int, fallbackName: String): PsiElement {
            val cls = PsiTreeUtil.getParentOfType(file.findElementAt(offset), KtClassOrObject::class.java, false)
            return cls ?: SourceTarget(file, fallbackName, offset)
        }

        private fun resolveKotlinToApple(file: PsiFile, source: PsiElement, offset: Int): Array<PsiElement>? {
            val project = file.project

            // 1. Cinterop `.klib` / `@ExternalObjCClass` / `platform.*` symbol -> ObjC header or Swift `@objc` declaration.
            val cinteropTarget = CinteropKlibInspector.inspectAt(source, offset)
            if (cinteropTarget != null) {
                val resolved = resolveCinteropToApple(project, file, cinteropTarget)
                if (!resolved.isNullOrEmpty()) return resolved

                val sdkLoc = AppleSdkHeaderResolver.resolve(
                    cinteropTarget.packageFqName,
                    cinteropTarget.nativeName,
                    cinteropTarget.kind == CinteropKlibInspector.NativeSymbolKind.OBJC_PROTOCOL
                )
                if (sdkLoc != null) {
                    val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sdkLoc.path)
                    val header = vf?.let { PsiManager.getInstance(project).findFile(it) }
                    if (header != null) {
                        return arrayOf(SourceTarget(header, cinteropTarget.nativeName, sdkLoc.offset))
                    }
                }
                return null
            }

            // 2. Exported Kotlin function / property declaration -> Swift callers.
            val namedDecl = PsiTreeUtil.getParentOfType(source, KtNamedDeclaration::class.java, false)
            val nameId = namedDecl?.nameIdentifier
            if ((namedDecl is KtNamedFunction || namedDecl is KtProperty) &&
                nameId != null &&
                nameId.textRange.containsOffset(offset)
            ) {
                val scope = GlobalSearchScope.allScope(project)
                val usages = KmpBridgeUsages.find(namedDecl, scope)
                if (usages.isNotEmpty()) {
                    return usages.map<KmpBridgeUsages.SwiftBridgeReference, PsiElement> { ref ->
                        SourceTarget(ref.element, namedDecl.name ?: "", ref.rangeInElement.startOffset)
                    }.toTypedArray()
                }
            }

            // 3. Unresolved Kotlin call -> Swift `@_cdecl` / `@cdecl` export.
            val refExpr = PsiTreeUtil.getParentOfType(source, KtNameReferenceExpression::class.java, false)
            val call = refExpr?.parent as? KtCallExpression
            if (refExpr != null && call != null && call.calleeExpression === refExpr) {
                for (psiRef in refExpr.references) {
                    val resolved = psiRef.resolve()
                    val targetKt = resolved?.containingFile as? KtFile
                    if (targetKt != null && !targetKt.isCompiled) {
                        return null
                    }
                }
                val exports = ArrayList<PsiElement>()
                for (hit in KmpBridgeIndex.hits(project, "c:${refExpr.getReferencedName()}")) {
                    for (pos in hit.offsets) {
                        exports.add(SourceTarget(hit.file, refExpr.getReferencedName(), pos))
                    }
                }
                return targetsOrNull(exports)
            }
            return null
        }

        fun kotlinBridgeTargets(
            project: Project,
            kind: SourceScanner.BridgeKind,
            externalOwner: String,
            memberName: String,
            callLabels: List<String>?,
            prefixes: Collection<String>
        ): Array<KtNamedDeclaration>? {
            val results = ArrayList<KtNamedDeclaration>()
            val ownerCandidates = KmpNameMapper.candidateKotlinNames(externalOwner, prefixes)
            val keyPrefix = when (kind) {
                SourceScanner.BridgeKind.SHARED_OBJECT -> "k:"
                SourceScanner.BridgeKind.COMPANION -> "c:"
                SourceScanner.BridgeKind.FILE_FACADE -> "f:"
            }

            for (owner in ownerCandidates) {
                for (hit in KmpBridgeIndex.hits(project, keyPrefix + owner)) {
                    val kotlin = hit.file as? KtFile ?: continue
                    if (kotlin.isCompiled) continue
                    if (kind == SourceScanner.BridgeKind.FILE_FACADE) {
                        collectMemberMatches(kotlin.declarations, memberName, true, results)
                    } else {
                        for (offset in hit.offsets) {
                            val obj = PsiTreeUtil.getParentOfType(
                                kotlin.findElementAt(offset),
                                KtObjectDeclaration::class.java,
                                false
                            ) ?: continue
                            collectMemberMatches(obj.declarations, memberName, false, results)
                        }
                    }
                }
            }

            val preferred = filterPreferredKotlinDeclarations(project, results)
            val narrowed = narrowByCallLabels(preferred, callLabels)
            return if (narrowed.isEmpty()) null else narrowed
        }

        private fun filterPreferredKotlinDeclarations(
            project: Project,
            declarations: List<KtNamedDeclaration>
        ): List<KtNamedDeclaration> {
            if (declarations.size <= 1) return declarations
            val service = AppleWorkspaceService.getInstance(project)
            val primary = declarations.filter { decl ->
                val vf = decl.containingFile?.virtualFile
                vf == null || service.findOwner(vf) == null
            }
            return primary.ifEmpty { declarations }
        }

        private fun preferGradleKotlinTargets(project: Project, targets: List<PsiElement>?): Array<PsiElement>? {
            if (targets.isNullOrEmpty()) return null
            val service = AppleWorkspaceService.getInstance(project)
            val primary = targets.filter { target ->
                val vf = target.containingFile?.virtualFile
                vf == null || service.findOwner(vf) == null
            }
            val chosen = primary.ifEmpty { targets }
            return LinkedHashSet(chosen).toTypedArray()
        }

        private fun narrowByCallLabels(
            results: List<KtNamedDeclaration>,
            callLabels: List<String>?
        ): Array<KtNamedDeclaration> {
            if (results.size > 1 && callLabels != null) {
                val narrowed = results.filter { decl ->
                    if (decl !is KtNamedFunction) return@filter true
                    val names = ArrayList<String>()
                    val defaults = ArrayList<Boolean>()
                    val varargs = ArrayList<Boolean>()
                    for (p in decl.valueParameters) {
                        names.add(p.name ?: "_")
                        defaults.add(p.hasDefaultValue())
                        varargs.add(p.isVarArg)
                    }
                    KmpNameMapper.acceptsCallLabels(names, defaults, varargs, callLabels)
                }
                if (narrowed.isNotEmpty()) return narrowed.toTypedArray()
            }
            return results.toTypedArray()
        }

        private fun collectMemberMatches(
            declarations: List<KtDeclaration>,
            memberName: String,
            topLevelOnly: Boolean,
            out: MutableList<KtNamedDeclaration>
        ) {
            for (decl in declarations) {
                if (!isExported(decl)) continue
                when (decl) {
                    is KtNamedFunction -> {
                        if (topLevelOnly && !decl.isTopLevel) continue
                        if (matchesKotlinNameOrObjCName(decl, memberName)) out.add(decl)
                    }

                    is KtProperty -> {
                        if (topLevelOnly && !decl.isTopLevel) continue
                        if (matchesKotlinNameOrObjCName(decl, memberName)) out.add(decl)
                    }
                }
            }
        }

        private fun matchesKotlinNameOrObjCName(decl: KtNamedDeclaration, expected: String): Boolean {
            if (expected == decl.name) return true
            return expected in KmpBridgeIndex.extractObjCNames(decl)
        }

        private fun ownerTarget(member: KtNamedDeclaration, kind: SourceScanner.BridgeKind): PsiElement? =
            when (kind) {
                SourceScanner.BridgeKind.FILE_FACADE -> member.containingFile
                SourceScanner.BridgeKind.SHARED_OBJECT,
                SourceScanner.BridgeKind.COMPANION -> PsiTreeUtil.getParentOfType(member, KtObjectDeclaration::class.java)
            }

        private fun offsetToLine(vf: VirtualFile, text: CharSequence, offset: Int): Int {
            val doc = FileDocumentManager.getInstance().getDocument(vf)
            if (doc != null) {
                return doc.getLineNumber(offset.coerceIn(0, doc.textLength))
            }
            var line = 0
            val clamped = min(offset, text.length)
            for (i in 0 until clamped) {
                if (text[i] == '\n') line++
            }
            return line
        }

        internal fun isExported(declaration: KtDeclaration): Boolean {
            val named = declaration as? KtNamedDeclaration ?: return false
            if (named.name == null) return false
            return !declaration.hasModifier(KtTokens.PRIVATE_KEYWORD) &&
                !declaration.hasModifier(KtTokens.PROTECTED_KEYWORD) &&
                !declaration.hasModifier(KtTokens.INTERNAL_KEYWORD)
        }

        internal fun memberObject(declaration: KtNamedDeclaration): KtObjectDeclaration? {
            val body = declaration.parent as? KtClassBody ?: return null
            return body.parent as? KtObjectDeclaration
        }

        private fun resolveCinteropToApple(
            project: Project,
            sourceFile: PsiFile,
            cinterop: CinteropKlibInspector.CinteropTarget
        ): Array<PsiElement>? {
            val keys = when (cinterop.kind) {
                CinteropKlibInspector.NativeSymbolKind.OBJC_PROTOCOL ->
                    listOf(KmpBridgeIndex.objcProtocolKey(cinterop.nativeName))

                CinteropKlibInspector.NativeSymbolKind.OBJC_CLASS -> listOf(
                    KmpBridgeIndex.objcClassKey(cinterop.nativeName),
                    KmpBridgeIndex.cSymbolKey(cinterop.nativeName)
                )

                CinteropKlibInspector.NativeSymbolKind.C_SYMBOL -> listOf(
                    KmpBridgeIndex.cSymbolKey(cinterop.nativeName),
                    KmpBridgeIndex.objcClassKey(cinterop.nativeName),
                    KmpBridgeIndex.objcProtocolKey(cinterop.nativeName)
                )
            }

            val hits = ArrayList<AppleHit>()
            for (key in keys) {
                for (hit in KmpBridgeIndex.hits(project, key)) {
                    val targetFile = hit.file
                    val vf = targetFile.virtualFile
                    val swift = vf != null && AppleWorkspaceModel.isSwiftExtension(vf.extension)
                    for (pos in hit.offsets) {
                        hits.add(AppleHit(targetFile, pos, swift))
                    }
                }
                if (hits.isNotEmpty()) break
            }

            if (hits.isEmpty()) {
                hits.addAll(searchImportedWorkspacesDirectly(project, cinterop))
            }
            if (hits.isEmpty()) return null

            val sourceGradleRoot = gradleRoot(sourceFile)
            val appleService = project.getService(AppleWorkspaceService::class.java)
            val fileIndex = ProjectFileIndex.getInstance(project)
            val rankedHits = rankAndFilterCinteropHits(hits) { hit ->
                val vf = hit.psiFile.virtualFile
                val path = vf.path
                CinteropCandidateRank(
                    generatedCopy = isGeneratedHeaderCopy(path),
                    inImportedWorkspace = appleService?.findOwner(vf) != null,
                    vcsIgnored = fileIndex.isUnderIgnored(vf) || fileIndex.isExcluded(vf),
                    sameGradleRoot = sourceGradleRoot != null && sourceGradleRoot == gradleRoot(hit.psiFile),
                    objcImpl = isObjCImplementation(vf.extension),
                    path = path,
                    offset = hit.offset
                )
            }

            val results = ArrayList<PsiElement>()
            val seen = HashSet<String>()
            for (hit in rankedHits) {
                val path = hit.psiFile.virtualFile.path
                var targetOffset = hit.offset
                var label = cinterop.nativeName
                if (cinterop.memberName != null) {
                    val memberOffset = SourceScanner.findMemberOffsetInTypeBlock(
                        hit.psiFile.viewProvider.contents,
                        hit.offset,
                        cinterop.objcSelector,
                        cinterop.memberName,
                        hit.swift
                    )
                    if (memberOffset >= 0) {
                        targetOffset = memberOffset
                        label = cinterop.memberName
                    }
                }
                if (seen.add("$path:$targetOffset")) {
                    results.add(SourceTarget(hit.psiFile, label, targetOffset))
                }
            }
            return if (results.isEmpty()) null else results.toTypedArray()
        }

        /**
         * Selects the highest-priority candidate tier for cinterop -> Apple navigation so
         * imported Apple workspace sources win over VCS-ignored or copied cinterop headers
         * (e.g. `dependencies/`) and generated `DerivedData` copies.
         */
        internal fun <T> rankAndFilterCinteropHits(
            hits: List<T>,
            rankOf: (T) -> CinteropCandidateRank
        ): List<T> {
            if (hits.isEmpty()) return emptyList()
            val ranked = hits.map { it to rankOf(it) }
            val tier0 = ranked.filter { (_, r) -> !r.generatedCopy && r.inImportedWorkspace && !r.vcsIgnored }
            val tier1 = if (tier0.isNotEmpty()) tier0 else ranked.filter { (_, r) -> !r.generatedCopy && !r.vcsIgnored }
            val tier2 = if (tier1.isNotEmpty()) tier1 else ranked.filter { (_, r) -> !r.generatedCopy }
            val chosen = tier2.ifEmpty { ranked }
            return chosen.sortedWith(
                compareBy<Pair<T, CinteropCandidateRank>> { !it.second.sameGradleRoot }
                    .thenBy { it.second.objcImpl }
                    .thenBy { it.second.path }
                    .thenBy { it.second.offset }
            ).map { it.first }
        }

        private fun searchImportedWorkspacesDirectly(
            project: Project,
            cinterop: CinteropKlibInspector.CinteropTarget
        ): List<AppleHit> {
            val service = project.getService(AppleWorkspaceService::class.java) ?: return emptyList()
            val snapshots = service.snapshots()
            if (snapshots.isEmpty()) return emptyList()

            val candidates = LinkedHashSet<Path>()
            for (snapshot in snapshots) {
                for (proj in snapshot.projects) {
                    for (target in proj.targets) {
                        for (p in target.cLikeFiles) {
                            val name = p.fileName?.toString()?.lowercase(Locale.ROOT) ?: ""
                            if (name.endsWith(".h")) candidates.add(p)
                        }
                        candidates.addAll(target.swiftFiles)
                    }
                }
            }
            if (candidates.isEmpty()) return emptyList()

            val needle = cinterop.nativeName.lowercase(Locale.ROOT)
            val ordered = candidates.sortedWith(
                compareBy<Path> {
                    val n = it.fileName?.toString()?.lowercase(Locale.ROOT) ?: ""
                    !n.contains(needle)
                }
                    .thenBy { isGeneratedHeaderCopy(it.toString()) }
                    .thenBy { it.toString() }
            )

            val fs = LocalFileSystem.getInstance()
            val psiManager = PsiManager.getInstance(project)
            val hits = ArrayList<AppleHit>()
            var foundRealSource = false

            for (path in ordered) {
                val pathStr = path.toString()
                if (foundRealSource && isGeneratedHeaderCopy(pathStr)) break
                if (!Files.isRegularFile(path)) continue
                val text = try {
                    Files.readString(path, StandardCharsets.UTF_8)
                } catch (_: IOException) {
                    continue
                }
                if (!text.contains(cinterop.nativeName)) continue

                val isSwift = pathStr.lowercase(Locale.ROOT).endsWith(".swift")
                val matchedOffsets = ArrayList<Int>()
                if (isSwift) {
                    for (decl in SourceScanner.extractSwiftObjCDeclarations(text)) {
                        if (cinterop.nativeName == decl.name) {
                            matchedOffsets.add(decl.offset)
                        }
                    }
                } else {
                    if (cinterop.kind != CinteropKlibInspector.NativeSymbolKind.C_SYMBOL) {
                        val wantedKind = if (cinterop.kind == CinteropKlibInspector.NativeSymbolKind.OBJC_PROTOCOL) {
                            SourceScanner.ObjCKind.PROTOCOL
                        } else {
                            SourceScanner.ObjCKind.CLASS
                        }
                        for (decl in SourceScanner.extractObjCDeclarations(text)) {
                            if (decl.kind == wantedKind && cinterop.nativeName == decl.name) {
                                matchedOffsets.add(decl.offset)
                            }
                        }
                    }
                    if (matchedOffsets.isEmpty()) {
                        for (sym in SourceScanner.extractCSymbolDeclarations(text)) {
                            if (cinterop.nativeName == sym.name) {
                                matchedOffsets.add(sym.offset)
                            }
                        }
                    }
                }
                if (matchedOffsets.isEmpty()) continue

                val vf = fs.findFileByNioFile(path) ?: fs.refreshAndFindFileByNioFile(path) ?: continue
                val psiFile = psiManager.findFile(vf) ?: continue

                for (off in matchedOffsets) {
                    hits.add(AppleHit(psiFile, off, isSwift))
                }
                if (!isGeneratedHeaderCopy(pathStr)) {
                    foundRealSource = true
                }
            }
            return hits
        }

        private fun isGeneratedHeaderCopy(path: String): Boolean =
            path.contains("/DerivedData/") || path.contains("/Pods/Headers/") || path.contains("/.build/")

        private fun isObjCImplementation(ext: String?): Boolean =
            ext.equals("m", ignoreCase = true) || ext.equals("mm", ignoreCase = true)

        private fun gradleRoot(file: PsiFile): VirtualFile? {
            val vf = file.virtualFile ?: return null
            var dir: VirtualFile? = vf.parent
            while (dir != null) {
                if (dir.findChild("build.gradle.kts") != null || dir.findChild("build.gradle") != null) {
                    return dir
                }
                dir = dir.parent
            }
            return null
        }

        private fun targetsOrNull(results: List<PsiElement>?): Array<PsiElement>? =
            if (results.isNullOrEmpty()) null else results.toTypedArray()
    }
}
