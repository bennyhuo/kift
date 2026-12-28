package com.bennyhuo.kift.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Path

class XcodeAppDebugRunnerTest {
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
}
