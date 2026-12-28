package com.bennyhuo.kift.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class XcodeIndexBuilderTest {

    @Test
    fun buildsSharedDerivedDataIndexCommandForWorkspaceWithSimulator() {
        val args = XcodeIndexBuilder.buildIndexCommandArgs(
            xcodebuildPath = "/usr/bin/xcodebuild",
            entry = Path.of("/Users/dev/KiftShowcase/Example/KiftShowcaseApp.xcworkspace"),
            scheme = "KiftShowcaseApp",
            configuration = "Debug",
            simulatorUdid = "SIM-123",
            extraBuildArgs = listOf("FOO=BAR")
        )

        assertEquals(
            listOf(
                "/usr/bin/xcodebuild",
                "-workspace", "/Users/dev/KiftShowcase/Example/KiftShowcaseApp.xcworkspace",
                "-scheme", "KiftShowcaseApp",
                "-configuration", "Debug",
                "-destination", "id=SIM-123",
                "FOO=BAR",
                "COMPILER_INDEX_STORE_ENABLE=YES",
                "build"
            ),
            args
        )
        assertFalse(args.contains("-derivedDataPath"))
    }

    @Test
    fun fallsBackToGenericSimulatorWithSingleActiveArchWhenNoSimulatorAvailable() {
        val args = XcodeIndexBuilder.buildIndexCommandArgs(
            xcodebuildPath = "/usr/bin/xcodebuild",
            entry = Path.of("/Users/dev/App/MyApp.xcodeproj"),
            scheme = "MyApp",
            configuration = "",
            simulatorUdid = null,
            extraBuildArgs = emptyList()
        )

        assertEquals(
            listOf(
                "/usr/bin/xcodebuild",
                "-project", "/Users/dev/App/MyApp.xcodeproj",
                "-scheme", "MyApp",
                "-configuration", "Debug",
                "-destination", "generic/platform=iOS Simulator",
                "ONLY_ACTIVE_ARCH=YES",
                "COMPILER_INDEX_STORE_ENABLE=YES",
                "build"
            ),
            args
        )
    }

    @Test
    fun doesNotDuplicateIndexStoreOrActiveArchFlagsAlreadyInExtraArgs() {
        val args = XcodeIndexBuilder.buildIndexCommandArgs(
            xcodebuildPath = "/usr/bin/xcodebuild",
            entry = Path.of("/Users/dev/App/MyApp.xcworkspace"),
            scheme = "MyApp",
            configuration = "Debug",
            simulatorUdid = null,
            extraBuildArgs = listOf("ONLY_ACTIVE_ARCH=NO", "COMPILER_INDEX_STORE_ENABLE=NO")
        )

        assertEquals(1, args.count { it.startsWith("ONLY_ACTIVE_ARCH=") })
        assertEquals(1, args.count { it.startsWith("COMPILER_INDEX_STORE_ENABLE=") })
        assertTrue(args.contains("ONLY_ACTIVE_ARCH=NO"))
        assertTrue(args.contains("COMPILER_INDEX_STORE_ENABLE=NO"))
    }

    @Test
    fun prefersActiveSimulatorAndFallsBackFromPhysicalDeviceToBootedSimulator() {
        val physical = AppleDeviceService.AppleDevice(
            kind = AppleDeviceService.Kind.PHYSICAL_DEVICE,
            udid = "PHYS-1",
            coreDeviceId = "CORE-1",
            name = "iPhone 16 Pro",
            platform = "iOS",
            osVersion = "18.0",
            state = "Connected",
            transportType = "wired"
        )
        val shutdownSim = AppleDeviceService.AppleDevice(
            kind = AppleDeviceService.Kind.SIMULATOR,
            udid = "SIM-SHUT",
            coreDeviceId = "SIM-SHUT",
            name = "iPhone 16",
            platform = "iOS",
            osVersion = "18.0",
            state = "Shutdown"
        )
        val bootedSim = AppleDeviceService.AppleDevice(
            kind = AppleDeviceService.Kind.SIMULATOR,
            udid = "SIM-BOOT",
            coreDeviceId = "SIM-BOOT",
            name = "iPhone 16e",
            platform = "iOS",
            osVersion = "18.0",
            state = "Booted"
        )

        assertEquals(shutdownSim, XcodeIndexBuilder.selectPreferredSimulator(shutdownSim, listOf(physical, bootedSim)))
        assertEquals(bootedSim, XcodeIndexBuilder.selectPreferredSimulator(physical, listOf(physical, shutdownSim, bootedSim)))
        assertEquals(shutdownSim, XcodeIndexBuilder.selectPreferredSimulator(physical, listOf(physical, shutdownSim)))
        assertNull(XcodeIndexBuilder.selectPreferredSimulator(physical, listOf(physical)))
        assertNull(XcodeIndexBuilder.selectPreferredSimulator(null, emptyList()))
    }

    @Test
    fun supportsOnlyXcodeWorkspaceAndProjectEntries() {
        assertTrue(XcodeIndexBuilder.isSupportedEntry(Path.of("/Users/dev/App.xcworkspace")))
        assertTrue(XcodeIndexBuilder.isSupportedEntry(Path.of("/Users/dev/App.xcodeproj")))
        assertFalse(XcodeIndexBuilder.isSupportedEntry(Path.of("/Users/dev/Package.swift")))
        assertFalse(XcodeIndexBuilder.isSupportedEntry(Path.of("/Users/dev/build.gradle.kts")))
    }
}
