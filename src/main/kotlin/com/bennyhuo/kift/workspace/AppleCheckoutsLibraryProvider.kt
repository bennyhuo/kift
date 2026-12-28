package com.bennyhuo.kift.workspace

import com.intellij.icons.AllIcons
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.RootsChangeRescanningInfo
import com.intellij.openapi.roots.AdditionalLibraryRootsProvider
import com.intellij.openapi.roots.SyntheticLibrary
import com.intellij.openapi.roots.ex.ProjectRootManagerEx
import com.intellij.openapi.util.EmptyRunnable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path
import javax.swing.Icon

/**
 * Exposes resolved SwiftPM remote package checkouts as an IDE External Library (`SyntheticLibrary`)
 * without cluttering the main project module tree.
 */
class AppleCheckoutsLibraryProvider : AdditionalLibraryRootsProvider() {
    override fun getAdditionalProjectLibraries(project: Project): Collection<SyntheticLibrary> {
        val service = AppleWorkspaceService.getInstance(project)
        val checkoutVfs = resolveRoots(service.checkoutRoots())
        if (checkoutVfs.isEmpty()) return emptyList()
        return listOf(CheckoutsLibrary(checkoutVfs))
    }

    override fun getRootsToWatch(project: Project): Collection<VirtualFile> {
        val service = AppleWorkspaceService.getInstance(project)
        return resolveRoots(service.checkoutRoots())
    }

    private fun resolveRoots(paths: Collection<Path>): List<VirtualFile> {
        if (paths.isEmpty()) return emptyList()
        val fs = LocalFileSystem.getInstance()
        return paths.mapNotNull { path ->
            val vf = fs.findFileByNioFile(path) ?: fs.refreshAndFindFileByNioFile(path)
            if (vf != null && vf.isDirectory && vf.isValid) vf else null
        }
    }

    private class CheckoutsLibrary(sourceRoots: List<VirtualFile>) :
        SyntheticLibrary("kift-apple-checkouts", EXCLUDE_CACHE_AND_GIT), ItemPresentation {
        private val roots = sourceRoots.toList()

        override fun getSourceRoots(): Collection<VirtualFile> = roots

        override fun equals(other: Any?): Boolean =
            other is CheckoutsLibrary && roots == other.roots

        override fun hashCode(): Int = roots.hashCode()

        override fun getPresentableText(): String = "Apple SwiftPM Checkouts"

        override fun getIcon(unused: Boolean): Icon = AllIcons.Nodes.PpLibFolder
    }

    companion object {
        private val EXCLUDE_CACHE_AND_GIT = SyntheticLibrary.ExcludeFileCondition { isDir, filename, _, _, _ ->
            isDir && (filename == ".git" || filename == ".build" || filename == "DerivedData")
        }

        fun refreshRoots(project: Project) {
            WriteAction.run<RuntimeException> {
                ProjectRootManagerEx.getInstanceEx(project)
                    .makeRootsChange(EmptyRunnable.getInstance(), RootsChangeRescanningInfo.RESCAN_DEPENDENCIES_IF_NEEDED)
            }
        }
    }
}
