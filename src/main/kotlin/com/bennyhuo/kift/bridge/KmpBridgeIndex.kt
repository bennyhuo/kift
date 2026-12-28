package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.DataExternalizer
import com.intellij.util.io.DataInputOutputUtil
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import java.io.DataInput
import java.io.DataOutput

/**
 * Lightweight, zero-PSI-allocation index for KMP <-> Swift/Objective-C bridge symbols.
 */
class KmpBridgeIndex : FileBasedIndexExtension<String, List<Int>>() {
    data class Hit(val file: PsiFile, val offsets: List<Int>)

    override fun getName(): ID<String, List<Int>> = INDEX

    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE

    override fun getValueExternalizer(): DataExternalizer<List<Int>> = POSITIONS

    override fun getVersion(): Int = 3

    override fun dependsOnFileContent(): Boolean = true

    override fun getInputFilter(): FileBasedIndex.InputFilter = FileBasedIndex.InputFilter { file ->
        val ext = file.extension
        ext == "kt" ||
            AppleWorkspaceModel.isSwiftExtension(ext) ||
            AppleWorkspaceModel.isCLikeExtension(ext)
    }

    override fun getIndexer(): DataIndexer<String, List<Int>, FileContent> = DataIndexer { input ->
        val keys = HashMap<String, MutableList<Int>>()
        val ext = input.file.extension
        if (ext == "kt") {
            add(keys, "f:${KmpNameMapper.facadeName(input.fileName)}", 0)
            (input.psiFile as? KtFile)?.let { indexKotlin(it, keys) }
            return@DataIndexer keys
        }
        val content = input.contentAsText
        if (AppleWorkspaceModel.isSwiftExtension(ext)) {
            for (export in SourceScanner.extractSwiftExports(content)) {
                add(keys, "c:${export.name}", export.offset)
            }
            for (decl in SourceScanner.extractSwiftObjCDeclarations(content)) {
                when (decl.kind) {
                    SourceScanner.ObjCKind.PROTOCOL -> add(keys, objcProtocolKey(decl.name), decl.offset)
                    SourceScanner.ObjCKind.CLASS -> add(keys, objcClassKey(decl.name), decl.offset)
                    SourceScanner.ObjCKind.IMPLEMENTATION -> {}
                }
            }
            for (call in SourceScanner.extractSwiftBridgeCalls(content)) {
                add(keys, swiftUsageKey(call.kind, call.owner, call.member), call.memberOffset)
            }
        } else if (AppleWorkspaceModel.isCLikeExtension(ext)) {
            for (decl in SourceScanner.extractObjCDeclarations(content)) {
                when (decl.kind) {
                    SourceScanner.ObjCKind.PROTOCOL -> add(keys, objcProtocolKey(decl.name), decl.offset)
                    SourceScanner.ObjCKind.CLASS -> add(keys, objcClassKey(decl.name), decl.offset)
                    SourceScanner.ObjCKind.IMPLEMENTATION -> {
                        // Implementation blocks are resolved via interface or sourcekit-lsp.
                    }
                }
            }
            if (ext.equals("h", ignoreCase = true)) {
                for (sym in SourceScanner.extractCSymbolDeclarations(content)) {
                    add(keys, cSymbolKey(sym.name), sym.offset)
                }
            }
        }
        keys
    }

    companion object {
        @JvmField
        val INDEX: ID<String, List<Int>> = ID.create("com.bennyhuo.kift.kmpBridge")

        private val POSITIONS = object : DataExternalizer<List<Int>> {
            override fun save(output: DataOutput, offsets: List<Int>) {
                DataInputOutputUtil.writeINT(output, offsets.size)
                for (offset in offsets) {
                    DataInputOutputUtil.writeINT(output, offset)
                }
            }

            override fun read(input: DataInput): List<Int> {
                val count = DataInputOutputUtil.readINT(input)
                val offsets = ArrayList<Int>(count)
                repeat(count) {
                    offsets.add(DataInputOutputUtil.readINT(input))
                }
                return offsets
            }
        }

        private fun indexKotlin(kotlin: KtFile, keys: MutableMap<String, MutableList<Int>>) {
            for (declaration in PsiTreeUtil.findChildrenOfType(kotlin, KtDeclaration::class.java)) {
                if (declaration is KtEnumEntry || isNonExported(declaration)) continue
                when (declaration) {
                    is KtObjectDeclaration -> {
                        if (declaration.isCompanion()) {
                            val parentClass = PsiTreeUtil.getParentOfType(declaration, KtClassOrObject::class.java)
                            val parentExported = exportedTypeName(parentClass)
                            if (parentExported != null) {
                                add(keys, "c:$parentExported", declaration.textOffset)
                            }
                        } else {
                            val exported = exportedTypeName(declaration)
                            if (exported != null) {
                                add(keys, "k:$exported", declaration.textOffset)
                            }
                        }
                    }

                    is KtClass -> {
                        val exported = exportedTypeName(declaration)
                        if (exported != null) {
                            add(keys, "t:$exported", declaration.textOffset)
                        }
                    }
                }

                if (declaration is KtAnnotated) {
                    for (objCName in extractObjCNames(declaration)) {
                        add(keys, "o:$objCName", declaration.textOffset)
                    }
                }
            }
        }

        internal fun exportedTypeName(declaration: KtClassOrObject?): String? {
            if (declaration == null || declaration.isLocal || declaration.name == null) return null
            val parts = ArrayList<String>()
            var cur: PsiElement? = declaration
            while (cur != null && cur !is KtFile) {
                when (cur) {
                    is KtClassBody -> {}
                    is KtClassOrObject -> {
                        val name = cur.name
                        if (cur.isLocal || name == null) return null
                        parts.add(name)
                    }
                    else -> {
                        // Inside a function, property, or initializer -> local type, not exported.
                        return null
                    }
                }
                cur = cur.parent
            }
            parts.reverse()
            return parts.joinToString("")
        }

        internal fun extractObjCNames(annotated: KtAnnotated): List<String> {
            val names = ArrayList<String>()
            for (entry in annotated.annotationEntries) {
                val shortName = entry.shortName
                if (shortName == null || shortName.asString() != "ObjCName") continue
                for (arg in entry.valueArguments) {
                    val argExpr = arg.getArgumentExpression() ?: continue
                    val raw = argExpr.text.trim()
                    if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"") && !raw.contains("$")) {
                        names.add(raw.substring(1, raw.length - 1))
                    }
                }
            }
            return names
        }

        private fun isNonExported(declaration: KtDeclaration): Boolean =
            declaration.hasModifier(KtTokens.PRIVATE_KEYWORD) ||
                declaration.hasModifier(KtTokens.PROTECTED_KEYWORD) ||
                declaration.hasModifier(KtTokens.INTERNAL_KEYWORD)

        private fun add(keys: MutableMap<String, MutableList<Int>>, key: String, offset: Int) {
            keys.getOrPut(key) { ArrayList() }.add(offset)
        }

        fun swiftUsageKey(kind: SourceScanner.BridgeKind, owner: String, member: String): String {
            val prefix = when (kind) {
                SourceScanner.BridgeKind.SHARED_OBJECT -> "shared-use:"
                SourceScanner.BridgeKind.COMPANION -> "companion-use:"
                SourceScanner.BridgeKind.FILE_FACADE -> "u:"
            }
            return "$prefix$owner.$member"
        }

        fun objcProtocolKey(name: String): String = "objc-protocol:$name"

        fun objcClassKey(name: String): String = "objc-class:$name"

        fun cSymbolKey(name: String): String = "c-symbol:$name"

        fun hits(project: Project, key: String): List<Hit> {
            val indexed = LinkedHashMap<com.intellij.openapi.vfs.VirtualFile, List<Int>>()
            FileBasedIndex.getInstance().processValues(
                INDEX,
                key,
                null,
                { file, offsets ->
                    if (file.isInLocalFileSystem) {
                        indexed[file] = offsets
                    }
                    true
                },
                GlobalSearchScope.allScope(project)
            )

            val psiManager = PsiManager.getInstance(project)
            val matches = ArrayList<Hit>(indexed.size)
            indexed.forEach { (file, offsets) ->
                psiManager.findFile(file)?.let { matches.add(Hit(it, offsets)) }
            }
            return matches
        }
    }
}
