package com.bennyhuo.kift.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Path

class XcodeAppRunProfileStateTest {

    @Test
    fun buildsXcodeBuildArgumentsForWorkspaceAndProjectWithoutCustomDerivedData() {
        val ws = Path.of("/Users/dev/KiftShowcase/Example/KiftShowcaseApp.xcworkspace")
        val wsArgs = XcodeAppRunProfileState.buildXcodeBuildArgs(
            ws, "KiftShowcaseApp", "Debug", "UDID-123", listOf("-quiet"), "build"
        )
        assertEquals(
            listOf(
                "-workspace", ws.toString(),
                "-scheme", "KiftShowcaseApp",
                "-configuration", "Debug",
                "-destination", "id=UDID-123",
                "-quiet",
                "build"
            ),
            wsArgs
        )
        assertFalse("-derivedDataPath" in wsArgs)

        val proj = Path.of("/Users/dev/App/iosApp.xcodeproj")
        val projArgs = XcodeAppRunProfileState.buildXcodeBuildArgs(
            proj, "iosApp", "Release", "UDID-456", emptyList(), "-showBuildSettings"
        )
        assertEquals(
            listOf(
                "-project", proj.toString(),
                "-scheme", "iosApp",
                "-configuration", "Release",
                "-destination", "id=UDID-456",
                "-showBuildSettings"
            ),
            projArgs
        )
    }

    @Test
    fun parsesXcodeBuildShowBuildSettingsOutput() {
        val sample = """
            Build settings for action build and target KiftShowcaseApp:
                ACTION = build
                FULL_PRODUCT_NAME = KiftShowcaseApp.app
                PRODUCT_BUNDLE_IDENTIFIER = com.bennyhuo.kift.showcase.demo
                TARGET_BUILD_DIR = /Users/dev/Library/Developer/Xcode/DerivedData/KiftShowcaseApp-abc/Build/Products/Debug-iphonesimulator
        """.trimIndent()

        val parsed = XcodeAppRunProfileState.parseBuildSettings(sample)
        assertNotNull(parsed)
        assertEquals("KiftShowcaseApp.app", parsed!!.fullProductName)
        assertEquals("com.bennyhuo.kift.showcase.demo", parsed.bundleIdentifier)
        assertEquals(
            Path.of("/Users/dev/Library/Developer/Xcode/DerivedData/KiftShowcaseApp-abc/Build/Products/Debug-iphonesimulator/KiftShowcaseApp.app"),
            parsed.appPath
        )

        assertNull(XcodeAppRunProfileState.parseBuildSettings("ACTION = build\n"))
    }

    @Test
    fun splitsQuotedExtraAndLaunchArguments() {
        assertEquals(
            listOf("-DEEPLINK", "dance://demo 1", "--flag", "single quoted"),
            XcodeAppRunProfileState.splitCommandArgs("""-DEEPLINK "dance://demo 1" --flag 'single quoted'""")
        )
        assertEquals(emptyList<String>(), XcodeAppRunProfileState.splitCommandArgs("   "))
    }

    @Test
    fun buildsInstallAndLaunchCommandsForPhysicalDeviceAndSimulator() {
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
        val appPath = Path.of("/Users/dev/DerivedData/Build/Products/Debug-iphoneos/KiftShowcaseApp.app")

        assertEquals(
            listOf(
                "/usr/bin/xcrun", "devicectl", "device", "install", "app",
                "--device", "D89B49D7-A339-5847-A386-2474F4134EEF",
                appPath.toString()
            ),
            XcodeAppRunProfileState.buildPhysicalInstallArgs(physical, appPath)
        )
        assertEquals(
            listOf(
                "/usr/bin/xcrun", "devicectl", "device", "process", "launch",
                "--terminate-existing", "--console",
                "--device", "D89B49D7-A339-5847-A386-2474F4134EEF",
                "com.bennyhuo.kift.showcase.demo",
                "--flag", "val"
            ),
            XcodeAppRunProfileState.buildPhysicalLaunchArgs(physical, "com.bennyhuo.kift.showcase.demo", listOf("--flag", "val"))
        )

        val sim = AppleDeviceService.AppleDevice(
            kind = AppleDeviceService.Kind.SIMULATOR,
            udid = "665DD51D-1F0F-4AD8-9CFC-6A86BF63DECD",
            coreDeviceId = "",
            name = "iPhone 18 Pro",
            platform = "iOS",
            osVersion = "27.0",
            state = "Booted"
        )
        assertEquals(
            listOf("/usr/bin/xcrun", "simctl", "install", "665DD51D-1F0F-4AD8-9CFC-6A86BF63DECD", appPath.toString()),
            XcodeAppRunProfileState.buildSimulatorInstallArgs(sim, appPath)
        )
        assertEquals(
            listOf(
                "/usr/bin/xcrun", "simctl", "launch",
                "--terminate-running-process", "--console-pty",
                "665DD51D-1F0F-4AD8-9CFC-6A86BF63DECD",
                "com.bennyhuo.kift.showcase.demo",
                "-DEEPLINK"
            ),
            XcodeAppRunProfileState.buildSimulatorLaunchArgs(sim, "com.bennyhuo.kift.showcase.demo", listOf("-DEEPLINK"))
        )
    }
}
