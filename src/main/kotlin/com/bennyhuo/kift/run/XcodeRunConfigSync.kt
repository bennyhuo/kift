package com.bennyhuo.kift.run

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import java.nio.file.Path

/**
 * Synchronizes `Xcode App (Kift)` and `Xcode Test (Kift)` Run Configurations for all active
 * Xcode workspaces/projects, including workspaces located outside the root KMP project directory.
 */
object XcodeRunConfigSync {
    fun syncActiveWorkspaces(project: Project, activeSnapshots: List<AppleWorkspaceModel.WorkspaceSnapshot>) {
        if (project.isDisposed) return
        val xcodeSnapshots = activeSnapshots.filter { it.kind != AppleWorkspaceModel.Kind.SWIFT_PACKAGE }
        val discoveredApps = xcodeSnapshots.map { snap ->
            snap to XcodeSchemeReader.selectAutoSyncSchemes(snap, XcodeSchemeReader.discoverRunnableSchemes(snap))
        }
        val discoveredTests = xcodeSnapshots.map { snap ->
            snap to XcodeSchemeReader.selectAutoSyncTestSchemes(snap, XcodeSchemeReader.discoverTestableSchemes(snap))
        }

        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val runManager = RunManager.getInstance(project)
            val appType = XcodeAppRunConfigurationType.getInstance()
            val appFactory = appType.configurationFactories.first()
            val testType = XcodeTestRunConfigurationType.getInstance()
            val testFactory = testType.configurationFactories.first()

            val activeEntries = xcodeSnapshots.mapTo(hashSetOf()) {
                AppleWorkspaceService.canonicalPath(it.entry)
            }

            val usedNames = runManager.allSettings.mapTo(hashSetOf()) { it.name }
            val existingAppKeys = hashSetOf<Pair<Path, String>>()
            val existingTestKeys = hashSetOf<Pair<Path, String>>()
            val stale = mutableListOf<RunnerAndConfigurationSettings>()

            // 1. Remove stale auto-managed app & test configurations for deactivated/removed workspaces.
            for (settings in runManager.getConfigurationSettingsList(appType)) {
                val cfg = settings.configuration as? XcodeAppRunConfiguration ?: continue
                val entry = AppleWorkspaceService.canonicalPath(cfg.resolveWorkspacePath())
                if (cfg.autoManaged && entry !in activeEntries) {
                    stale.add(settings)
                    usedNames.remove(settings.name)
                } else {
                    existingAppKeys.add(entry to cfg.scheme)
                    if (cfg.autoManaged && !cfg.hasStoredProductKind) {
                        val matched = discoveredApps.firstOrNull { (snap, _) ->
                            AppleWorkspaceService.canonicalPath(snap.entry) == entry
                        }?.second?.firstOrNull { it.name == cfg.scheme }
                        if (matched != null) {
                            cfg.productKind = matched.productKind
                        }
                    }
                }
            }
            for (settings in runManager.getConfigurationSettingsList(testType)) {
                val cfg = settings.configuration as? XcodeTestRunConfiguration ?: continue
                val entry = AppleWorkspaceService.canonicalPath(cfg.resolveWorkspacePath())
                if (cfg.autoManaged && entry !in activeEntries) {
                    stale.add(settings)
                    usedNames.remove(settings.name)
                } else {
                    existingTestKeys.add(entry to cfg.scheme)
                }
            }
            for (settings in stale) {
                runManager.removeConfiguration(settings)
            }

            // 2. Add missing auto-managed App configurations.
            var firstAddedApp: RunnerAndConfigurationSettings? = null
            for ((snap, schemes) in discoveredApps) {
                val canonicalEntry = AppleWorkspaceService.canonicalPath(snap.entry)
                val storedPath = AppleWorkspaceService.storageKey(
                    project.basePath?.let { Path.of(it) },
                    canonicalEntry
                )
                for (scheme in schemes) {
                    val key = canonicalEntry to scheme.name
                    if (!existingAppKeys.add(key)) continue

                    val configName = uniqueName(scheme.name, snap.displayName, usedNames)
                    usedNames.add(configName)

                    val created = runManager.createConfiguration(configName, appFactory)
                    val cfg = created.configuration as XcodeAppRunConfiguration
                    cfg.workspacePath = storedPath
                    cfg.scheme = scheme.name
                    cfg.configuration = scheme.buildConfiguration
                    cfg.productKind = scheme.productKind
                    cfg.autoManaged = true
                    runManager.addConfiguration(created)
                    if (firstAddedApp == null) firstAddedApp = created
                }
            }

            // 3. Add missing auto-managed Test configurations.
            var firstAddedTest: RunnerAndConfigurationSettings? = null
            for ((snap, schemes) in discoveredTests) {
                val canonicalEntry = AppleWorkspaceService.canonicalPath(snap.entry)
                val storedPath = AppleWorkspaceService.storageKey(
                    project.basePath?.let { Path.of(it) },
                    canonicalEntry
                )
                for (scheme in schemes) {
                    val key = canonicalEntry to scheme.name
                    if (!existingTestKeys.add(key)) continue

                    val preferredName = if (scheme.name in usedNames) "${scheme.name} (Test)" else scheme.name
                    val configName = uniqueName(preferredName, snap.displayName, usedNames)
                    usedNames.add(configName)

                    val created = runManager.createConfiguration(configName, testFactory)
                    val cfg = created.configuration as XcodeTestRunConfiguration
                    cfg.workspacePath = storedPath
                    cfg.scheme = scheme.name
                    cfg.configuration = scheme.buildConfiguration
                    cfg.autoManaged = true
                    runManager.addConfiguration(created)
                    if (firstAddedTest == null) firstAddedTest = created
                }
            }

            if (runManager.selectedConfiguration == null) {
                (firstAddedApp ?: firstAddedTest)?.let { runManager.selectedConfiguration = it }
            }
        }
    }

    private fun uniqueName(baseName: String, workspaceName: String, usedNames: Set<String>): String {
        if (baseName !in usedNames) return baseName
        val qualified = "$baseName ($workspaceName)"
        if (qualified !in usedNames) return qualified
        var index = 2
        while ("$qualified $index" in usedNames) {
            index++
        }
        return "$qualified $index"
    }
}
