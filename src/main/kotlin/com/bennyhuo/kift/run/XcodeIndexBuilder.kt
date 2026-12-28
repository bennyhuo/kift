package com.bennyhuo.kift.run

import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.RunManager
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.SimpleListCellRenderer
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JList

/**
 * Triggers a standard `xcodebuild` Debug build targeting Xcode's default `DerivedData` directory
 * so `Index.noindex/DataStore` and module artifacts are built once and shared with Xcode GUI.
 */
object XcodeIndexBuilder {
    private const val NOTIFICATION_GROUP = "Kift"
    private val activeBuilds = ConcurrentHashMap.newKeySet<String>()

    internal data class SchemeCandidate(
        val scheme: String,
        val configuration: String,
        val extraBuildArgs: List<String>,
        val fromRunConfig: Boolean
    )

    fun isSupportedEntry(entry: Path): Boolean {
        val name = entry.fileName?.toString().orEmpty()
        return name.endsWith(".xcworkspace", ignoreCase = true) ||
            name.endsWith(".xcodeproj", ignoreCase = true)
    }

    fun buildIndex(project: Project, entry: Path) {
        if (project.isDisposed) return
        val canonicalEntry = AppleWorkspaceService.canonicalPath(entry)
        val displayName = displayNameForEntry(canonicalEntry)
        if (!isSupportedEntry(canonicalEntry)) {
            notify(
                project,
                "Building a shared Xcode index is only supported for .xcworkspace and .xcodeproj entries.",
                NotificationType.WARNING
            )
            return
        }

        val buildKey = buildKey(project, canonicalEntry)
        if (activeBuilds.contains(buildKey)) {
            notify(project, "Xcode index build is already running for $displayName.", NotificationType.INFORMATION)
            return
        }

        val selectedConfig = RunManager.getInstance(project).selectedConfiguration?.configuration as? XcodeAppRunConfiguration
        if (selectedConfig != null &&
            selectedConfig.workspacePath.isNotBlank() &&
            selectedConfig.scheme.isNotBlank() &&
            AppleWorkspaceService.canonicalPath(selectedConfig.resolveWorkspacePath()) == canonicalEntry
        ) {
            val candidate = SchemeCandidate(
                scheme = selectedConfig.scheme,
                configuration = selectedConfig.configuration,
                extraBuildArgs = XcodeAppRunProfileState.splitCommandArgs(selectedConfig.extraBuildArgs),
                fromRunConfig = true
            )
            startIndexBuild(project, canonicalEntry, displayName, candidate)
            return
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val candidates = collectSchemeCandidates(project, canonicalEntry)
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                when (candidates.size) {
                    0 -> notify(
                        project,
                        "No buildable Xcode scheme found for $displayName. Open the project in Xcode to configure a scheme.",
                        NotificationType.WARNING
                    )

                    1 -> startIndexBuild(project, canonicalEntry, displayName, candidates.first())

                    else -> {
                        JBPopupFactory.getInstance()
                            .createPopupChooserBuilder(candidates)
                            .setTitle("Build Xcode Index — Select Scheme ($displayName)")
                            .setRenderer(object : SimpleListCellRenderer<SchemeCandidate>() {
                                override fun customize(
                                    list: JList<out SchemeCandidate>,
                                    value: SchemeCandidate,
                                    index: Int,
                                    selected: Boolean,
                                    hasFocus: Boolean
                                ) {
                                    text = "${value.scheme} (${value.configuration})"
                                }
                            })
                            .setItemChosenCallback { chosen ->
                                startIndexBuild(project, canonicalEntry, displayName, chosen)
                            }
                            .createPopup()
                            .showCenteredInCurrentWindow(project)
                    }
                }
            }
        }
    }

    private fun collectSchemeCandidates(project: Project, canonicalEntry: Path): List<SchemeCandidate> {
        val byScheme = LinkedHashMap<String, SchemeCandidate>()

        for (cfg in RunManager.getInstance(project).allConfigurationsList) {
            if (cfg !is XcodeAppRunConfiguration) continue
            if (cfg.workspacePath.isBlank() || cfg.scheme.isBlank()) continue
            if (AppleWorkspaceService.canonicalPath(cfg.resolveWorkspacePath()) != canonicalEntry) continue
            val key = cfg.scheme.lowercase(Locale.ROOT)
            byScheme.putIfAbsent(
                key,
                SchemeCandidate(
                    scheme = cfg.scheme,
                    configuration = cfg.configuration,
                    extraBuildArgs = XcodeAppRunProfileState.splitCommandArgs(cfg.extraBuildArgs),
                    fromRunConfig = true
                )
            )
        }

        val snapshot = AppleWorkspaceService.getInstance(project)
            .workspaceStates()
            .firstOrNull { it.snapshot.entry == canonicalEntry }
            ?.snapshot
        val schemes = if (snapshot != null) {
            XcodeSchemeReader.discoverRunnableSchemes(snapshot)
        } else {
            XcodeSchemeReader.discoverRunnableSchemes(canonicalEntry)
        }
        for (scheme in schemes) {
            val key = scheme.name.lowercase(Locale.ROOT)
            byScheme.putIfAbsent(
                key,
                SchemeCandidate(
                    scheme = scheme.name,
                    configuration = scheme.buildConfiguration.ifBlank { "Debug" },
                    extraBuildArgs = emptyList(),
                    fromRunConfig = false
                )
            )
        }
        return byScheme.values.toList()
    }

    private fun startIndexBuild(
        project: Project,
        canonicalEntry: Path,
        displayName: String,
        candidate: SchemeCandidate
    ) {
        if (project.isDisposed) return
        val key = buildKey(project, canonicalEntry)
        if (!activeBuilds.add(key)) {
            notify(project, "Xcode index build is already running for $displayName.", NotificationType.INFORMATION)
            return
        }

        FileDocumentManager.getInstance().saveAllDocuments()
        val cancelled = AtomicBoolean(false)
        val activeProcess = AtomicReference<Process?>()

        ApplicationManager.getApplication().executeOnPooledThread {
            var reporter: XcodeBuildReporter? = null
            try {
                val xcodebuildPath = CompileCommandsGenerator.findTool("xcodebuild")
                if (xcodebuildPath == null) {
                    notify(
                        project,
                        "`xcodebuild` was not found via `xcrun --find xcodebuild`.",
                        NotificationType.WARNING
                    )
                    return@executeOnPooledThread
                }

                // Prefer a simulator destination to avoid device signing failures and match Xcode's arm64 index cache.
                val activeDevice = (ExecutionTargetManager.getActiveTarget(project) as? AppleExecutionTarget.DeviceTarget)?.device
                val simulator = if (activeDevice != null && !activeDevice.isPhysical) {
                    activeDevice
                } else {
                    selectPreferredSimulator(activeDevice, AppleDeviceService.getInstance().listDevicesBlocking())
                }

                val workDir = canonicalEntry.parent ?: canonicalEntry
                val cmd = buildIndexCommandArgs(
                    xcodebuildPath = xcodebuildPath,
                    entry = canonicalEntry,
                    scheme = candidate.scheme,
                    configuration = candidate.configuration,
                    simulatorUdid = simulator?.udid,
                    extraBuildArgs = candidate.extraBuildArgs
                )

                reporter = XcodeBuildReporter(project, "Xcode Index Build: ${candidate.scheme}", workDir) {
                    cancelled.set(true)
                    activeProcess.getAndSet(null)?.destroyForcibly()
                }
                val destLabel = simulator?.name ?: "generic iOS Simulator"
                reporter.start("Building shared Xcode index for ${candidate.scheme} (${candidate.configuration}, $destLabel)...")
                reporter.log(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Running: ${cmd.joinToString(" ")}\n")

                val parserLock = Any()
                val exitCode = XcodeAppRunProfileState.runStreamingLines(
                    command = cmd,
                    workDir = workDir,
                    activeProcess = activeProcess,
                    isCancelled = { cancelled.get() }
                ) { line, isErr ->
                    synchronized(parserLock) {
                        reporter.parser.acceptLine(line, isErr)
                    }
                }

                if (cancelled.get()) {
                    reporter.finishBuild(false, "Xcode index build cancelled")
                    return@executeOnPooledThread
                }

                val errCount = reporter.parser.errorCount
                val warnCount = reporter.parser.warningCount
                if (exitCode != 0) {
                    val msg = "Xcode index build failed with exit code $exitCode ($errCount error(s), $warnCount warning(s))."
                    reporter.finishBuild(false, msg)
                    notify(project, "$msg See the Build tool window for details.", NotificationType.WARNING)
                    return@executeOnPooledThread
                }

                val summary = if (warnCount > 0) {
                    "Xcode index build succeeded ($warnCount warning(s))"
                } else {
                    "Xcode index build succeeded"
                }
                reporter.finishBuild(true, summary)
                notify(
                    project,
                    "Xcode index built for ${candidate.scheme} (shared with Xcode DerivedData). Refreshing Compile DB and sourcekit-lsp...",
                    NotificationType.INFORMATION
                )
                if (!project.isDisposed) {
                    AppleWorkspaceService.getInstance(project).refreshAll()
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                reporter?.reportError(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Xcode Index Build", msg)
                reporter?.finishBuild(false, "Xcode index build failed: $msg")
                if (!cancelled.get()) {
                    notify(project, "Xcode index build failed for $displayName: $msg", NotificationType.WARNING)
                }
            } finally {
                activeProcess.set(null)
                activeBuilds.remove(key)
            }
        }
    }

    internal fun selectPreferredSimulator(
        activeDevice: AppleDeviceService.AppleDevice?,
        allDevices: List<AppleDeviceService.AppleDevice>
    ): AppleDeviceService.AppleDevice? {
        if (activeDevice != null && !activeDevice.isPhysical) {
            return activeDevice
        }
        return allDevices.firstOrNull { !it.isPhysical && it.isBooted }
            ?: allDevices.firstOrNull { !it.isPhysical }
    }

    /**
     * Builds an `xcodebuild` invocation that omits `-derivedDataPath` so outputs and
     * `Index.noindex/DataStore` are written to Xcode's default shared DerivedData location.
     */
    internal fun buildIndexCommandArgs(
        xcodebuildPath: String,
        entry: Path,
        scheme: String,
        configuration: String,
        simulatorUdid: String?,
        extraBuildArgs: List<String>
    ): List<String> {
        val isWorkspace = entry.fileName?.toString().orEmpty().endsWith(".xcworkspace", ignoreCase = true)
        val hasActiveArch = extraBuildArgs.any { it.startsWith("ONLY_ACTIVE_ARCH=") }
        val hasIndexStoreFlag = extraBuildArgs.any { it.startsWith("COMPILER_INDEX_STORE_ENABLE=") }
        return buildList {
            add(xcodebuildPath)
            add(if (isWorkspace) "-workspace" else "-project")
            add(entry.toString())
            add("-scheme")
            add(scheme)
            add("-configuration")
            add(configuration.ifBlank { "Debug" })
            add("-destination")
            if (!simulatorUdid.isNullOrBlank()) {
                add("id=$simulatorUdid")
            } else {
                add("generic/platform=iOS Simulator")
            }
            if (simulatorUdid.isNullOrBlank() && !hasActiveArch) {
                add("ONLY_ACTIVE_ARCH=YES")
            }
            addAll(extraBuildArgs)
            if (!hasIndexStoreFlag) {
                add("COMPILER_INDEX_STORE_ENABLE=YES")
            }
            add("build")
        }
    }

    private fun buildKey(project: Project, canonicalEntry: Path): String =
        "${project.locationHash}:$canonicalEntry"

    private fun displayNameForEntry(entry: Path): String =
        entry.fileName?.toString()
            ?.replaceFirst(Regex("\\.(xcworkspace|xcodeproj)$", RegexOption.IGNORE_CASE), "")
            ?: entry.toString()

    private fun notify(project: Project, message: String, type: NotificationType) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            NotificationGroupManager.getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification("Kift", message, type)
                .notify(project)
        }
    }
}
