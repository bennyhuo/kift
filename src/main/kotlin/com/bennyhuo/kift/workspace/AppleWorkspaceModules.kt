package com.bennyhuo.kift.workspace

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Mounts external Apple workspace directories as non-overlapping IntelliJ modules.
 * In-repo directories already owned by Gradle/Android modules are left untouched,
 * and only build/cache directories (never individual files) are excluded.
 */
object AppleWorkspaceModules {
    private val EXCLUDED_DIR_NAMES = setOf("build", ".build", "DerivedData", ".git", ".swiftpm")

    fun sync(
        project: Project,
        snapshots: List<AppleWorkspaceModel.WorkspaceSnapshot>,
        knownModules: Map<String, String>
    ): Map<String, String> {
        val updatedModules = linkedMapOf<String, String>()
        val activeEntries = snapshots.mapTo(hashSetOf()) { it.entry.toString() }

        WriteAction.run<RuntimeException> {
            val manager = ModuleManager.getInstance(project)
            for ((entryPath, moduleName) in knownModules) {
                if (entryPath !in activeEntries) {
                    manager.findModuleByName(moduleName)?.let { disposeModuleAndIml(manager, it) }
                }
            }
            for (snapshot in snapshots) {
                val key = snapshot.entry.toString()
                val existingName = knownModules[key]
                val moduleName = syncSingleLocked(project, manager, snapshot, existingName)
                if (moduleName != null) {
                    updatedModules[key] = moduleName
                }
            }
        }
        return updatedModules.toMap()
    }

    fun unregister(project: Project, moduleName: String?) {
        if (moduleName.isNullOrEmpty()) return
        WriteAction.run<RuntimeException> {
            val manager = ModuleManager.getInstance(project)
            manager.findModuleByName(moduleName)?.let { disposeModuleAndIml(manager, it) }
        }
    }

    internal fun planContentRoots(
        candidateRoots: Collection<Path>?,
        occupiedRoots: Collection<Path>?
    ): Map<Path, Set<Path>> {
        val normalizedOccupied = occupiedRoots.orEmpty()
            .mapTo(linkedSetOf()) { it.toAbsolutePath().normalize() }
        val uniqueCandidates = candidateRoots.orEmpty()
            .mapTo(linkedSetOf()) { it.toAbsolutePath().normalize() }
        val sorted = uniqueCandidates.sortedWith(compareBy<Path> { it.nameCount }.thenBy { it.toString() })

        val collapsed = mutableListOf<Path>()
        for (candidate in sorted) {
            val coveredByCandidate = collapsed.any { candidate.startsWith(it) }
            val coveredByOccupied = normalizedOccupied.any { candidate.startsWith(it) }
            if (!coveredByCandidate && !coveredByOccupied) {
                collapsed.add(candidate)
            }
        }

        val planned = linkedMapOf<Path, Set<Path>>()
        for (root in collapsed) {
            val excluded = normalizedOccupied
                .filterTo(linkedSetOf()) { occupied -> occupied.startsWith(root) && occupied != root }
            planned[root] = excluded.toSet()
        }
        return planned.toMap()
    }

    private fun syncSingleLocked(
        project: Project,
        manager: ModuleManager,
        snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        existingName: String?
    ): String? {
        val existing = existingName?.let { manager.findModuleByName(it) }

        val foreignRoots = mutableListOf<VirtualFile>()
        val occupiedPaths = mutableListOf<Path>()
        for (other in manager.modules) {
            if (other == existing) continue
            for (root in ModuleRootManager.getInstance(other).contentRoots) {
                foreignRoots.add(root)
                if (root.isInLocalFileSystem) {
                    try {
                        occupiedPaths.add(root.toNioPath().toAbsolutePath().normalize())
                    } catch (_: UnsupportedOperationException) {
                    }
                }
            }
        }

        val candidatePaths = linkedSetOf<Path>().apply {
            addAll(snapshot.mountRoots)
            addAll(snapshot.externalSourceRoots)
        }
        val planned = planContentRoots(candidatePaths, occupiedPaths)

        val fs = LocalFileSystem.getInstance()
        val desiredRoots = linkedMapOf<VirtualFile, Set<VirtualFile>>()
        for (mountPath in planned.keys) {
            val dir = fs.findFileByNioFile(mountPath) ?: fs.refreshAndFindFileByNioFile(mountPath)
            if (dir == null || !dir.isDirectory || !dir.isValid) continue

            // Skip any directory already covered by an existing project or sibling companion module.
            if (isCoveredByExistingRoot(dir, foreignRoots)) continue

            desiredRoots[dir] = collectExcludedDirs(dir, foreignRoots)
        }

        if (desiredRoots.isEmpty()) {
            if (existing != null) disposeModuleAndIml(manager, existing)
            return null
        }

        val created = existing == null
        val module = existing ?: manager.newModule(moduleFile(project, manager, snapshot.entry), "EMPTY_MODULE")
        return try {
            if (!matchesCurrentModel(module, desiredRoots)) {
                ModuleRootModificationUtil.updateModel(module) { model ->
                    for (previous in model.contentEntries) {
                        model.removeContentEntry(previous)
                    }
                    for ((root, excludedDirs) in desiredRoots) {
                        val content = model.addContentEntry(root)
                        content.addSourceFolder(root, false)
                        for (excluded in excludedDirs) {
                            content.addExcludeFolder(excluded)
                        }
                    }
                }
            }
            module.name
        } catch (failure: RuntimeException) {
            if (created) disposeModuleAndIml(manager, module)
            throw failure
        }
    }

    private fun isCoveredByExistingRoot(candidate: VirtualFile, foreignRoots: List<VirtualFile>): Boolean =
        foreignRoots.any { existing -> existing == candidate || VfsUtilCore.isAncestor(existing, candidate, false) }

    private fun collectExcludedDirs(root: VirtualFile, foreignRoots: List<VirtualFile>): Set<VirtualFile> {
        val excluded = linkedSetOf<VirtualFile>()
        for (child in root.children) {
            if (!child.isDirectory) continue
            val name = child.name
            if (name in EXCLUDED_DIR_NAMES || name.endsWith(".xcarchive")) {
                excluded.add(child)
            }
        }
        for (foreign in foreignRoots) {
            if (VfsUtilCore.isAncestor(root, foreign, true)) {
                excluded.add(foreign)
            }
        }
        return excluded
    }

    private fun matchesCurrentModel(module: Module, desired: Map<VirtualFile, Set<VirtualFile>>): Boolean {
        val entries = ModuleRootManager.getInstance(module).contentEntries
        if (entries.size != desired.size) return false
        for (entry in entries) {
            val dir = entry.file ?: return false
            val expectedSet = desired[dir] ?: return false
            val currentExcludes = entry.excludeFolderUrls.toSet()
            val expectedExcludes = expectedSet.map { it.url }.toSet()
            if (currentExcludes != expectedExcludes) return false
        }
        return true
    }

    private fun disposeModuleAndIml(manager: ModuleManager, module: Module) {
        val imlPath = module.moduleFilePath
        manager.disposeModule(module)
        if (imlPath.isNotEmpty()) {
            try {
                val file = Path.of(imlPath)
                if (file.parent?.fileName?.toString() == ".idea") {
                    Files.deleteIfExists(file)
                }
            } catch (_: IOException) {
                // Best-effort cleanup of companion .iml file.
            }
        }
    }

    private fun moduleFile(project: Project, manager: ModuleManager, source: Path): Path {
        val basename = source.fileName.toString()
        val projectName = if (basename == "Package.swift") {
            source.parent.fileName.toString()
        } else {
            basename.replaceFirst(Regex("\\.(xcworkspace|xcodeproj)$"), "")
        }
        var name = projectName
        val folder = Path.of(requireNotNull(project.basePath)).resolve(".idea")
        var file = folder.resolve("$name.iml")
        var suffix = 2
        while (manager.findModuleByName(name) != null
            || manager.getUnloadedModuleDescription(name) != null
            || Files.exists(file)
        ) {
            name = "$projectName-$suffix"
            file = folder.resolve("$name.iml")
            suffix++
        }
        return file
    }
}
