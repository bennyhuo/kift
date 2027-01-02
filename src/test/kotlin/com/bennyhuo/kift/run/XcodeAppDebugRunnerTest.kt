package com.bennyhuo.kift.run

import com.bennyhuo.kift.debug.LldbDapProcessHandler
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.wm.ToolWindowId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Icon

class XcodeAppDebugRunnerTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()
    @Test
    fun parsesSimctlAndDevicectlLaunchPids() {
        assertEquals(51643, XcodeAppDebugRunner.parseSimctlLaunchPid("com.bennyhuo.kift.showcase.demo: 51643\n"))
        assertEquals(
            9876,
            XcodeAppDebugRunner.parseSimctlLaunchPid("Waiting for debugger...\ncom.example.app: 9876\n")
        )
        assertNull(XcodeAppDebugRunner.parseSimctlLaunchPid("error: failed to launch"))

        val devicectlJson = """
            {
              "info": { "outcome": "success" },
              "result": {
                "process": {
                  "executable": "file:///private/var/containers/Bundle/Application/UUID/KiftShowcaseApp.app/KiftShowcaseApp",
                  "processIdentifier": 4242
                }
              }
            }
        """.trimIndent()
        assertEquals(4242, XcodeAppDebugRunner.parseDevicectlLaunchPid(devicectlJson))
        assertNull(XcodeAppDebugRunner.parseDevicectlLaunchPid("{}"))
        assertNull(XcodeAppDebugRunner.parseDevicectlLaunchPid(""))
    }

    @Test
    fun buildsPausedDebugLaunchArgumentsForSimulatorAndPhysicalDevice() {
        val sim = AppleDeviceService.AppleDevice(
            kind = AppleDeviceService.Kind.SIMULATOR,
            udid = "SIM-UDID-1",
            coreDeviceId = "SIM-UDID-1",
            name = "iPhone 18 Pro",
            platform = "iOS",
            osVersion = "27.0",
            state = "Booted"
        )
        assertEquals(
            listOf(
                "/usr/bin/xcrun", "simctl", "launch",
                "--terminate-running-process", "--wait-for-debugger",
                "SIM-UDID-1", "com.example.app", "--debug-arg"
            ),
            XcodeAppDebugRunner.buildSimulatorDebugLaunchArgs(sim, "com.example.app", listOf("--debug-arg"))
        )

        val physical = AppleDeviceService.AppleDevice(
            kind = AppleDeviceService.Kind.PHYSICAL_DEVICE,
            udid = "00008120-000878283EC0C01E",
            coreDeviceId = "D89B49D7-A339-5847-A386-2474F4134EEF",
            name = "iPhone 14 Pro",
            platform = "iOS",
            osVersion = "27.2.1",
            state = "Connected",
            transportType = "wired"
        )
        val jsonPath = Path.of("/tmp/devicectl-launch.json")
        assertEquals(
            listOf(
                "/usr/bin/xcrun", "devicectl", "device", "process", "launch",
                "--terminate-existing", "--start-stopped",
                "--json-output", "/tmp/devicectl-launch.json",
                "--device", "D89B49D7-A339-5847-A386-2474F4134EEF",
                "com.example.app", "-arg1"
            ),
            XcodeAppDebugRunner.buildPhysicalDebugLaunchArgs(physical, "com.example.app", jsonPath, listOf("-arg1"))
        )
    }

    @Test
    fun debugProcessHandlerSupportsImmediateStopAndIdempotentTermination() {
        val destroyCount = AtomicInteger(0)
        val detachCount = AtomicInteger(0)
        val handler = LldbDapProcessHandler(
            onDestroy = { destroyCount.incrementAndGet() },
            onDetach = { detachCount.incrementAndGet() }
        )

        assertFalse(handler.isProcessTerminated)
        assertFalse(handler.detachIsDefault())

        // Once XDebugSession starts notifying the process handler, clicking Stop during the build
        // phase must immediately invoke destroyProcessImpl() and terminate cleanly.
        handler.startNotify()
        assertTrue(handler.isStartNotified)
        handler.destroyProcess()
        assertEquals(1, destroyCount.get())
        assertEquals(0, detachCount.get())

        handler.notifySessionTerminated(130)
        assertTrue(handler.isProcessTerminated)
        assertEquals(130, handler.exitCode)

        // Subsequent termination notifications are no-ops.
        handler.notifySessionTerminated(0)
        assertEquals(130, handler.exitCode)

        // Early failure before startNotify() must still transition cleanly to terminated.
        val earlyFailHandler = LldbDapProcessHandler(onDestroy = {}, onDetach = {})
        earlyFailHandler.notifySessionTerminated(1)
        assertTrue(earlyFailHandler.isStartNotified)
        assertTrue(earlyFailHandler.isProcessTerminated)
        assertEquals(1, earlyFailHandler.exitCode)
    }

    @Test
    fun withoutBuildExecutorsAndRunnersHaveExpectedMetadataAndRouting() {
        val runExec = XcodeRunWithoutBuildExecutor()
        assertEquals(XcodeRunWithoutBuildExecutor.EXECUTOR_ID, runExec.id)
        assertEquals(ToolWindowId.RUN, runExec.toolWindowId)
        assertEquals("Run Without Building", runExec.getStartActionText(""))
        assertEquals("Run 'DanceUI' Without Building", runExec.getStartActionText("DanceUI"))
        assertNotNull(runExec.icon)
        assertNotNull(runExec.toolWindowIcon)

        val debugExec = XcodeDebugWithoutBuildExecutor()
        assertEquals(XcodeDebugWithoutBuildExecutor.EXECUTOR_ID, debugExec.id)
        assertEquals(ToolWindowId.DEBUG, debugExec.toolWindowId)
        assertEquals("Debug Without Building", debugExec.getStartActionText(""))
        assertEquals("Debug 'DanceUI' Without Building", debugExec.getStartActionText("DanceUI"))
        assertNotNull(debugExec.icon)
        assertNotNull(debugExec.toolWindowIcon)

        // Non-XcodeApp RunProfiles must never match Kift's without-build runners.
        val dummyProfile = object : RunProfile {
            override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState? = null
            override fun getName(): String = "Other"
            override fun getIcon(): Icon? = null
        }
        val runRunner = XcodeAppRunWithoutBuildRunner()
        val debugRunner = XcodeAppDebugRunner()
        assertFalse(runRunner.canRun(XcodeRunWithoutBuildExecutor.EXECUTOR_ID, dummyProfile))
        assertFalse(runRunner.canRun(DefaultRunExecutor.EXECUTOR_ID, dummyProfile))
        assertFalse(debugRunner.canRun(DefaultDebugExecutor.EXECUTOR_ID, dummyProfile))
        assertFalse(debugRunner.canRun(XcodeDebugWithoutBuildExecutor.EXECUTOR_ID, dummyProfile))
    }

    @Test
    fun buildSettingsCacheReusesExistingAppAndEvictsMissingBundles() {
        XcodeAppRunProfileState.clearBuildSettingsCache()
        try {
            val buildDir = temp.root.toPath().toRealPath().resolve("Debug-iphonesimulator")
            val appDir = Files.createDirectories(buildDir.resolve("DemoApp.app"))
            val workspace = temp.root.toPath().toRealPath().resolve("Demo.xcworkspace")
            val settings = XcodeAppRunProfileState.BuildSettings(
                targetBuildDir = buildDir.toString(),
                fullProductName = "DemoApp.app",
                bundleIdentifier = "com.example.demo"
            )

            val simKey = XcodeAppRunProfileState.makeCacheKey(
                entry = workspace,
                scheme = "DemoApp",
                configuration = "Debug",
                destinationUdid = "SIM-1",
                extraBuildArgs = emptyList()
            )
            val deviceKey = XcodeAppRunProfileState.makeCacheKey(
                entry = workspace,
                scheme = "DemoApp",
                configuration = "Debug",
                destinationUdid = "PHYS-1",
                extraBuildArgs = emptyList()
            )

            assertNull(XcodeAppRunProfileState.lookupCachedBuildSettings(simKey))
            XcodeAppRunProfileState.cacheBuildSettings(simKey, settings)
            assertEquals(settings, XcodeAppRunProfileState.lookupCachedBuildSettings(simKey))
            // Different destination UDIDs must not share cached .app bundles.
            assertNull(XcodeAppRunProfileState.lookupCachedBuildSettings(deviceKey))

            // Deleting the .app bundle (e.g., after Xcode Clean) must automatically evict the cache entry.
            Files.delete(appDir)
            assertNull(XcodeAppRunProfileState.lookupCachedBuildSettings(simKey))
        } finally {
            XcodeAppRunProfileState.clearBuildSettingsCache()
        }
    }
}
