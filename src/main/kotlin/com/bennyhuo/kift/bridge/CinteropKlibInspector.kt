package com.bennyhuo.kift.bridge

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiPolyVariantReference
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeAlias
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Identifies declarations originating from Kotlin/Native cinterop `.klib` artifacts
 * and maps their Kotlin names back to Objective-C / Swift / C symbols.
 */
object CinteropKlibInspector {
    private const val PROTOCOL_SUFFIX = "Protocol"
    private const val PROTOCOL_META_SUFFIX = "ProtocolMeta"
    private const val META_SUFFIX = "Meta"

    private val CINTEROP_ANNOTATIONS = setOf(
        "ExternalObjCClass",
        "ObjCMethod",
        "ObjCFactory",
        "ObjCConstructor",
        "CCall",
        "CStruct"
    )

    private val ARCHIVE_CACHE = ConcurrentHashMap<Path, Boolean>()

    enum class NativeSymbolKind {
        OBJC_PROTOCOL,
        OBJC_CLASS,
        C_SYMBOL
    }

    data class CinteropTarget(
        val nativeName: String,
        val kind: NativeSymbolKind,
        val packageFqName: String,
        val memberName: String?,
        val objcSelector: String?
    )

    fun inspectAt(source: PsiElement?, offset: Int): CinteropTarget? {
        if (source == null) return null

        val decl = PsiTreeUtil.getParentOfType(source, KtNamedDeclaration::class.java, false)
        if (decl != null && decl.nameIdentifier?.textRange?.containsOffset(offset) == true) {
            inspectDeclaration(decl)?.let { return it }
        }

        val reference = PsiTreeUtil.getParentOfType(source, KtNameReferenceExpression::class.java, false)
            ?: return null
        for (psiRef in reference.references) {
            psiRef.resolve()?.let { resolved ->
                inspectDeclaration(resolved)?.let { return it }
            }
            if (psiRef is PsiPolyVariantReference) {
                for (rr in psiRef.multiResolve(false)) {
                    inspectDeclaration(rr.element)?.let { return it }
                }
            }
        }
        return null
    }

    fun inspectDeclaration(resolvedInput: PsiElement?): CinteropTarget? {
        var resolved = resolvedInput ?: return null
        if (resolved is KtConstructor<*> && resolved.getContainingClassOrObject() is KtClass) {
            resolved = resolved.getContainingClassOrObject()
        }
        val decl = resolved as? KtNamedDeclaration ?: return null

        val ktFile = decl.containingKtFile
        val pkg = ktFile.packageFqName.asString()

        val enclosingClass = PsiTreeUtil.getParentOfType(decl, KtClassOrObject::class.java, true)
        val ownerClass = when {
            enclosingClass is KtClass -> enclosingClass
            enclosingClass is KtObjectDeclaration && enclosingClass.isCompanion() ->
                PsiTreeUtil.getParentOfType(enclosingClass, KtClass::class.java, true)
            else -> null
        }
        val isCinterop = isCinteropVirtualFile(ktFile.virtualFile) ||
            pkg.startsWith("platform.") ||
            pkg.startsWith("objcnames.") ||
            hasCinteropAnnotation(decl) ||
            hasCinteropAnnotation(enclosingClass) ||
            hasCinteropAnnotation(ownerClass)
        if (!isCinterop) return null

        return when (decl) {
            is KtClass -> inspectClass(decl, pkg)
            is KtObjectDeclaration -> {
                if (decl.isCompanion()) {
                    ownerClass?.let { inspectClass(it, pkg) }
                } else {
                    val name = decl.name
                    if (name.isNullOrEmpty()) null else classifyTypeName(name, false, pkg)
                }
            }
            is KtTypeAlias -> {
                val name = decl.name
                if (name.isNullOrEmpty()) null else CinteropTarget(name, NativeSymbolKind.C_SYMBOL, pkg, null, null)
            }
            is KtNamedFunction, is KtProperty -> {
                val memberName = decl.name
                if (memberName.isNullOrEmpty()) return null
                if (ownerClass != null) {
                    val ownerTarget = inspectClass(ownerClass, pkg) ?: return null
                    val selector = extractObjCSelector(decl)
                    CinteropTarget(ownerTarget.nativeName, ownerTarget.kind, pkg, memberName, selector)
                } else {
                    CinteropTarget(memberName, NativeSymbolKind.C_SYMBOL, pkg, null, null)
                }
            }
            else -> null
        }
    }

    internal fun classifyTypeName(name: String, isInterface: Boolean, pkg: String): CinteropTarget {
        if (isInterface) {
            if (name.endsWith(PROTOCOL_META_SUFFIX) && name.length > PROTOCOL_META_SUFFIX.length) {
                return CinteropTarget(
                    name.removeSuffix(PROTOCOL_META_SUFFIX),
                    NativeSymbolKind.OBJC_PROTOCOL, pkg, null, null
                )
            }
            if (name.endsWith(PROTOCOL_SUFFIX) && name.length > PROTOCOL_SUFFIX.length) {
                return CinteropTarget(
                    name.removeSuffix(PROTOCOL_SUFFIX),
                    NativeSymbolKind.OBJC_PROTOCOL, pkg, null, null
                )
            }
            if (name.endsWith(META_SUFFIX) && name.length > META_SUFFIX.length) {
                return CinteropTarget(
                    name.removeSuffix(META_SUFFIX),
                    NativeSymbolKind.OBJC_CLASS, pkg, null, null
                )
            }
            return CinteropTarget(name, NativeSymbolKind.OBJC_PROTOCOL, pkg, null, null)
        }
        return CinteropTarget(name, NativeSymbolKind.OBJC_CLASS, pkg, null, null)
    }

    private fun inspectClass(ktClass: KtClass, pkg: String): CinteropTarget? {
        val name = ktClass.name
        return if (name.isNullOrEmpty()) null else classifyTypeName(name, ktClass.isInterface(), pkg)
    }

    fun isCinteropVirtualFile(vf: VirtualFile?): Boolean = vf != null && isCinteropKlibPath(vf.path)

    fun isCinteropKlibPath(vfsPath: String?): Boolean {
        if (vfsPath.isNullOrEmpty()) return false
        val bang = vfsPath.indexOf("!/")
        var target = if (bang >= 0) vfsPath.substring(0, bang) else vfsPath
        val linkdataIdx = target.replace('\\', '/').indexOf("/default/linkdata")
        if (bang < 0 && linkdataIdx > 0) {
            target = target.substring(0, linkdataIdx)
        }
        return try {
            isCinteropKlibArchive(Path.of(target))
        } catch (_: InvalidPathException) {
            false
        }
    }

    fun isCinteropKlibArchive(klibPath: Path?): Boolean {
        if (klibPath == null) return false
        val normalized = klibPath.toAbsolutePath().normalize()
        return ARCHIVE_CACHE.computeIfAbsent(normalized) { detectCinteropKlib(it) }
    }

    private fun detectCinteropKlib(klibPath: Path): Boolean {
        if (Files.isRegularFile(klibPath)) {
            try {
                ZipFile(klibPath.toFile()).use { zip ->
                    for (entryName in listOf("default/manifest", "manifest")) {
                        val entry = zip.getEntry(entryName) ?: continue
                        zip.getInputStream(entry).use { input ->
                            return hasInteropTrue(String(input.readAllBytes(), StandardCharsets.UTF_8))
                        }
                    }
                }
            } catch (_: IOException) {
                // Fall back to filename heuristic below.
            }
            return hasCinteropFilename(klibPath)
        }
        if (Files.isDirectory(klibPath)) {
            for (rel in listOf("default/manifest", "manifest")) {
                val manifestPath = klibPath.resolve(rel)
                if (Files.isRegularFile(manifestPath)) {
                    try {
                        return hasInteropTrue(Files.readString(manifestPath, StandardCharsets.UTF_8))
                    } catch (_: IOException) {
                    }
                }
            }
            return hasCinteropFilename(klibPath)
        }
        return false
    }

    private fun hasInteropTrue(manifestText: String): Boolean =
        manifestText.lineSequence().any { it.trim() == "interop=true" }

    private fun hasCinteropFilename(path: Path): Boolean {
        val lower = path.fileName?.toString()?.lowercase(Locale.ROOT) ?: return false
        return "-cinterop-" in lower || lower.endsWith("cinterop.klib")
    }

    private fun hasCinteropAnnotation(annotated: KtAnnotated?): Boolean {
        if (annotated == null) return false
        return annotated.annotationEntries.any { entry ->
            val shortName = entry.shortName
            shortName != null && shortName.asString() in CINTEROP_ANNOTATIONS
        }
    }

    internal fun extractObjCSelector(decl: KtNamedDeclaration): String? {
        extractSelectorFromAnnotations(decl)?.let { return it }
        if (decl is KtProperty) {
            decl.getter?.let { return extractSelectorFromAnnotations(it) }
        }
        return null
    }

    internal fun extractObjCSetterSelector(decl: KtNamedDeclaration): String? {
        if (decl is KtProperty) {
            return decl.setter?.let { extractSelectorFromAnnotations(it) }
        }
        return null
    }

    private fun extractSelectorFromAnnotations(annotated: KtAnnotated): String? {
        for (entry in annotated.annotationEntries) {
            val name = entry.shortName?.asString() ?: continue
            if (name != "ObjCMethod" && name != "ObjCFactory" && name != "ObjCConstructor") continue
            val args = entry.valueArguments
            for (i in args.indices) {
                val arg = args[i]
                val argName = arg.getArgumentName()?.asName?.asString()
                val isSelectorArg = if (argName != null) {
                    argName == "selector" || argName == "initSelector"
                } else {
                    i == 0
                }
                val argExpr = arg.getArgumentExpression()
                if (!isSelectorArg || argExpr == null) continue
                val raw = argExpr.text.trim()
                if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"") && '$' !in raw) {
                    return raw.substring(1, raw.length - 1)
                }
            }
        }
        return null
    }
}
