package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.UseScopeEnlarger
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import java.nio.file.Path

/**
 * Expands IntelliJ's `useScope` for exported Kotlin declarations to include mounted Apple workspaces
 * so Kotlin K2 `GotoDeclarationOrUsage`, `Show Usages`, and `Find Usages` discover Swift call sites.
 */
class KmpAppleUseScopeEnlarger : UseScopeEnlarger() {
    override fun getAdditionalUseScope(element: PsiElement): SearchScope? {
        val decl = element as? KtNamedDeclaration ?: return null
        if (decl !is KtNamedFunction &&
            decl !is KtProperty &&
            decl !is KtClass &&
            decl !is KtObjectDeclaration
        ) {
            return null
        }
        val ktFile = decl.containingFile as? KtFile ?: return null
        if (ktFile.isCompiled) return null
        if (!KmpBridgeNavigation.isExported(decl)) return null

        val project = decl.project
        val service = project.getService(AppleWorkspaceService::class.java) ?: return null
        val snapshots = service.snapshots()
        if (snapshots.isEmpty()) return null

        val fs = LocalFileSystem.getInstance()
        val dirs = LinkedHashSet<VirtualFile>()
        for (snapshot in snapshots) {
            addDirs(fs, snapshot.mountRoots, dirs)
            addDirs(fs, snapshot.checkoutRoots, dirs)
        }
        if (dirs.isEmpty()) return null
        return GlobalSearchScopesCore.directoriesScope(project, true, *dirs.toTypedArray())
    }

    private fun addDirs(fs: LocalFileSystem, paths: Iterable<Path>, out: LinkedHashSet<VirtualFile>) {
        for (path in paths) {
            val vf = fs.findFileByNioFile(path)
            if (vf != null && vf.isDirectory && vf.isValid) {
                out.add(vf)
            }
        }
    }
}
