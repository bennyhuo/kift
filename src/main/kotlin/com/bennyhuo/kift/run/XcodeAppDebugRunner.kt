package com.bennyhuo.kift.run

import com.bennyhuo.kift.debug.LldbDapConfigBuilder
import com.bennyhuo.kift.debug.LldbDapDebugProcess
import com.bennyhuo.kift.debug.PreparedDebugTarget
import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import com.google.gson.JsonParser
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import org.jetbrains.concurrency.Promise
import org.jetbrains.concurrency.resolvedPromise
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug runner for [XcodeAppRunConfiguration] that builds/installs via our multi-workspace pipeline,
 * launches the app paused to obtain its PID (Simulator via `simctl`, physical iOS 17+ devices via
 * `devicectl`), and attaches our standalone [LldbDapDebugProcess] powered by Xcode's `lldb-dap`.
 */
class XcodeAppDebugRunner : AsyncProgramRunner<RunnerSettings>() {
    override fun getRunnerId(): String = "KiftXcodeAppDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        (executorId == DefaultDebugExecutor.EXECUTOR_ID || executorId == XcodeDebugWithoutBuildExecutor.EXECUTOR_ID) &&
            profile is XcodeAppRunConfiguration

    override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        FileDocumentManager.getInstance().saveAllDocuments()

        val config = environment.runProfile as? XcodeAppRunConfiguration
            ?: throw ExecutionException("Expected an Xcode App (Kift) run configuration.")
        val xcodebuildPath = CompileCommandsGenerator.findTool("xcodebuild")
            ?: throw ExecutionException("`xcodebuild` was not found via `xcrun --find xcodebuild`.")
        val lldbDapPath = LldbDapConfigBuilder.findLldbDapTool()
            ?: throw ExecutionException(
                "`lldb-dap` was not found via `xcrun --find lldb-dap`. Install Xcode 15+ and its command line tools to enable iOS debugging."
            )

        val project = environment.project
        val entry = config.resolveWorkspacePath()
        val scheme = config.scheme
        val configuration = config.configuration
        val selectedDevice = (environment.executionTarget as? AppleExecutionTarget.DeviceTarget)?.device
        val extraArgs = XcodeAppRunProfileState.splitCommandArgs(config.extraBuildArgs)
        val launchArgs = XcodeAppRunProfileState.splitCommandArgs(config.launchArgs)
        val skipBuild = environment.executor.id == XcodeDebugWithoutBuildExecutor.EXECUTOR_ID

        // Start the XDebugSession immediately on EDT so the IDE toolbar stops spinning and shows
        // an active Stop button throughout `xcodebuild`, install, paused launch, and `lldb-dap` attach.
        val starter = object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess =
                LldbDapDebugProcess(
                    session = session,
                    lldbDapPath = lldbDapPath,
                    initialStateMessage = if (skipBuild) {
                        "Launching $scheme without building..."
                    } else {
                        "Building $scheme ($configuration)..."
                    },
                    prepareTarget = { isSessionCancelled, onStatus, onConsole, onRegisterCancel ->
                        prepareDebugTarget(
                            project = project,
                            session = session,
                            xcodebuildPath = xcodebuildPath,
                            entry = entry,
                            scheme = scheme,
                            configuration = configuration,
                            selectedDevice = selectedDevice,
                            extraArgs = extraArgs,
                            launchArgs = launchArgs,
                            skipBuild = skipBuild,
                            isSessionCancelled = isSessionCancelled,
                            onStatus = onStatus,
                            onConsole = onConsole,
                            onRegisterCancel = onRegisterCancel
                        )
                    }
                )
        }

        val descriptor = XDebuggerManager.getInstance(project)
            .newSessionBuilder(starter)
            .environment(environment)
            .sessionName(config.name)
            .showTab(true)
            .startSession()
            .runContentDescriptor
        return resolvedPromise(descriptor)
    }

    private fun prepareDebugTarget(
        project: Project,
        session: XDebugSession,
        xcodebuildPath: String,
        entry: Path,
        scheme: String,
        configuration: String,
        selectedDevice: AppleDeviceService.AppleDevice?,
        extraArgs: List<String>,
        launchArgs: List<String>,
        skipBuild: Boolean,
        isSessionCancelled: () -> Boolean,
        onStatus: (String) -> Unit,
        onConsole: (String, ConsoleViewContentType) -> Unit,
        onRegisterCancel: (() -> Unit) -> Unit
    ): PreparedDebugTarget? {
        val workDir = entry.parent ?: entry
        val cancelled = AtomicBoolean(false)
        val activeProcess = AtomicReference<Process?>()
        val reporterRef = AtomicReference<XcodeBuildReporter?>()
        val isCancelled = { cancelled.get() || isSessionCancelled() }

        onRegisterCancel {
            cancelled.set(true)
            activeProcess.getAndSet(null)?.destroyForcibly()
            reporterRef.get()?.finishBuild(false, "Debug build cancelled")
        }

        var reporter: XcodeBuildReporter? = null
        try {
            val device = selectedDevice
                ?: AppleDeviceService.resolveFallbackDevice(AppleDeviceService.getInstance().listDevicesBlocking())
            if (isCancelled()) return null
            if (device == null) {
                val msg = "No iOS device or simulator selected or available for debugging."
                onConsole("$msg\n", ConsoleViewContentType.ERROR_OUTPUT)
                notifyError(project, msg)
                return null
            }
            AppleDeviceService.getInstance().recordDeviceUsed(device)

            val consoleBridge: (String, com.intellij.openapi.util.Key<*>) -> Unit = { text, key ->
                val contentType = when (key) {
                    ProcessOutputTypes.STDERR -> ConsoleViewContentType.ERROR_OUTPUT
                    ProcessOutputTypes.STDOUT -> ConsoleViewContentType.NORMAL_OUTPUT
                    else -> ConsoleViewContentType.SYSTEM_OUTPUT
                }
                onConsole(text, contentType)
            }

            val buildSettings = if (skipBuild) {
                val msg = "Debugging $scheme ($configuration) on ${device.name} without building..."
                onStatus(msg)
                onConsole("$msg\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                XcodeAppRunProfileState.prepareWithoutBuild(
                    xcodebuildPath = xcodebuildPath,
                    entry = entry,
                    scheme = scheme,
                    configuration = configuration,
                    device = device,
                    extraBuildArgs = extraArgs,
                    isCancelled = isCancelled,
                    activeProcess = activeProcess,
                    logConsole = consoleBridge
                ) ?: run {
                    if (isCancelled()) {
                        onConsole("Debug launch cancelled.\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                    } else {
                        notifyError(
                            project,
                            "Built .app bundle not found for '$scheme' ($configuration). Run a normal Build/Run once before using Debug Without Building."
                        )
                    }
                    return null
                }
            } else {
                reporter = XcodeBuildReporter(project, "Xcode Debug Build: $scheme", workDir) {
                    cancelled.set(true)
                    activeProcess.getAndSet(null)?.destroyForcibly()
                    session.stop()
                }
                reporterRef.set(reporter)

                val buildingMsg = "Building $scheme ($configuration) for ${device.name}..."
                onStatus(buildingMsg)
                onConsole("$buildingMsg\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                reporter.start(buildingMsg)

                XcodeAppRunProfileState.buildAndInstall(
                    xcodebuildPath = xcodebuildPath,
                    entry = entry,
                    scheme = scheme,
                    configuration = configuration,
                    device = device,
                    extraBuildArgs = extraArgs,
                    reporter = reporter,
                    isCancelled = isCancelled,
                    activeProcess = activeProcess,
                    logConsole = consoleBridge
                ) ?: run {
                    if (isCancelled()) {
                        reporter.finishBuild(false, "Debug build cancelled")
                        onConsole("Debug build cancelled.\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                    }
                    return null
                }
            }

            if (isCancelled()) {
                reporter?.finishBuild(false, "Debug build cancelled")
                return null
            }

            val debugPhaseId = "phase:debug-launch"
            val debugPhaseTitle = "Launch & attach lldb-dap"
            reporter?.startPhase(debugPhaseId, debugPhaseTitle)
            onStatus("Launching ${buildSettings.bundleIdentifier} for debugging...")
            onConsole("Launching ${buildSettings.bundleIdentifier} paused for debugging...\n", ConsoleViewContentType.SYSTEM_OUTPUT)

            val executableName = buildSettings.fullProductName.removeSuffix(".app")
            val executablePath = buildSettings.appPath.resolve(executableName).toString()

            val pid = launchPausedAndResolvePid(
                project = project,
                device = device,
                bundleIdentifier = buildSettings.bundleIdentifier,
                launchArgs = launchArgs,
                workDir = workDir,
                activeProcess = activeProcess,
                isCancelled = isCancelled,
                reporter = reporter,
                phaseId = debugPhaseId
            )
            if (pid == null) {
                reporter?.finishPhase(debugPhaseId, debugPhaseTitle, false)
                reporter?.finishBuild(
                    false,
                    if (isCancelled()) "Debug launch cancelled" else "Failed to launch app for debugging"
                )
                return null
            }

            reporter?.log(debugPhaseId, "Starting standalone lldb-dap session for PID $pid...\n")
            reporter?.finishPhase(debugPhaseId, debugPhaseTitle, true)
            reporter?.finishBuild(true, "Launched PID $pid for lldb-dap")

            return PreparedDebugTarget(
                device = device,
                pid = pid,
                appPath = buildSettings.appPath,
                executablePath = executablePath
            )
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            reporter?.reportError(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Debugger", msg)
            reporter?.finishBuild(false, "Debug launch failed: $msg")
            if (!isCancelled()) {
                onConsole("Debug launch failed: $msg\n", ConsoleViewContentType.ERROR_OUTPUT)
                notifyError(project, msg)
            }
            return null
        } finally {
            activeProcess.set(null)
        }
    }

    private fun launchPausedAndResolvePid(
        project: Project,
        device: AppleDeviceService.AppleDevice,
        bundleIdentifier: String,
        launchArgs: List<String>,
        workDir: Path,
        activeProcess: AtomicReference<Process?>,
        isCancelled: () -> Boolean,
        reporter: XcodeBuildReporter?,
        phaseId: String
    ): Int? {
        return if (device.isPhysical) {
            val jsonFile = Files.createTempFile("kift-devicectl-launch-", ".json")
            try {
                val cmd = buildPhysicalDebugLaunchArgs(device, bundleIdentifier, jsonFile, launchArgs)
                reporter?.log(phaseId, "Running: ${cmd.joinToString(" ")}\n")
                val capture = XcodeAppRunProfileState.runCaptureCommand(cmd, workDir, 60L, activeProcess, isCancelled)
                if (isCancelled()) return null
                if (capture == null || capture.exitCode != 0) {
                    val err = capture?.stderr?.takeIf { it.isNotBlank() }
                        ?: "devicectl debug launch failed (exit ${capture?.exitCode})."
                    reporter?.reportError(phaseId, "Debug Launch", err.trim(), err)
                    notifyError(project, err.trim())
                    return null
                }
                val jsonText = if (Files.exists(jsonFile)) Files.readString(jsonFile) else ""
                val pid = parseDevicectlLaunchPid(jsonText)
                if (pid == null) {
                    val msg = "Could not determine launched process PID from `devicectl` output."
                    reporter?.reportError(phaseId, "Debug Launch", msg, jsonText)
                    notifyError(project, msg)
                }
                pid
            } finally {
                try {
                    Files.deleteIfExists(jsonFile)
                } catch (_: Exception) {
                }
            }
        } else {
            val cmd = buildSimulatorDebugLaunchArgs(device, bundleIdentifier, launchArgs)
            reporter?.log(phaseId, "Running: ${cmd.joinToString(" ")}\n")
            val capture = XcodeAppRunProfileState.runCaptureCommand(cmd, workDir, 60L, activeProcess, isCancelled)
            if (isCancelled()) return null
            if (capture == null || capture.exitCode != 0) {
                val err = capture?.stderr?.takeIf { it.isNotBlank() }
                    ?: "simctl debug launch failed (exit ${capture?.exitCode})."
                reporter?.reportError(phaseId, "Debug Launch", err.trim(), err)
                notifyError(project, err.trim())
                return null
            }
            val pid = parseSimctlLaunchPid(capture.stdout) ?: parseSimctlLaunchPid(capture.stderr)
            if (pid == null) {
                val msg = "Could not determine launched process PID from `simctl launch` output: ${capture.stdout.trim()}"
                reporter?.reportError(phaseId, "Debug Launch", msg, capture.stdout + capture.stderr)
                notifyError(project, msg)
            }
            pid
        }
    }

    private fun notifyError(project: Project, message: String) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            NotificationGroupManager.getInstance()
                .getNotificationGroup("Kift")
                .createNotification("Xcode Debug", message, NotificationType.ERROR)
                .notify(project)
        }
    }

    companion object {
        private val SIMCTL_PID_REGEX = Regex(":\\s*(\\d+)\\s*$")

        internal fun buildSimulatorDebugLaunchArgs(
            device: AppleDeviceService.AppleDevice,
            bundleIdentifier: String,
            launchArgs: List<String>
        ): List<String> = buildList {
            add("/usr/bin/xcrun")
            add("simctl")
            add("launch")
            add("--terminate-running-process")
            add("--wait-for-debugger")
            add(device.udid)
            add(bundleIdentifier)
            addAll(launchArgs)
        }

        internal fun buildPhysicalDebugLaunchArgs(
            device: AppleDeviceService.AppleDevice,
            bundleIdentifier: String,
            jsonOutputPath: Path,
            launchArgs: List<String>
        ): List<String> = buildList {
            add("/usr/bin/xcrun")
            add("devicectl")
            add("device")
            add("process")
            add("launch")
            add("--terminate-existing")
            add("--start-stopped")
            add("--json-output")
            add(jsonOutputPath.toString())
            add("--device")
            add(device.devicectlIdentifier)
            add(bundleIdentifier)
            addAll(launchArgs)
        }

        internal fun parseSimctlLaunchPid(output: String): Int? {
            var matchedPid: Int? = null
            for (line in output.lineSequence()) {
                val match = SIMCTL_PID_REGEX.find(line.trim()) ?: continue
                matchedPid = match.groupValues[1].toIntOrNull()
            }
            return matchedPid
        }

        internal fun parseDevicectlLaunchPid(json: String): Int? {
            if (json.isBlank()) return null
            return try {
                val root = JsonParser.parseString(json).asJsonObject
                val result = root.getAsJsonObject("result") ?: return null
                val process = result.getAsJsonObject("process") ?: return null
                process.get("processIdentifier")?.asInt
            } catch (_: Exception) {
                null
            }
        }
    }
}
