package com.bennyhuo.kift.workspace

import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import com.bennyhuo.kift.lsp.SourceKitLspServerSupportProvider
import com.bennyhuo.kift.run.XcodeIndexBuilder
import com.bennyhuo.kift.run.XcodeRunConfigSync
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern

/**
 * Project-level coordinator for imported Apple workspaces, module syncing,
 * compile database generation, KMP framework discovery, and sourcekit-lsp lifecycle.
 */
@Service(Service.Level.PROJECT)
@State(name = "KiftAppleWorkspaces", storages = [Storage("kift-apple-workspaces.xml")])
class AppleWorkspaceService(private val project: Project) :
    PersistentStateComponent<AppleWorkspaceService.Settings> {

    class Settings {
        @JvmField
        var entries: MutableList<String> = mutableListOf()

        @JvmField
        var inactiveEntries: MutableList<String> = mutableListOf()

        @JvmField
        var entryModules: MutableMap<String, String> = linkedMapOf()

        @JvmField
        var enableDiagnostics: Boolean = false

        @JvmField
        var frameworkPrefixes: MutableList<String> = mutableListOf()
    }

    data class WorkspaceEntryState(
        val snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        val compileDb: CompileCommandsGenerator.Result,
        val moduleName: String?
    )

    data class ConfiguredWorkspace(
        val entry: Path,
        val displayName: String,
        val active: Boolean,
        val state: WorkspaceEntryState?
    )

    private val sequence = AtomicLong()
    private val listeners = CopyOnWriteArrayList<Runnable>()
    private val missingToolNotified = AtomicBoolean()
    private val legacyChecked = AtomicBoolean()
    private val missingIndexNotified = ConcurrentHashMap.newKeySet<Path>()

    @Volatile
    private var configuredEntries: List<String> = emptyList()

    @Volatile
    private var inactiveEntryKeys: Set<String> = emptySet()

    @Volatile
    private var configuredModules: Map<String, String> = emptyMap()

    @Volatile
    var isDiagnosticsEnabled: Boolean = false
        private set

    @Volatile
    private var configuredPrefixes: List<String> = emptyList()

    @Volatile
    private var discoveredKmpFrameworks: Set<String> = emptySet()

    @Volatile
    private var states: Map<Path, WorkspaceEntryState> = emptyMap()

    override fun getState(): Settings = Settings().apply {
        entries.addAll(configuredEntries)
        inactiveEntries.addAll(inactiveEntryKeys)
        entryModules.putAll(configuredModules)
        enableDiagnostics = isDiagnosticsEnabled
        frameworkPrefixes.addAll(configuredPrefixes)
    }

    override fun loadState(state: Settings) {
        configuredEntries = state.entries.toList()
        inactiveEntryKeys = state.inactiveEntries.toCollection(linkedSetOf())
        configuredModules = state.entryModules.toMap()
        isDiagnosticsEnabled = state.enableDiagnostics
        configuredPrefixes = state.frameworkPrefixes.toList()
    }

    fun setDiagnosticsEnabled(enabled: Boolean) {
        if (this.isDiagnosticsEnabled == enabled) return
        this.isDiagnosticsEnabled = enabled
        restartLspServers()
        notifyListeners()
    }

    fun workspaceStates(): List<WorkspaceEntryState> = states.values.toList()

    fun snapshots(): List<AppleWorkspaceModel.WorkspaceSnapshot> = states.values.map { it.snapshot }

    fun configuredWorkspaces(): List<ConfiguredWorkspace> {
        val base = projectBase()
        val currentStates = states
        val inactivePaths = inactivePathSet(base)
        val result = mutableListOf<ConfiguredWorkspace>()
        val seen = hashSetOf<Path>()

        for (raw in configuredEntries) {
            val resolved = canonicalPath(resolveEntryPath(base, raw))
            if (!seen.add(resolved)) continue
            val activeState = currentStates[resolved]
            val active = activeState != null || resolved !in inactivePaths
            val displayName = activeState?.snapshot?.displayName ?: displayNameForEntry(resolved)
            result.add(ConfiguredWorkspace(resolved, displayName, active, activeState))
        }
        for ((path, state) in currentStates) {
            if (seen.add(path)) {
                result.add(ConfiguredWorkspace(path, state.snapshot.displayName, true, state))
            }
        }
        return result
    }

    fun isConfigured(entry: Path): Boolean {
        val canonical = canonicalPath(entry)
        val base = projectBase()
        if (canonical in states) return true
        return configuredEntries.any { canonicalPath(resolveEntryPath(base, it)) == canonical }
    }

    fun isActive(entry: Path): Boolean {
        val canonical = canonicalPath(entry)
        if (canonical in states) return true
        val base = projectBase()
        val isKnown = configuredEntries.any { canonicalPath(resolveEntryPath(base, it)) == canonical }
        return isKnown && canonical !in inactivePathSet(base)
    }

    fun checkoutRoots(): Set<Path> = linkedSetOf<Path>().apply {
        for (state in states.values) {
            addAll(state.snapshot.checkoutRoots)
        }
    }

    fun externalSourceRoots(): Set<Path> = linkedSetOf<Path>().apply {
        for (state in states.values) {
            addAll(state.snapshot.externalSourceRoots)
        }
    }

    fun kmpFrameworkNames(): Set<String> = linkedSetOf<String>().apply {
        addAll(discoveredKmpFrameworks)
        addAll(configuredPrefixes)
    }

    fun findOwner(file: VirtualFile?): WorkspaceEntryState? {
        if (file == null || !file.isInLocalFileSystem) return null
        val path = try {
            file.toNioPath().toAbsolutePath().normalize()
        } catch (_: UnsupportedOperationException) {
            return null
        }
        return findBestOwner(states.values, path)
    }

    fun addListener(listener: Runnable, parent: Disposable) {
        listeners.add(listener)
        Disposer.register(parent) { listeners.remove(listener) }
    }

    fun notifyMissingToolOnce(message: String) {
        if (missingToolNotified.compareAndSet(false, true)) {
            showNotification(message, NotificationType.WARNING)
        }
    }

    fun restoreAll() {
        migrateLegacySettingsIfNeeded()
        discoverKmpFrameworkNamesAsync()
        val paths = activeConfiguredPaths()
        if (paths.isEmpty()) return
        loadBatch(paths, persistNew = false, interactive = false)
    }

    fun importEntry(entry: Path) {
        activateEntry(entry)
    }

    fun activateEntry(entry: Path) {
        discoverKmpFrameworkNamesAsync()
        val canonical = canonicalPath(entry)
        val base = projectBase()
        inactiveEntryKeys = inactiveEntryKeys.filterNot {
            canonicalPath(resolveEntryPath(base, it)) == canonical
        }.toSet()
        if (!isConfigured(canonical)) {
            val nextEntries = configuredEntries.toCollection(linkedSetOf())
            nextEntries.add(storageKey(base, canonical))
            configuredEntries = nextEntries.toList()
        }
        loadBatch(listOf(canonical), persistNew = true, interactive = true)
    }

    fun deactivateEntry(entry: Path) {
        val canonical = canonicalPath(entry)
        val base = projectBase()
        val key = storageKey(base, canonical)
        val nextInactive = inactiveEntryKeys.filterNot {
            canonicalPath(resolveEntryPath(base, it)) == canonical
        }.toCollection(linkedSetOf())
        nextInactive.add(key)
        inactiveEntryKeys = nextInactive.toSet()

        states = states.toMutableMap().apply { remove(canonical) }.toMap()
        missingIndexNotified.remove(canonical)

        val moduleKey = configuredModules.keys.firstOrNull { canonicalPath(Path.of(it)) == canonical }
            ?: canonical.toString()
        val moduleName = configuredModules[moduleKey]
        if (moduleName != null) {
            configuredModules = configuredModules.toMutableMap().apply { remove(moduleKey) }.toMap()
            AppleWorkspaceModules.unregister(project, moduleName)
        }
        AppleCheckoutsLibraryProvider.refreshRoots(project)
        XcodeRunConfigSync.syncActiveWorkspaces(project, snapshots())
        restartLspServers()
        notifyListeners()
    }

    fun refreshAll() {
        discoverKmpFrameworkNamesAsync()
        val paths = activeConfiguredPaths()
        if (paths.isEmpty()) {
            states = emptyMap()
            configuredModules = AppleWorkspaceModules.sync(project, emptyList(), configuredModules)
            AppleCheckoutsLibraryProvider.refreshRoots(project)
            XcodeRunConfigSync.syncActiveWorkspaces(project, emptyList())
            restartLspServers()
            notifyListeners()
            return
        }
        loadBatch(paths, persistNew = false, interactive = true)
    }

    fun removeEntry(entry: Path) {
        val canonical = canonicalPath(entry)
        val base = projectBase()
        configuredEntries = configuredEntries.filterNot {
            canonicalPath(resolveEntryPath(base, it)) == canonical
        }
        inactiveEntryKeys = inactiveEntryKeys.filterNot {
            canonicalPath(resolveEntryPath(base, it)) == canonical
        }.toSet()
        states = states.toMutableMap().apply { remove(canonical) }.toMap()
        missingIndexNotified.remove(canonical)

        val moduleKey = configuredModules.keys.firstOrNull { canonicalPath(Path.of(it)) == canonical }
            ?: canonical.toString()
        val moduleName = configuredModules[moduleKey]
        if (moduleName != null) {
            configuredModules = configuredModules.toMutableMap().apply { remove(moduleKey) }.toMap()
            AppleWorkspaceModules.unregister(project, moduleName)
        }
        AppleCheckoutsLibraryProvider.refreshRoots(project)
        XcodeRunConfigSync.syncActiveWorkspaces(project, snapshots())
        restartLspServers()
        notifyListeners()
    }

    fun openInXcode(entry: Path) {
        val target = canonicalPath(entry)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                // Open the project in the active Xcode bundle selected via xcode-select / DEVELOPER_DIR.
                val xcodeApp = CompileCommandsGenerator.activeXcodeApp()?.toString() ?: "Xcode"
                val process = ProcessBuilder("/usr/bin/open", "-a", xcodeApp, target.toString())
                    .redirectErrorStream(true)
                    .start()
                val exit = process.waitFor()
                if (exit != 0) {
                    val output = process.inputStream.bufferedReader().readText().trim()
                    showNotification(
                        "Failed to open ${displayNameForEntry(target)} in Xcode${if (output.isEmpty()) "" else ": $output"}.",
                        NotificationType.WARNING
                    )
                }
            } catch (e: IOException) {
                showNotification(
                    "Failed to open ${displayNameForEntry(target)} in Xcode: ${e.message}",
                    NotificationType.WARNING
                )
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun restartLspServers() {
        if (project.isDisposed) return
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) {
                LspClientManager.getInstance(project)
                    .stopAndRestartClientsIfNeeded(SourceKitLspServerSupportProvider::class.java)
            }
        }
    }

    private fun projectBase(): Path? = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }

    private fun inactivePathSet(base: Path?): Set<Path> =
        inactiveEntryKeys.mapTo(hashSetOf()) { canonicalPath(resolveEntryPath(base, it)) }

    private fun activeConfiguredPaths(): List<Path> {
        val base = projectBase() ?: return emptyList()
        val inactive = inactivePathSet(base)
        val result = mutableListOf<Path>()
        val seen = hashSetOf<Path>()
        for (raw in configuredEntries) {
            val resolved = canonicalPath(resolveEntryPath(base, raw))
            if (resolved !in inactive && seen.add(resolved)) {
                result.add(resolved)
            }
        }
        return result
    }

    private fun loadBatch(entries: List<Path>, persistNew: Boolean, interactive: Boolean) {
        val batchSeq = sequence.incrementAndGet()
        val title = if (entries.size == 1) {
            "Importing ${entries.first().fileName}"
        } else {
            "Refreshing Apple Workspaces"
        }

        object : Task.Backgroundable(project, title, true) {
            private val loaded = mutableListOf<WorkspaceEntryState>()
            private val errors = mutableListOf<String>()

            override fun run(indicator: ProgressIndicator) {
                val base = projectBase()
                for (rawPath in entries) {
                    indicator.checkCanceled()
                    try {
                        val real = rawPath.toRealPath()
                        val snapshot = AppleWorkspaceModel.read(real, base)
                        val compileDb = CompileCommandsGenerator.prepare(base, snapshot)
                        loaded.add(WorkspaceEntryState(snapshot, compileDb, null))
                    } catch (failure: IOException) {
                        errors.add("$rawPath: ${failure.message}")
                    } catch (failure: IllegalArgumentException) {
                        errors.add("$rawPath: ${failure.message}")
                    }
                }
            }

            override fun onSuccess() {
                if (project.isDisposed || batchSeq < sequence.get()) return
                if (errors.isNotEmpty()) {
                    val message = errors.joinToString("\n")
                    if (interactive) showNotification(message, NotificationType.ERROR) else LOG.warn(message)
                    if (loaded.isEmpty()) return
                }

                val previousCheckouts = checkoutRoots()
                val nextStates = if (persistNew) states.toMutableMap() else linkedMapOf()
                for (item in loaded) {
                    nextStates[item.snapshot.entry] = item
                }

                val base = projectBase()
                if (persistNew && base != null) {
                    val nextEntries = configuredEntries.toCollection(linkedSetOf())
                    for (item in loaded) {
                        val entry = item.snapshot.entry
                        val resolvedMatches = nextEntries.any { canonicalPath(resolveEntryPath(base, it)) == entry }
                        if (!resolvedMatches) {
                            nextEntries.add(storageKey(base, entry))
                        }
                    }
                    configuredEntries = nextEntries.toList()
                }

                val snapshots = nextStates.values.map { it.snapshot }
                val moduleNames = AppleWorkspaceModules.sync(project, snapshots, configuredModules)
                configuredModules = moduleNames

                val finalized = linkedMapOf<Path, WorkspaceEntryState>()
                for ((key, value) in nextStates) {
                    val modName = moduleNames[key.toString()]
                    finalized[key] = WorkspaceEntryState(value.snapshot, value.compileDb, modName)
                }
                states = finalized.toMap()

                if (previousCheckouts != checkoutRoots()) {
                    AppleCheckoutsLibraryProvider.refreshRoots(project)
                }
                XcodeRunConfigSync.syncActiveWorkspaces(project, snapshots)
                restartLspServers()
                notifyListeners()

                for (item in loaded) {
                    val snap = item.snapshot
                    if (interactive) {
                        val files = snap.projects.sumOf { p -> p.targets.sumOf { it.totalSourceCount() } }
                        var msg = "Imported ${snap.displayName} (${snap.projects.size} project(s), " +
                            "$files source file(s), LSP: ${item.compileDb.mode.label})."
                        if (snap.warnings.isNotEmpty()) {
                            msg += "\n" + snap.warnings.take(4).joinToString("\n")
                        }
                        showNotification(msg, NotificationType.INFORMATION)
                    }
                    if (hasMissingXcodeIndex(snap, item.compileDb)) {
                        if (interactive || missingIndexNotified.add(snap.entry)) {
                            showMissingIndexNotification(snap.displayName, snap.entry)
                        }
                    } else {
                        missingIndexNotified.remove(snap.entry)
                    }
                }
            }
        }.queue()
    }

    private fun migrateLegacySettingsIfNeeded() {
        val basePath = project.basePath
        if (!legacyChecked.compareAndSet(false, true) || configuredEntries.isNotEmpty() || basePath == null) {
            return
        }
        val legacyFiles = listOf(
            Path.of(basePath, ".idea", "kmp-companion-apple-workspaces.xml"),
            Path.of(basePath, ".idea", "kmp-companion-apple-projects.xml")
        )
        val legacyFile = legacyFiles.firstOrNull { Files.isRegularFile(it) } ?: return
        try {
            val xml = Files.readString(legacyFile)
            val matcher = Pattern.compile("<option\\s+value=\"([^\"]+)\"\\s*/>").matcher(xml)
            val migrated = mutableListOf<String>()
            while (matcher.find()) {
                migrated.add(matcher.group(1))
            }
            if (migrated.isNotEmpty()) {
                configuredEntries = migrated.toList()
                LOG.info("Migrated ${migrated.size} legacy Apple workspace entries.")
            }
        } catch (_: IOException) {
            // Legacy migration is best-effort.
        }
    }

    private fun discoverKmpFrameworkNamesAsync() {
        val basePath = project.basePath ?: return
        val base = Path.of(basePath)
        ApplicationManager.getApplication().executeOnPooledThread {
            val found = linkedSetOf<String>()
            try {
                Files.walk(base, 5).use { stream ->
                    stream.filter(Files::isRegularFile).forEach { file ->
                        val name = file.fileName.toString()
                        if (name == "build.gradle.kts" || name == "build.gradle") {
                            try {
                                val text = Files.readString(file)
                                val m = BASE_NAME_PATTERN.matcher(text)
                                while (m.find()) found.add(m.group(1))
                            } catch (_: IOException) {
                            }
                        } else if (name.endsWith(".h")
                            && file.parent?.fileName?.toString() == "Headers"
                            && file.parent?.parent?.fileName?.toString()?.endsWith(".framework") == true
                        ) {
                            val fwName = file.parent.parent.fileName.toString()
                            val baseName = fwName.removeSuffix(".framework")
                            if (name == "$baseName.h") found.add(baseName)
                        }
                    }
                }
            } catch (_: IOException) {
            }
            if (found.isNotEmpty()) {
                discoveredKmpFrameworks = found.toSet()
            }
        }
    }

    private fun showMissingIndexNotification(displayName: String, entry: Path) {
        if (project.isDisposed) return
        val msg = "No Xcode index (DerivedData) found for $displayName. " +
            "Cross-module imports, implementations, and subtype hierarchy may be incomplete. " +
            "Build the shared Xcode index now or build once in Xcode (Cmd+B), then refresh Compile DB."
        val notification = NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification("Kift", msg, NotificationType.WARNING)
        if (XcodeIndexBuilder.isSupportedEntry(entry)) {
            notification.addAction(
                NotificationAction.createSimpleExpiring("Build Index") {
                    XcodeIndexBuilder.buildIndex(project, entry)
                }
            )
        }
        notification
            .addAction(NotificationAction.createSimple("Open in Xcode") { openInXcode(entry) })
            .addAction(NotificationAction.createSimple("Refresh Compile DB") { refreshAll() })
            .notify(project)
    }

    private fun showNotification(message: String, type: NotificationType) {
        if (project.isDisposed) return
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification("Kift", message, type)
            .notify(project)
    }

    private fun notifyListeners() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            for (listener in listeners) {
                listener.run()
            }
        }
    }

    companion object {
        private val LOG = Logger.getInstance(AppleWorkspaceService::class.java)
        private const val NOTIFICATION_GROUP = "Kift"
        private val BASE_NAME_PATTERN = Pattern.compile("baseName\\s*=\\s*\"([A-Za-z0-9_]+)\"")

        fun getInstance(project: Project): AppleWorkspaceService =
            project.getService(AppleWorkspaceService::class.java)

        internal fun canonicalPath(path: Path): Path =
            try {
                path.toRealPath()
            } catch (_: IOException) {
                path.toAbsolutePath().normalize()
            }

        internal fun storageKey(projectBase: Path?, entry: Path): String {
            val normalizedEntry = entry.toAbsolutePath().normalize()
            val normalizedBase = projectBase?.toAbsolutePath()?.normalize()
            return if (normalizedBase != null && normalizedEntry.startsWith(normalizedBase)) {
                normalizedBase.relativize(normalizedEntry).toString()
            } else {
                normalizedEntry.toString()
            }
        }

        internal fun resolveEntryPath(projectBase: Path?, raw: String): Path {
            val candidate = Path.of(raw)
            return if (candidate.isAbsolute || projectBase == null) {
                candidate.toAbsolutePath().normalize()
            } else {
                projectBase.toAbsolutePath().normalize().resolve(candidate).normalize()
            }
        }

        internal fun displayNameForEntry(entry: Path): String {
            val fileName = entry.fileName?.toString().orEmpty()
            return if (fileName == "Package.swift") {
                entry.parent?.fileName?.toString() ?: fileName
            } else {
                fileName.replaceFirst(Regex("\\.(xcworkspace|xcodeproj)$"), "")
            }
        }

        internal fun hasMissingXcodeIndex(
            snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
            compileDb: CompileCommandsGenerator.Result
        ): Boolean =
            snapshot.kind != AppleWorkspaceModel.Kind.SWIFT_PACKAGE &&
                compileDb.mode == CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB &&
                snapshot.preferredIndexStorePath() == null

        fun findBestOwner(states: Collection<WorkspaceEntryState>?, file: Path?): WorkspaceEntryState? {
            if (states.isNullOrEmpty() || file == null) return null
            val normalized = file.toAbsolutePath().normalize()
            var best: WorkspaceEntryState? = null
            var bestDepth = -1
            var bestHasSource = false
            var bestIsXcode = false

            for (state in states) {
                val snapshot = state.snapshot
                val depth = snapshot.ownershipDepth(normalized)
                if (depth < 0) continue
                val hasSource = snapshot.containsTargetSourceFile(normalized)
                val isXcode = snapshot.kind != AppleWorkspaceModel.Kind.SWIFT_PACKAGE
                if (best == null
                    || depth > bestDepth
                    || (depth == bestDepth && hasSource != bestHasSource && hasSource)
                    || (depth == bestDepth && hasSource == bestHasSource && isXcode && !bestIsXcode)
                ) {
                    best = state
                    bestDepth = depth
                    bestHasSource = hasSource
                    bestIsXcode = isXcode
                }
            }
            if (best != null) return best

            var bestExternal: WorkspaceEntryState? = null
            var bestExternalDepth = -1
            var bestExternalHasSource = false
            for (state in states) {
                val snapshot = state.snapshot
                val depth = snapshot.externalSourceDepth(normalized)
                if (depth < 0) continue
                val hasSource = snapshot.containsTargetSourceFile(normalized)
                if (bestExternal == null
                    || depth > bestExternalDepth
                    || (depth == bestExternalDepth && hasSource && !bestExternalHasSource)
                ) {
                    bestExternal = state
                    bestExternalDepth = depth
                    bestExternalHasSource = hasSource
                }
            }
            if (bestExternal != null) return bestExternal

            return states.firstOrNull { it.snapshot.containsTargetSourceFile(normalized) }
        }
    }
}
