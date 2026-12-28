package com.bennyhuo.kift.debug

import com.bennyhuo.kift.run.AppleDeviceService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class LldbDapConfigBuilderTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun discoversNewestKonanLldbScriptAndPrefersReleaseOverPreRelease() {
        val konanHome = temp.root.toPath().toRealPath().resolve(".konan")
        assertNull(LldbDapConfigBuilder.discoverKonanLldbScript(konanHome))

        Files.createDirectories(konanHome)
        val oldScript = Files.createDirectories(
            konanHome.resolve("kotlin-native-prebuilt-macos-aarch64-2.0.21/tools")
        ).resolve("konan_lldb.py")
        Files.writeString(oldScript, "# old")

        val eapScript = Files.createDirectories(
            konanHome.resolve("kotlin-native-prebuilt-macos-aarch64-2.1.21-eap-10140/tools")
        ).resolve("konan_lldb.py")
        Files.writeString(eapScript, "# eap")

        assertEquals(eapScript, LldbDapConfigBuilder.discoverKonanLldbScript(konanHome))

        val releaseScript = Files.createDirectories(
            konanHome.resolve("kotlin-native-prebuilt-macos-aarch64-2.1.21/tools")
        ).resolve("konan_lldb.py")
        Files.writeString(releaseScript, "# release")

        assertEquals(releaseScript, LldbDapConfigBuilder.discoverKonanLldbScript(konanHome))
    }

    @Test
    fun discoversDsymAndModuleBinariesForAppAndFrameworks() {
        val root = temp.root.toPath().toRealPath()
        val productsDir = Files.createDirectories(root.resolve("Debug-iphonesimulator"))
        val appDir = Files.createDirectories(productsDir.resolve("KiftShowcaseApp.app"))
        val appExe = Files.writeString(appDir.resolve("KiftShowcaseApp"), "")

        val appDsymDwarf = Files.createDirectories(productsDir.resolve("KiftShowcaseApp.app.dSYM/Contents/Resources/DWARF"))
            .resolve("KiftShowcaseApp")
        Files.writeString(appDsymDwarf, "")

        val embeddedFwDir = Files.createDirectories(appDir.resolve("Frameworks/Shared.framework"))
        val embeddedFwBin = Files.writeString(embeddedFwDir.resolve("Shared"), "")
        val embeddedDsymDwarf = Files.createDirectories(
            appDir.resolve("Frameworks/Shared.framework.dSYM/Contents/Resources/DWARF")
        ).resolve("Shared")
        Files.writeString(embeddedDsymDwarf, "")

        val siblingDsymDwarf = Files.createDirectories(
            productsDir.resolve("launcher.framework.dSYM/Contents/Resources/DWARF")
        ).resolve("launcher")
        Files.writeString(siblingDsymDwarf, "")

        val discovered = LldbDapConfigBuilder.discoverDsymSymbolPairs(appDir)
        assertEquals(
            listOf(
                appDsymDwarf to appExe,
                embeddedDsymDwarf to embeddedFwBin,
                siblingDsymDwarf to null
            ),
            discovered
        )
        assertTrue(LldbDapConfigBuilder.discoverDsymSymbolPairs(root.resolve("Missing.app")).isEmpty())
    }

    @Test
    fun quotesPathsWithSpacesAndQuotesInInitAndPostRunCommands() {
        val konanScript = Path.of("/Users/Jane Doe/.konan/kotlin-native/tools/konan_lldb.py")
        val init = LldbDapConfigBuilder.buildInitCommands(konanScript)
        assertEquals(
            listOf(
                "settings set target.inline-breakpoint-strategy always",
                "settings set target.auto-import-clang-modules false",
                "settings set symbols.load-on-demand true",
                "settings set symbols.enable-external-lookup false",
                "command script import \"/Users/Jane Doe/.konan/kotlin-native/tools/konan_lldb.py\""
            ),
            init
        )

        val initWithoutKonan = LldbDapConfigBuilder.buildInitCommands(null)
        assertEquals(
            listOf(
                "settings set target.inline-breakpoint-strategy always",
                "settings set target.auto-import-clang-modules false",
                "settings set symbols.load-on-demand true",
                "settings set symbols.enable-external-lookup false"
            ),
            initWithoutKonan
        )

        val dsymPath = Path.of("/tmp/My App/KiftShowcase.app.dSYM/Contents/Resources/DWARF/KiftShowcase")
        val postRun = LldbDapConfigBuilder.buildPostRunCommands(listOf(dsymPath to null))
        assertEquals(
            listOf("target symbols add \"/tmp/My App/KiftShowcase.app.dSYM/Contents/Resources/DWARF/KiftShowcase\""),
            postRun
        )
    }

    @Test
    fun buildsAttachArgumentsForSimulatorAndPhysicalCoreDevice() {
        val konanScript = Path.of("/Users/dev/.konan/2.1.21/tools/konan_lldb.py")
        val dsymPath = Path.of("/tmp/DerivedData/Foo.app.dSYM/Contents/Resources/DWARF/Foo")

        val sim = AppleDeviceService.AppleDevice(
            kind = AppleDeviceService.Kind.SIMULATOR,
            udid = "SIM-UDID-1",
            coreDeviceId = "SIM-UDID-1",
            name = "iPhone 18 Pro",
            platform = "iOS",
            osVersion = "27.0",
            state = "Booted"
        )
        val simArgs = LldbDapConfigBuilder.buildAttachArguments(
            device = sim,
            pid = 12345,
            executablePath = "/path/to/Foo.app/Foo",
            konanLldbScript = konanScript,
            dsymPairs = listOf(dsymPath to null)
        )
        assertEquals(12345, simArgs["pid"])
        assertEquals("/path/to/Foo.app/Foo", simArgs["program"])
        assertEquals(false, simArgs["stopOnEntry"])
        assertFalse(simArgs.containsKey("attachCommands"))
        assertEquals(1, (simArgs["postRunCommands"] as List<*>).size)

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
        val physArgs = LldbDapConfigBuilder.buildAttachArguments(
            device = physical,
            pid = 4242,
            executablePath = "/path/to/Foo.app/Foo",
            konanLldbScript = konanScript,
            dsymPairs = listOf(dsymPath to null)
        )
        assertFalse(physArgs.containsKey("pid"))
        assertFalse(physArgs.containsKey("program"))
        assertEquals(
            listOf(
                "device select D89B49D7-A339-5847-A386-2474F4134EEF",
                "device process attach --pid 4242"
            ),
            physArgs["attachCommands"]
        )
    }

    @Test
    fun supportsExpectedBreakpointTypeClassNames() {
        assertTrue(LldbDapDebugProcess.isSupportedLineBreakpointType(
            "org.jetbrains.kotlin.idea.debugger.breakpoints.KotlinLineBreakpointType"
        ))
        assertTrue(LldbDapDebugProcess.isSupportedLineBreakpointType(
            "com.jetbrains.cidr.execution.debugger.breakpoints.CidrLineBreakpointType"
        ))
        assertTrue(LldbDapDebugProcess.isSupportedLineBreakpointType(
            "com.jetbrains.appcode.swift.debugger.SwiftLineBreakpointType"
        ))
        assertFalse(LldbDapDebugProcess.isSupportedLineBreakpointType(
            "com.intellij.debugger.ui.breakpoints.JavaLineBreakpointType"
        ))
    }
}
