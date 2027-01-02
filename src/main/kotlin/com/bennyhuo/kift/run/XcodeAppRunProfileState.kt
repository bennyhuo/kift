package com.bennyhuo.kift.run

import com.bennyhuo.kift.console.AppleConsoleView
import com.bennyhuo.kift.console.AppleLogEntry
import com.bennyhuo.kift.console.AppleLogSourceProcessHandler
import com.bennyhuo.kift.console.AppleUnifiedLogStreamer
import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Executes `xcodebuild` -> install (`devicectl` / `simctl`) -> launch for [XcodeAppRunConfiguration],
 * reporting structured compiler diagnostics to the Build Tool Window while streaming app runtime output
 * to the Run Console.
 */
class XcodeAppRunProfileState(
    environment: ExecutionEnvironment,
    private val config: XcodeAppRunConfiguration
) : CommandLineState(environment) {

    data class BuildSettings(
        val targetBuildDir: String,
        val fullProductName: String,
        val bundleIdentifier: String
    ) {
        val appPath: Path get() = Path.of(targetBuildDir, fullProductName)
    }

    data class CaptureResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    override fun createConsole(executor: Executor): ConsoleView =
        AppleConsoleView(environment.project)

    override fun startProcess(): ProcessHandler {
        val xcodebuildPath = CompileCommandsGenerator.findTool("xcodebuild")
            ?: throw ExecutionException("`xcodebuild` was not found via `xcrun --find xcodebuild`.")
        val entry = config.resolveWorkspacePath()
        val scheme = config.scheme
        val configuration = config.configuration
        val selectedDevice = (environment.executionTarget as? AppleExecutionTarget.DeviceTarget)?.device
        val extraArgs = splitCommandArgs(config.extraBuildArgs)
        val launchArgs = splitCommandArgs(config.launchArgs)
        val skipBuild = environment.executor.id == XcodeRunWithoutBuildExecutor.EXECUTOR_ID

        return XcodeDeviceProcessHandler(
            project = environment.project,
            xcodebuildPath = xcodebuildPath,
            entry = entry,
            scheme = scheme,
            configuration = configuration,
            selectedDevice = selectedDevice,
            extraBuildArgs = extraArgs,
            launchArgs = launchArgs,
            skipBuild = skipBuild
        )
    }

    private class XcodeDeviceProcessHandler(
        private val project: Project,
        private val xcodebuildPath: String,
        private val entry: Path,
        private val scheme: String,
        private val configuration: String,
        private val selectedDevice: AppleDeviceService.AppleDevice?,
        private val extraBuildArgs: List<String>,
        private val launchArgs: List<String>,
        private val skipBuild: Boolean
    ) : ProcessHandler(), AppleLogSourceProcessHandler {

        private val cancelled = AtomicBoolean(false)
        private val activeProcess = AtomicReference<Process?>()
        private val unifiedLogStreamer = AtomicReference<AppleUnifiedLogStreamer?>()
        private val structuredListeners = CopyOnWriteArrayList<(AppleLogEntry) -> Unit>()

        override fun addStructuredLogListener(listener: (AppleLogEntry) -> Unit) {
            structuredListeners.addIfAbsent(listener)
        }

        override fun removeStructuredLogListener(listener: (AppleLogEntry) -> Unit) {
            structuredListeners.remove(listener)
        }

        override fun startNotify() {
            super.startNotify()
            ApplicationManager.getApplication().executeOnPooledThread {
                var exitCode = 1
                var reporter: XcodeBuildReporter? = null
                try {
                    val outcome = runPipeline { reporter = it }
                    exitCode = outcome
                } catch (t: Throwable) {
                    val msg = t.message ?: t.javaClass.simpleName
                    if (!cancelled.get()) {
                        logSystem("Unexpected error: $msg\n", ProcessOutputTypes.STDERR)
                        reporter?.reportError(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Xcode Build", msg)
                        reporter?.finishBuild(false, "Build failed: $msg")
                    } else {
                        reporter?.finishBuild(false, "Build cancelled")
                    }
                } finally {
                    unifiedLogStreamer.getAndSet(null)?.stop()
                    activeProcess.set(null)
                    notifyProcessTerminated(exitCode)
                }
            }
        }

        private fun runPipeline(onReporterCreated: (XcodeBuildReporter) -> Unit): Int {
            val device = selectedDevice
                ?: AppleDeviceService.resolveFallbackDevice(AppleDeviceService.getInstance().listDevicesBlocking())
            if (device == null) {
                logSystem(
                    "No iOS device or simulator selected or available. Connect a physical iOS device or install an iOS Simulator runtime in Xcode, then refresh the toolbar device selector.\n",
                    ProcessOutputTypes.STDERR
                )
                return 1
            }
            AppleDeviceService.getInstance().recordDeviceUsed(device)

            val workDir = entry.parent ?: entry
            logSystem("Target workspace: $entry (scheme: $scheme, configuration: $configuration)\n")
            val kindLabel = if (device.isPhysical) "Physical Device" else "Simulator"
            logSystem("Target $kindLabel: ${device.displayLabel()} [${device.udid}]\n")

            val buildSettings = if (skipBuild) {
                logSystem("Running scheme '$scheme' without building (reusing existing .app bundle)...\n")
                prepareWithoutBuild(
                    xcodebuildPath = xcodebuildPath,
                    entry = entry,
                    scheme = scheme,
                    configuration = configuration,
                    device = device,
                    extraBuildArgs = extraBuildArgs,
                    isCancelled = { cancelled.get() },
                    activeProcess = activeProcess,
                    logConsole = ::logSystem
                ) ?: return if (cancelled.get()) 130 else 1
            } else {
                val reporter = XcodeBuildReporter(project, "Xcode Build: $scheme", workDir) {
                    destroyProcessImpl()
                }
                onReporterCreated(reporter)
                reporter.start("Building $scheme ($configuration) for ${device.name}...")
                logSystem("Building scheme '$scheme' (see the Build tool window for structured progress & diagnostics)...\n")

                val built = buildAndInstall(
                    xcodebuildPath = xcodebuildPath,
                    entry = entry,
                    scheme = scheme,
                    configuration = configuration,
                    device = device,
                    extraBuildArgs = extraBuildArgs,
                    reporter = reporter,
                    isCancelled = { cancelled.get() },
                    activeProcess = activeProcess,
                    logConsole = ::logSystem
                ) ?: return if (cancelled.get()) 130 else 1

                val warnings = reporter.parser.warningCount
                val summary = if (warnings > 0) {
                    "Build & install succeeded ($warnings warning(s))"
                } else {
                    "Build & install succeeded"
                }
                reporter.finishBuild(true, summary)
                built
            }

            val launchCmd = if (device.isPhysical) {
                logSystem("Launching ${buildSettings.bundleIdentifier} on ${device.name}...\n")
                buildPhysicalLaunchArgs(device, buildSettings.bundleIdentifier, launchArgs)
            } else {
                logSystem("Launching ${buildSettings.bundleIdentifier} on simulator ${device.name}...\n")
                buildSimulatorLaunchArgs(device, buildSettings.bundleIdentifier, launchArgs)
            }

            // Stream structured Simulator OSLog (os.Logger / os_log) alongside stdio output.
            val executableName = buildSettings.fullProductName.removeSuffix(".app")
            val streamer = if (!device.isPhysical && executableName.isNotBlank()) {
                AppleUnifiedLogStreamer(
                    simulatorUdid = device.udid,
                    initialPid = null,
                    processName = executableName
                ) { entry ->
                    for (listener in structuredListeners) {
                        listener(entry)
                    }
                }.also {
                    unifiedLogStreamer.set(it)
                    it.start()
                }
            } else {
                null
            }

            var resolvedPid = false
            return try {
                runStreamingRaw(launchCmd, workDir, activeProcess, { cancelled.get() }) { chunk, isErr ->
                    if (streamer != null && !resolvedPid) {
                        extractLaunchedPid(chunk, buildSettings.bundleIdentifier)?.let { pid ->
                            streamer.updateExpectedPid(pid)
                            resolvedPid = true
                        }
                    }
                    notifyTextAvailable(chunk, if (isErr) ProcessOutputTypes.STDERR else ProcessOutputTypes.STDOUT)
                }
            } finally {
                unifiedLogStreamer.getAndSet(null)?.stop()
            }
        }

        private fun logSystem(text: String, type: Key<*> = ProcessOutputTypes.SYSTEM) {
            notifyTextAvailable(text, type)
        }

        override fun destroyProcessImpl() {
            cancelled.set(true)
            unifiedLogStreamer.getAndSet(null)?.stop()
            activeProcess.getAndSet(null)?.destroyForcibly()
        }

        override fun detachProcessImpl() {
            cancelled.set(true)
            unifiedLogStreamer.getAndSet(null)?.stop()
            activeProcess.set(null)
            notifyProcessDetached()
        }

        override fun detachIsDefault(): Boolean = false

        override fun getProcessInput(): OutputStream? = null
    }

    internal data class BuildSettingsCacheKey(
        val entry: String,
        val scheme: String,
        val configuration: String,
        val destinationUdid: String,
        val extraBuildArgs: List<String>
    )

    companion object {
        private val NSLOG_PID_REGEX = Regex("\\[(\\d+):[0-9a-fA-Fx]+]")
        private val buildSettingsCache = ConcurrentHashMap<BuildSettingsCacheKey, BuildSettings>()

        internal fun makeCacheKey(
            entry: Path,
            scheme: String,
            configuration: String,
            destinationUdid: String,
            extraBuildArgs: List<String>
        ): BuildSettingsCacheKey = BuildSettingsCacheKey(
            entry = entry.toAbsolutePath().normalize().toString(),
            scheme = scheme,
            configuration = configuration,
            destinationUdid = destinationUdid,
            extraBuildArgs = extraBuildArgs.toList()
        )

        internal fun lookupCachedBuildSettings(key: BuildSettingsCacheKey): BuildSettings? {
            val cached = buildSettingsCache[key] ?: return null
            if (Files.exists(cached.appPath)) {
                return cached
            }
            buildSettingsCache.remove(key, cached)
            return null
        }

        internal fun cacheBuildSettings(key: BuildSettingsCacheKey, settings: BuildSettings) {
            buildSettingsCache[key] = settings
        }

        internal fun clearBuildSettingsCache() {
            buildSettingsCache.clear()
        }

        internal fun extractLaunchedPid(chunk: String, bundleIdentifier: String): Int? {
            for (line in chunk.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("$bundleIdentifier:")) {
                    trimmed.substringAfter(':').trim().toIntOrNull()?.let { return it }
                }
                NSLOG_PID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
            }
            return null
        }

        /**
         * Resolves a previously built `.app` bundle (from cache or `xcodebuild -showBuildSettings`)
         * and installs it onto [device] without running `xcodebuild build`.
         */
        internal fun prepareWithoutBuild(
            xcodebuildPath: String,
            entry: Path,
            scheme: String,
            configuration: String,
            device: AppleDeviceService.AppleDevice,
            extraBuildArgs: List<String>,
            isCancelled: () -> Boolean,
            activeProcess: AtomicReference<Process?>,
            logConsole: (String, Key<*>) -> Unit
        ): BuildSettings? {
            val workDir = entry.parent ?: entry
            val cacheKey = makeCacheKey(entry, scheme, configuration, device.udid, extraBuildArgs)
            val buildSettings = lookupCachedBuildSettings(cacheKey)?.also { cached ->
                logConsole("Using cached app bundle: ${cached.appPath}\n", ProcessOutputTypes.SYSTEM)
            } ?: run {
                logConsole("Resolving existing build output via xcodebuild -showBuildSettings...\n", ProcessOutputTypes.SYSTEM)
                val settingsArgs = buildXcodeBuildArgs(entry, scheme, configuration, device.udid, extraBuildArgs, "-showBuildSettings")
                val settingsResult = runCaptureCommand(listOf(xcodebuildPath) + settingsArgs, workDir, 60L, activeProcess, isCancelled)
                if (isCancelled()) return null
                val parsed = if (settingsResult != null && settingsResult.exitCode == 0) {
                    parseBuildSettings(settingsResult.stdout)
                } else {
                    null
                }
                if (parsed == null || !Files.exists(parsed.appPath)) {
                    val expected = parsed?.appPath?.toString() ?: "unknown"
                    val msg = "Built .app bundle not found ($expected). Run a normal Build/Run for scheme '$scheme' ($configuration) at least once before using Run/Debug Without Building."
                    logConsole("$msg\n", ProcessOutputTypes.STDERR)
                    return null
                }
                cacheBuildSettings(cacheKey, parsed)
                logConsole("Found existing app bundle: ${parsed.appPath}\n", ProcessOutputTypes.SYSTEM)
                parsed
            }

            return if (installBuiltApp(workDir, device, buildSettings, null, isCancelled, activeProcess, logConsole)) {
                buildSettings
            } else {
                null
            }
        }

        internal fun buildAndInstall(
            xcodebuildPath: String,
            entry: Path,
            scheme: String,
            configuration: String,
            device: AppleDeviceService.AppleDevice,
            extraBuildArgs: List<String>,
            reporter: XcodeBuildReporter,
            isCancelled: () -> Boolean,
            activeProcess: AtomicReference<Process?>,
            logConsole: (String, Key<*>) -> Unit
        ): BuildSettings? {
            val workDir = entry.parent ?: entry
            val buildArgs = buildXcodeBuildArgs(entry, scheme, configuration, device.udid, extraBuildArgs, "build")
            val buildCmd = listOf(xcodebuildPath) + buildArgs
            reporter.log(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Running: ${buildCmd.joinToString(" ")}\n")

            val parserLock = Any()
            val buildExit = runStreamingLines(buildCmd, workDir, activeProcess, isCancelled) { line, isErr ->
                synchronized(parserLock) {
                    reporter.parser.acceptLine(line, isErr)
                }
            }
            if (isCancelled()) {
                reporter.finishBuild(false, "Build cancelled")
                return null
            }
            if (buildExit != 0) {
                val errCount = reporter.parser.errorCount
                val warnCount = reporter.parser.warningCount
                val msg = "xcodebuild failed with exit code $buildExit ($errCount error(s), $warnCount warning(s))."
                logConsole("$msg\n", ProcessOutputTypes.STDERR)
                reporter.finishBuild(false, msg)
                return null
            }

            val settingsArgs = buildXcodeBuildArgs(entry, scheme, configuration, device.udid, extraBuildArgs, "-showBuildSettings")
            val settingsResult = runCaptureCommand(listOf(xcodebuildPath) + settingsArgs, workDir, 60L, activeProcess, isCancelled)
            if (isCancelled()) {
                reporter.finishBuild(false, "Build cancelled")
                return null
            }
            val buildSettings = if (settingsResult != null && settingsResult.exitCode == 0) {
                parseBuildSettings(settingsResult.stdout)
            } else {
                null
            }
            if (buildSettings == null || !Files.exists(buildSettings.appPath)) {
                val msg = "Built .app bundle not found (parsed=${buildSettings?.appPath}). Ensure scheme `$scheme` produces an iOS application."
                logConsole("$msg\n", ProcessOutputTypes.STDERR)
                reporter.reportError(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Xcode Build", msg)
                reporter.finishBuild(false, "Built .app bundle not found")
                return null
            }

            val cacheKey = makeCacheKey(entry, scheme, configuration, device.udid, extraBuildArgs)
            cacheBuildSettings(cacheKey, buildSettings)

            return if (installBuiltApp(workDir, device, buildSettings, reporter, isCancelled, activeProcess, logConsole)) {
                buildSettings
            } else {
                null
            }
        }

        private fun installBuiltApp(
            workDir: Path,
            device: AppleDeviceService.AppleDevice,
            buildSettings: BuildSettings,
            reporter: XcodeBuildReporter?,
            isCancelled: () -> Boolean,
            activeProcess: AtomicReference<Process?>,
            logConsole: (String, Key<*>) -> Unit
        ): Boolean {
            val installPhaseId = "phase:install"
            val installTitle = "Install ${buildSettings.fullProductName}"
            reporter?.startPhase(installPhaseId, installTitle)

            if (!device.isPhysical) {
                if (!device.isBooted) {
                    logConsole("Booting simulator ${device.name}...\n", ProcessOutputTypes.SYSTEM)
                    reporter?.log(installPhaseId, "Booting simulator ${device.name}...\n")
                    runCaptureCommand(listOf("/usr/bin/xcrun", "simctl", "boot", device.udid), null, 30L, activeProcess, isCancelled)
                    runCaptureCommand(listOf("/usr/bin/xcrun", "simctl", "bootstatus", device.udid, "-b"), null, 60L, activeProcess, isCancelled)
                }
                if (isCancelled()) {
                    reporter?.finishPhase(installPhaseId, installTitle, false)
                    reporter?.finishBuild(false, "Build cancelled")
                    return false
                }
                try {
                    // Launch the Simulator app paired with the active Xcode toolchain.
                    val simulatorApp = CompileCommandsGenerator.activeSimulatorApp()?.toString() ?: "Simulator"
                    ProcessBuilder("/usr/bin/open", "-a", simulatorApp, "--args", "-CurrentDeviceUDID", device.udid)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                } catch (_: IOException) {
                }
            }

            logConsole("Installing ${buildSettings.fullProductName} (${buildSettings.bundleIdentifier})...\n", ProcessOutputTypes.SYSTEM)
            val installCmd = if (device.isPhysical) {
                buildPhysicalInstallArgs(device, buildSettings.appPath)
            } else {
                buildSimulatorInstallArgs(device, buildSettings.appPath)
            }
            val installExit = runStreamingLines(installCmd, workDir, activeProcess, isCancelled) { line, isErr ->
                reporter?.log(installPhaseId, "$line\n", isErr)
                if (reporter == null && line.isNotBlank() && isErr) {
                    logConsole("$line\n", ProcessOutputTypes.STDERR)
                }
            }
            if (isCancelled()) {
                reporter?.finishPhase(installPhaseId, installTitle, false)
                reporter?.finishBuild(false, "Install cancelled")
                return false
            }
            if (installExit != 0) {
                val targetDesc = if (device.isPhysical) "device" else "simulator"
                val msg = "Failed to install ${buildSettings.appPath} onto $targetDesc ${device.udid} (exit $installExit)."
                logConsole("$msg\n", ProcessOutputTypes.STDERR)
                reporter?.reportError(installPhaseId, "Install", msg)
                reporter?.finishPhase(installPhaseId, installTitle, false)
                reporter?.finishBuild(false, "Install failed")
                return false
            }

            reporter?.finishPhase(installPhaseId, installTitle, true)
            return true
        }

        internal fun runStreamingLines(
            command: List<String>,
            workDir: Path?,
            activeProcess: AtomicReference<Process?>,
            isCancelled: () -> Boolean,
            onLine: (String, Boolean) -> Unit
        ): Int {
            val pb = ProcessBuilder(command)
            if (workDir != null && Files.isDirectory(workDir)) {
                pb.directory(workDir.toFile())
            }
            val process = pb.start()
            activeProcess.set(process)
            if (isCancelled()) {
                process.destroyForcibly()
                return 130
            }

            val stdoutThread = Thread { pumpLines(process.inputStream) { onLine(it, false) } }
            val stderrThread = Thread { pumpLines(process.errorStream) { onLine(it, true) } }
            stdoutThread.isDaemon = true
            stderrThread.isDaemon = true
            stdoutThread.start()
            stderrThread.start()

            val exit = try {
                process.waitFor()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroyForcibly()
                130
            } finally {
                activeProcess.compareAndSet(process, null)
            }
            stdoutThread.join(1500)
            stderrThread.join(1500)
            return exit
        }

        internal fun runStreamingRaw(
            command: List<String>,
            workDir: Path?,
            activeProcess: AtomicReference<Process?>,
            isCancelled: () -> Boolean,
            onChunk: (String, Boolean) -> Unit
        ): Int {
            val pb = ProcessBuilder(command)
            if (workDir != null && Files.isDirectory(workDir)) {
                pb.directory(workDir.toFile())
            }
            val process = pb.start()
            activeProcess.set(process)
            if (isCancelled()) {
                process.destroyForcibly()
                return 130
            }

            val stdoutThread = Thread { pumpRaw(process.inputStream) { onChunk(it, false) } }
            val stderrThread = Thread { pumpRaw(process.errorStream) { onChunk(it, true) } }
            stdoutThread.isDaemon = true
            stderrThread.isDaemon = true
            stdoutThread.start()
            stderrThread.start()

            val exit = try {
                process.waitFor()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroyForcibly()
                130
            } finally {
                activeProcess.compareAndSet(process, null)
            }
            stdoutThread.join(1500)
            stderrThread.join(1500)
            return exit
        }

        internal fun runCaptureCommand(
            command: List<String>,
            workDir: Path?,
            timeoutSeconds: Long,
            activeProcess: AtomicReference<Process?>,
            isCancelled: () -> Boolean
        ): CaptureResult? {
            val pb = ProcessBuilder(command)
            if (workDir != null && Files.isDirectory(workDir)) {
                pb.directory(workDir.toFile())
            }
            val process = pb.start()
            activeProcess.set(process)
            if (isCancelled()) {
                process.destroyForcibly()
                return null
            }

            val stdoutBuf = StringBuilder()
            val stderrBuf = StringBuilder()
            val stdoutThread = Thread {
                stdoutBuf.append(String(process.inputStream.readAllBytes(), StandardCharsets.UTF_8))
            }.apply { isDaemon = true; start() }
            val stderrThread = Thread {
                stderrBuf.append(String(process.errorStream.readAllBytes(), StandardCharsets.UTF_8))
            }.apply { isDaemon = true; start() }

            return try {
                val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    null
                } else {
                    stdoutThread.join(1500)
                    stderrThread.join(1500)
                    CaptureResult(process.exitValue(), stdoutBuf.toString(), stderrBuf.toString())
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroyForcibly()
                null
            } finally {
                activeProcess.compareAndSet(process, null)
            }
        }

        private fun pumpLines(stream: InputStream, onLine: (String) -> Unit) {
            try {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        onLine(line)
                    }
                }
            } catch (_: IOException) {
            }
        }

        private fun pumpRaw(stream: InputStream, onChunk: (String) -> Unit) {
            try {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                    val buf = CharArray(2048)
                    while (true) {
                        val read = reader.read(buf)
                        if (read < 0) break
                        onChunk(String(buf, 0, read))
                    }
                }
            } catch (_: IOException) {
            }
        }

        internal fun buildPhysicalInstallArgs(
            device: AppleDeviceService.AppleDevice,
            appPath: Path
        ): List<String> = listOf(
            "/usr/bin/xcrun",
            "devicectl",
            "device",
            "install",
            "app",
            "--device",
            device.devicectlIdentifier,
            appPath.toString()
        )

        internal fun buildPhysicalLaunchArgs(
            device: AppleDeviceService.AppleDevice,
            bundleIdentifier: String,
            launchArgs: List<String>
        ): List<String> = buildList {
            add("/usr/bin/xcrun")
            add("devicectl")
            add("device")
            add("process")
            add("launch")
            add("--terminate-existing")
            add("--console")
            add("--device")
            add(device.devicectlIdentifier)
            add(bundleIdentifier)
            addAll(launchArgs)
        }

        internal fun buildSimulatorInstallArgs(
            device: AppleDeviceService.AppleDevice,
            appPath: Path
        ): List<String> = listOf(
            "/usr/bin/xcrun",
            "simctl",
            "install",
            device.udid,
            appPath.toString()
        )

        internal fun buildSimulatorLaunchArgs(
            device: AppleDeviceService.AppleDevice,
            bundleIdentifier: String,
            launchArgs: List<String>
        ): List<String> = buildList {
            add("/usr/bin/xcrun")
            add("simctl")
            add("launch")
            add("--terminate-running-process")
            add("--console-pty")
            add(device.udid)
            add(bundleIdentifier)
            addAll(launchArgs)
        }

        internal fun buildXcodeBuildArgs(
            entry: Path,
            scheme: String,
            configuration: String,
            destinationUdid: String,
            extraArgs: List<String>,
            action: String
        ): List<String> {
            val isWorkspace = entry.fileName?.toString().orEmpty().endsWith(".xcworkspace", ignoreCase = true)
            return buildList {
                add(if (isWorkspace) "-workspace" else "-project")
                add(entry.toString())
                add("-scheme")
                add(scheme)
                add("-configuration")
                add(configuration)
                add("-destination")
                add("id=$destinationUdid")
                addAll(extraArgs)
                add(action)
            }
        }

        internal fun parseBuildSettings(output: String): BuildSettings? {
            var targetBuildDir: String? = null
            var fullProductName: String? = null
            var bundleId: String? = null
            var insideSettings = false

            for (rawLine in output.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.startsWith("Build settings for action ")) {
                    insideSettings = true
                    continue
                }
                val eq = rawLine.indexOf(" = ")
                if (eq <= 0) continue
                val key = rawLine.substring(0, eq).trim()
                val value = rawLine.substring(eq + 3).trim()
                when (key) {
                    "TARGET_BUILD_DIR" -> if (insideSettings || targetBuildDir == null) targetBuildDir = value
                    "FULL_PRODUCT_NAME" -> if (insideSettings || fullProductName == null) fullProductName = value
                    "PRODUCT_BUNDLE_IDENTIFIER" -> if (insideSettings || bundleId == null) bundleId = value
                }
            }
            if (targetBuildDir.isNullOrBlank() || fullProductName.isNullOrBlank() || bundleId.isNullOrBlank()) {
                return null
            }
            return BuildSettings(targetBuildDir, fullProductName, bundleId)
        }

        internal fun splitCommandArgs(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            val result = mutableListOf<String>()
            val current = StringBuilder()
            var quote: Char? = null
            var escaped = false
            var hasToken = false

            for (ch in raw) {
                when {
                    escaped -> {
                        current.append(ch)
                        escaped = false
                        hasToken = true
                    }
                    ch == '\\' && quote != '\'' -> {
                        escaped = true
                        hasToken = true
                    }
                    quote != null -> {
                        if (ch == quote) {
                            quote = null
                        } else {
                            current.append(ch)
                        }
                    }
                    ch == '"' || ch == '\'' -> {
                        quote = ch
                        hasToken = true
                    }
                    ch.isWhitespace() -> {
                        if (hasToken) {
                            result.add(current.toString())
                            current.clear()
                            hasToken = false
                        }
                    }
                    else -> {
                        current.append(ch)
                        hasToken = true
                    }
                }
            }
            if (hasToken) {
                result.add(current.toString())
            }
            return result
        }
    }
}
