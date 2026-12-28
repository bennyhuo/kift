package com.bennyhuo.kift.run

import com.bennyhuo.kift.debug.LldbDapConfigBuilder
import com.bennyhuo.kift.debug.LldbDapDebugProcess
import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import com.google.gson.JsonParser
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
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
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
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
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is XcodeAppRunConfiguration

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

        val promise = AsyncPromise<RunContentDescriptor?>()
        val cancelled = AtomicBoolean(false)
        val activeProcess = AtomicReference<Process?>()

        ApplicationManager.getApplication().executeOnPooledThread {
            val workDir = entry.parent ?: entry
            var reporter: XcodeBuildReporter? = null
            try {
                val device = selectedDevice
                    ?: AppleDeviceService.resolveFallbackDevice(AppleDeviceService.getInstance().listDevicesBlocking())
                if (device == null) {
                    val msg = "No iOS device or simulator selected or available for debugging."
                    notifyError(project, msg)
                    promise.setResult(null)
                    return@executeOnPooledThread
                }
                AppleDeviceService.getInstance().recordDeviceUsed(device)

                reporter = XcodeBuildReporter(project, "Xcode Debug Build: $scheme", workDir) {
                    cancelled.set(true)
                    activeProcess.getAndSet(null)?.destroyForcibly()
                }
                reporter.start("Building $scheme ($configuration) for ${device.name}...")

                val buildSettings = XcodeAppRunProfileState.buildAndInstall(
                    xcodebuildPath = xcodebuildPath,
                    entry = entry,
                    scheme = scheme,
                    configuration = configuration,
                    device = device,
                    extraBuildArgs = extraArgs,
                    reporter = reporter,
                    isCancelled = { cancelled.get() },
                    activeProcess = activeProcess,
                    logConsole = { _, _ -> }
                ) ?: run {
                    if (cancelled.get()) {
                        reporter.finishBuild(false, "Debug build cancelled")
                    }
                    promise.setResult(null)
                    return@executeOnPooledThread
                }

                val debugPhaseId = "phase:debug-launch"
                val debugPhaseTitle = "Launch & attach lldb-dap"
                reporter.startPhase(debugPhaseId, debugPhaseTitle)

                val executableName = buildSettings.fullProductName.removeSuffix(".app")
                val executablePath = buildSettings.appPath.resolve(executableName).toString()

                val pid = launchPausedAndResolvePid(
                    project = project,
                    device = device,
                    bundleIdentifier = buildSettings.bundleIdentifier,
                    launchArgs = launchArgs,
                    workDir = workDir,
                    activeProcess = activeProcess,
                    isCancelled = { cancelled.get() },
                    reporter = reporter,
                    phaseId = debugPhaseId
                )
                if (pid == null) {
                    reporter.finishPhase(debugPhaseId, debugPhaseTitle, false)
                    reporter.finishBuild(false, "Failed to launch app for debugging")
                    promise.setResult(null)
                    return@executeOnPooledThread
                }

                reporter.log(debugPhaseId, "Starting standalone lldb-dap session for PID $pid...\n")
                reporter.finishPhase(debugPhaseId, debugPhaseTitle, true)
                reporter.finishBuild(true, "Launched PID $pid for lldb-dap")

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) {
                        promise.setResult(null)
                        return@invokeLater
                    }
                    try {
                        val starter = object : XDebugProcessStarter() {
                            override fun start(session: XDebugSession): XDebugProcess =
                                LldbDapDebugProcess(
                                    session = session,
                                    device = device,
                                    pid = pid,
                                    appPath = buildSettings.appPath,
                                    executablePath = executablePath,
                                    lldbDapPath = lldbDapPath
                                )
                        }
                        val descriptor = XDebuggerManager.getInstance(project)
                            .newSessionBuilder(starter)
                            .environment(environment)
                            .sessionName(config.name)
                            .showTab(true)
                            .startSession()
                            .runContentDescriptor
                        promise.setResult(descriptor)
                    } catch (e: ExecutionException) {
                        val msg = e.message ?: "Failed to start lldb-dap session for PID $pid."
                        reporter.reportError(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Debugger", msg)
                        notifyError(project, msg)
                        promise.setResult(null)
                    }
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                reporter?.reportError(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Debugger", msg)
                reporter?.finishBuild(false, "Debug launch failed: $msg")
                if (!cancelled.get()) {
                    notifyError(project, msg)
                }
                promise.setResult(null)
            } finally {
                activeProcess.set(null)
            }
        }

        return promise
    }

    private fun launchPausedAndResolvePid(
        project: Project,
        device: AppleDeviceService.AppleDevice,
        bundleIdentifier: String,
        launchArgs: List<String>,
        workDir: Path,
        activeProcess: AtomicReference<Process?>,
        isCancelled: () -> Boolean,
        reporter: XcodeBuildReporter,
        phaseId: String
    ): Int? {
        return if (device.isPhysical) {
            val jsonFile = Files.createTempFile("kift-devicectl-launch-", ".json")
            try {
                val cmd = buildPhysicalDebugLaunchArgs(device, bundleIdentifier, jsonFile, launchArgs)
                reporter.log(phaseId, "Running: ${cmd.joinToString(" ")}\n")
                val capture = XcodeAppRunProfileState.runCaptureCommand(cmd, workDir, 60L, activeProcess, isCancelled)
                if (isCancelled()) return null
                if (capture == null || capture.exitCode != 0) {
                    val err = capture?.stderr?.takeIf { it.isNotBlank() }
                        ?: "devicectl debug launch failed (exit ${capture?.exitCode})."
                    reporter.reportError(phaseId, "Debug Launch", err.trim(), err)
                    notifyError(project, err.trim())
                    return null
                }
                val jsonText = if (Files.exists(jsonFile)) Files.readString(jsonFile) else ""
                val pid = parseDevicectlLaunchPid(jsonText)
                if (pid == null) {
                    val msg = "Could not determine launched process PID from `devicectl` output."
                    reporter.reportError(phaseId, "Debug Launch", msg, jsonText)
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
            reporter.log(phaseId, "Running: ${cmd.joinToString(" ")}\n")
            val capture = XcodeAppRunProfileState.runCaptureCommand(cmd, workDir, 60L, activeProcess, isCancelled)
            if (isCancelled()) return null
            if (capture == null || capture.exitCode != 0) {
                val err = capture?.stderr?.takeIf { it.isNotBlank() }
                    ?: "simctl debug launch failed (exit ${capture?.exitCode})."
                reporter.reportError(phaseId, "Debug Launch", err.trim(), err)
                notifyError(project, err.trim())
                return null
            }
            val pid = parseSimctlLaunchPid(capture.stdout) ?: parseSimctlLaunchPid(capture.stderr)
            if (pid == null) {
                val msg = "Could not determine launched process PID from `simctl launch` output: ${capture.stdout.trim()}"
                reporter.reportError(phaseId, "Debug Launch", msg, capture.stdout + capture.stderr)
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
