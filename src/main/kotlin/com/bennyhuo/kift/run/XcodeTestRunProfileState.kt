package com.bennyhuo.kift.run

import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.Location
import com.intellij.execution.PsiLocation
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.SMTestLocator
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Executes `xcodebuild test` for [XcodeTestRunConfiguration] and streams parsed XCTest /
 * Swift Testing events into IntelliJ's native `SMTRunnerConsoleView` test tree.
 */
class XcodeTestRunProfileState(
    environment: ExecutionEnvironment,
    private val config: XcodeTestRunConfiguration
) : CommandLineState(environment) {

    override fun createConsole(executor: Executor): ConsoleView {
        val props = XcodeTestConsoleProperties(config, executor)
        return SMTestRunnerConnectionUtil.createConsole("KiftXCTest", props)
    }

    override fun startProcess(): ProcessHandler {
        val xcodebuildPath = CompileCommandsGenerator.findTool("xcodebuild")
            ?: throw ExecutionException("`xcodebuild` was not found via `xcrun --find xcodebuild`.")
        val entry = config.resolveWorkspacePath()
        val selectedDevice = (environment.executionTarget as? AppleExecutionTarget.DeviceTarget)?.device
        val onlyTesting = parseTestSpecifiers(config.onlyTesting)
        val skipTesting = parseTestSpecifiers(config.skipTesting)
        val extraArgs = XcodeAppRunProfileState.splitCommandArgs(config.extraBuildArgs)

        return XcodeTestProcessHandler(
            project = environment.project,
            xcodebuildPath = xcodebuildPath,
            entry = entry,
            scheme = config.scheme,
            testPlan = config.testPlan.trim(),
            configuration = config.configuration,
            selectedDevice = selectedDevice,
            onlyTesting = onlyTesting,
            skipTesting = skipTesting,
            extraBuildArgs = extraArgs
        )
    }

    private class XcodeTestConsoleProperties(
        config: XcodeTestRunConfiguration,
        executor: Executor
    ) : SMTRunnerConsoleProperties(config, "KiftXCTest", executor) {
        override fun getTestLocator(): SMTestLocator = XcodeTestLocationProvider
    }

    /**
     * Resolves `kift-xctest://<SuiteName>/<MethodName>` test tree nodes back to Swift/ObjC
     * test files in active imported Apple workspaces.
     */
    private object XcodeTestLocationProvider : SMTestLocator {
        override fun getLocation(
            protocol: String,
            path: String,
            project: Project,
            scope: GlobalSearchScope
        ): List<Location<*>> {
            if (protocol != "kift-xctest" || project.isDisposed) return emptyList()
            val parts = path.split('/', limit = 2)
            val suiteName = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return emptyList()
            val methodName = parts.getOrNull(1)?.substringBefore('(')?.takeIf { it.isNotBlank() }

            val service = project.getService(AppleWorkspaceService::class.java) ?: return emptyList()
            val candidates = LinkedHashSet<Path>()
            for (snapshot in service.snapshots()) {
                for (proj in snapshot.projects) {
                    for (target in proj.targets) {
                        for (file in target.swiftFiles) candidates.add(file)
                        for (file in target.cLikeFiles) candidates.add(file)
                    }
                }
            }

            val ordered = candidates.sortedBy { file ->
                val name = file.fileName?.toString().orEmpty()
                if (name.contains(suiteName, ignoreCase = true)) 0 else 1
            }

            val fs = LocalFileSystem.getInstance()
            val psiManager = PsiManager.getInstance(project)
            for (file in ordered) {
                if (!Files.isRegularFile(file)) continue
                val content = try {
                    Files.readString(file, StandardCharsets.UTF_8)
                } catch (_: Exception) {
                    continue
                }
                if (suiteName !in content) continue
                val needle = if (methodName != null && methodName in content) methodName else suiteName
                val offset = content.indexOf(needle).coerceAtLeast(0)
                val vf = fs.findFileByNioFile(file) ?: continue
                val psiFile = psiManager.findFile(vf) ?: continue
                val elem = psiFile.findElementAt(offset.coerceAtMost(maxOf(0, psiFile.textLength - 1))) ?: psiFile
                return listOf(PsiLocation.fromPsiElement(project, elem))
            }
            return emptyList()
        }
    }

    private class XcodeTestProcessHandler(
        private val project: Project,
        private val xcodebuildPath: String,
        private val entry: Path,
        private val scheme: String,
        private val testPlan: String,
        private val configuration: String,
        private val selectedDevice: AppleDeviceService.AppleDevice?,
        private val onlyTesting: List<String>,
        private val skipTesting: List<String>,
        private val extraBuildArgs: List<String>
    ) : ProcessHandler() {
        private val cancelled = AtomicBoolean(false)
        private val activeProcess = AtomicReference<Process?>()

        override fun startNotify() {
            super.startNotify()
            ApplicationManager.getApplication().executeOnPooledThread {
                var exitCode = 1
                try {
                    exitCode = runTests()
                } catch (t: Throwable) {
                    if (!cancelled.get()) {
                        notifyTextAvailable("Unexpected error: ${t.message ?: t.javaClass.simpleName}\n", ProcessOutputTypes.STDERR)
                    }
                } finally {
                    activeProcess.set(null)
                    notifyProcessTerminated(exitCode)
                }
            }
        }

        private fun runTests(): Int {
            val device = selectedDevice
                ?: AppleDeviceService.resolveFallbackDevice(AppleDeviceService.getInstance().listDevicesBlocking())
            if (device == null) {
                notifyTextAvailable(
                    "No iOS device or simulator selected or available for XCTest.\n",
                    ProcessOutputTypes.STDERR
                )
                return 1
            }
            AppleDeviceService.getInstance().recordDeviceUsed(device)

            val workDir = entry.parent ?: entry
            val reporter = XcodeBuildReporter(project, "Xcode Test: $scheme", workDir) {
                destroyProcessImpl()
            }
            reporter.start("Running XCTest scheme '$scheme' on ${device.name}...")

            if (!device.isPhysical && !device.isBooted) {
                notifyTextAvailable("Booting simulator ${device.name}...\n", ProcessOutputTypes.SYSTEM)
                XcodeAppRunProfileState.runCaptureCommand(
                    listOf("/usr/bin/xcrun", "simctl", "boot", device.udid),
                    null, 30L, activeProcess, { cancelled.get() }
                )
                XcodeAppRunProfileState.runCaptureCommand(
                    listOf("/usr/bin/xcrun", "simctl", "bootstatus", device.udid, "-b"),
                    null, 60L, activeProcess, { cancelled.get() }
                )
            }
            if (cancelled.get()) {
                reporter.finishBuild(false, "Tests cancelled")
                return 130
            }

            val cmd = listOf(xcodebuildPath) + buildXcodeTestArgs(
                entry = entry,
                scheme = scheme,
                testPlan = testPlan,
                configuration = configuration,
                destinationUdid = device.udid,
                onlyTesting = onlyTesting,
                skipTesting = skipTesting,
                extraArgs = extraBuildArgs
            )
            reporter.log(XcodeBuildOutputParser.DEFAULT_ROOT_ID, "Running: ${cmd.joinToString(" ")}\n")
            notifyTextAvailable("Running: ${cmd.joinToString(" ")}\n", ProcessOutputTypes.SYSTEM)

            val testParser = XcodeTestOutputParser { serviceMsg ->
                notifyTextAvailable(serviceMsg, ProcessOutputTypes.STDOUT)
            }
            val lock = Any()
            val exit = XcodeAppRunProfileState.runStreamingLines(cmd, workDir, activeProcess, { cancelled.get() }) { line, isErr ->
                synchronized(lock) {
                    reporter.parser.acceptLine(line, isErr)
                    testParser.acceptLine(line)
                }
            }
            synchronized(lock) {
                testParser.finish()
            }

            val summary = "Tests finished: ${testParser.passedCount} passed, ${testParser.failedCount} failed, ${testParser.skippedCount} skipped"
            reporter.finishBuild(exit == 0 && !cancelled.get(), if (cancelled.get()) "Tests cancelled" else summary)
            return if (cancelled.get()) 130 else exit
        }

        override fun destroyProcessImpl() {
            cancelled.set(true)
            activeProcess.getAndSet(null)?.destroyForcibly()
        }

        override fun detachProcessImpl() {
            cancelled.set(true)
            activeProcess.set(null)
            notifyProcessDetached()
        }

        override fun detachIsDefault(): Boolean = false

        override fun getProcessInput(): OutputStream? = null
    }

    companion object {
        internal fun parseTestSpecifiers(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(',', ';', ' ', '\t', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }

        internal fun buildXcodeTestArgs(
            entry: Path,
            scheme: String,
            configuration: String,
            destinationUdid: String,
            onlyTesting: List<String>,
            skipTesting: List<String>,
            extraArgs: List<String>,
            testPlan: String = ""
        ): List<String> {
            val isWorkspace = entry.fileName?.toString().orEmpty().endsWith(".xcworkspace", ignoreCase = true)
            return buildList {
                add(if (isWorkspace) "-workspace" else "-project")
                add(entry.toString())
                add("-scheme")
                add(scheme)
                if (testPlan.isNotBlank()) {
                    add("-testPlan")
                    add(testPlan)
                }
                add("-configuration")
                add(configuration)
                add("-destination")
                add("id=$destinationUdid")
                for (spec in onlyTesting) {
                    add("-only-testing:$spec")
                }
                for (spec in skipTesting) {
                    add("-skip-testing:$spec")
                }
                addAll(extraArgs)
                add("test")
            }
        }
    }
}
