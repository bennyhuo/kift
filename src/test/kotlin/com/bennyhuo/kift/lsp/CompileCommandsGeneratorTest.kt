package com.bennyhuo.kift.lsp

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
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

class CompileCommandsGeneratorTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun generatesSwiftAndObjCCompileCommandsWithKmpFrameworks() {
        val root = temp.root.toPath().toRealPath()
        val iosDir = Files.createDirectories(root.resolve("iosApp"))
        val kmpBase = Files.createDirectories(root.resolve("kmpProject"))
        val kmpFwDir = Files.createDirectories(kmpBase.resolve("shared/build/bin/iosSimulatorArm64/debugFramework"))
        Files.createDirectories(kmpFwDir.resolve("Shared.framework/Headers"))

        val swiftFile = Files.writeString(iosDir.resolve("App.swift"), "struct App {}\n")
        val objcFile = Files.writeString(iosDir.resolve("Helper.m"), "@implementation Helper @end\n")
        val headerFile = Files.writeString(iosDir.resolve("Helper.h"), "@interface Helper @end\n")
        val bridgingHeader = Files.writeString(iosDir.resolve("Bridging.h"), "#import \"Helper.h\"\n")
        val indexStore = Files.createDirectories(root.resolve("DerivedData/Index.noindex/DataStore"))

        val target = AppleWorkspaceModel.TargetInfo(
            "T1", "iosApp", "iosApp", iosDir, "iphonesimulator", "16.0",
            listOf(swiftFile), listOf(objcFile, headerFile),
            listOf(iosDir), emptyList(), bridgingHeader, emptySet()
        )
        val project = AppleWorkspaceModel.ProjectInfo(
            "iosApp", iosDir.resolve("iosApp.xcodeproj"), iosDir,
            listOf(target), emptySet(), emptySet(), null, indexStore, emptyList()
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            iosDir.resolve("iosApp.xcodeproj"), iosDir, "iosApp",
            AppleWorkspaceModel.Kind.XCODEPROJ, listOf(project),
            setOf(iosDir), emptySet(), setOf(kmpFwDir), emptyList()
        )

        val commands = CompileCommandsGenerator.buildCommands(
            snapshot, "/usr/bin/swiftc", "/usr/bin/clang"
        ) { p -> "/SDK/$p" }
        // Header file should not emit its own TU entry.
        assertEquals(2, commands.size)

        val swiftCmd = commands[0]
        assertEquals(swiftFile.toString(), swiftCmd.file)
        assertTrue("-module-name" in swiftCmd.arguments)
        assertTrue("iosApp" in swiftCmd.arguments)
        assertTrue("-F" in swiftCmd.arguments)
        assertTrue(kmpFwDir.toString() in swiftCmd.arguments)
        assertTrue("-import-objc-header" in swiftCmd.arguments)
        assertTrue(bridgingHeader.toString() in swiftCmd.arguments)
        assertTrue("-index-store-path" in swiftCmd.arguments)
        assertTrue(indexStore.toString() in swiftCmd.arguments)

        val objcCmd = commands[1]
        assertEquals(objcFile.toString(), objcCmd.file)
        assertTrue("objective-c" in objcCmd.arguments)
        assertTrue("-fobjc-arc" in objcCmd.arguments)
        assertTrue(kmpFwDir.toString() in objcCmd.arguments)

        val prepared = CompileCommandsGenerator.prepare(kmpBase, snapshot)
        assertEquals(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, prepared.mode)
        assertNotNull(prepared.compileDbDir)
        assertTrue(Files.isRegularFile(prepared.compileDbDir!!.resolve("compile_commands.json")))
        assertTrue(prepared.relativeSearchPath!!.startsWith(".."))
    }

    @Test
    fun respectsExistingBuildServerAndSwiftPmModes() {
        val root = temp.root.toPath().toRealPath()
        val pkgDir = Files.createDirectories(root.resolve("pkg"))
        val swiftPmSnapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            pkgDir.resolve("Package.swift"), pkgDir, "pkg",
            AppleWorkspaceModel.Kind.SWIFT_PACKAGE, emptyList(),
            setOf(pkgDir), emptySet(), emptySet(), emptyList()
        )
        assertEquals(
            CompileCommandsGenerator.Mode.SWIFT_PM,
            CompileCommandsGenerator.prepare(root, swiftPmSnapshot).mode
        )

        val xcodeDir = Files.createDirectories(root.resolve("xcode"))
        Files.writeString(xcodeDir.resolve("buildServer.json"), "{}")
        val bspSnapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            xcodeDir.resolve("App.xcodeproj"), xcodeDir, "App",
            AppleWorkspaceModel.Kind.XCODEPROJ, emptyList(),
            setOf(xcodeDir), emptySet(), emptySet(), emptyList()
        )
        assertEquals(
            CompileCommandsGenerator.Mode.BUILD_SERVER,
            CompileCommandsGenerator.prepare(root, bspSnapshot).mode
        )
    }

    @Test
    fun prioritizesNonTestTargetsFiltersPlatformProductDirsAndEmitsSwiftAndCFlags() {
        val root = temp.root.toPath().toRealPath()
        val iosDir = Files.createDirectories(root.resolve("iosApp"))
        val sharedSwift = Files.writeString(iosDir.resolve("Shared.swift"), "struct Shared {}\n")
        val objcFile = Files.writeString(iosDir.resolve("Helper.m"), "@implementation Helper @end\n")
        val extraInclude = Files.createDirectories(iosDir.resolve("CustomIncludes"))

        val products = Files.createDirectories(root.resolve("DerivedData/Build/Products"))
        val simProducts = Files.createDirectories(products.resolve("Debug-iphonesimulator"))
        val osProducts = Files.createDirectories(products.resolve("Debug-iphoneos"))
        val simPodDir = Files.createDirectories(simProducts.resolve("KiftShowcase"))
        Files.createDirectories(simPodDir.resolve("KiftShowcase.framework"))
        val simExtDir = Files.createDirectories(simProducts.resolve("KiftShowcaseExtension"))
        Files.createDirectories(simExtDir.resolve("KiftShowcaseExtension.swiftmodule"))
        val simXcDir = Files.createDirectories(simProducts.resolve("XCFrameworkIntermediates/KiftShowcaseGraph"))
        Files.createDirectories(simXcDir.resolve("KiftShowcaseGraph.framework"))
        val osPodDir = Files.createDirectories(osProducts.resolve("KiftShowcase"))
        Files.createDirectories(osPodDir.resolve("KiftShowcase.framework"))

        val testTarget = AppleWorkspaceModel.TargetInfo(
            "T_TEST", "AppTests", "AppTests", iosDir, "iphonesimulator", "16.0",
            listOf(sharedSwift), emptyList(), emptyList(), emptyList(), null, emptySet(),
            emptyList(), listOf("-D", "TEST_ONLY"), emptyList(), true
        )
        val appTarget = AppleWorkspaceModel.TargetInfo(
            "T_APP", "MainApp", "MainApp", iosDir, "iphonesimulator", "16.0",
            listOf(sharedSwift), listOf(objcFile), emptyList(), emptyList(), null, emptySet(),
            listOf(extraInclude), listOf("-D", "COCOAPODS"), listOf("-I$extraInclude"), false
        )
        val project = AppleWorkspaceModel.ProjectInfo(
            "MainApp", iosDir.resolve("MainApp.xcodeproj"), iosDir,
            listOf(testTarget, appTarget), emptySet(), emptySet(), null, null,
            listOf(osProducts, simProducts)
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            iosDir.resolve("MainApp.xcodeproj"), iosDir, "MainApp",
            AppleWorkspaceModel.Kind.XCODEPROJ, listOf(project),
            setOf(iosDir), emptySet(), emptySet(), emptyList()
        )

        val commands = CompileCommandsGenerator.buildCommands(
            snapshot, "/usr/bin/swiftc", "/usr/bin/clang"
        ) { p -> "/SDK/$p" }
        assertEquals(2, commands.size)

        val swiftCmd = commands.first { it.file == sharedSwift.toString() }
        assertTrue("MainApp" in swiftCmd.arguments)
        assertFalse("AppTests" in swiftCmd.arguments)
        assertTrue("COCOAPODS" in swiftCmd.arguments)
        assertFalse("TEST_ONLY" in swiftCmd.arguments)
        assertTrue(extraInclude.toString() in swiftCmd.arguments)
        assertTrue(simPodDir.toString() in swiftCmd.arguments)
        assertTrue(simExtDir.toString() in swiftCmd.arguments)
        assertTrue(simXcDir.toString() in swiftCmd.arguments)
        assertFalse(osPodDir.toString() in swiftCmd.arguments)

        val objcCmd = commands.first { it.file == objcFile.toString() }
        assertTrue("-I$extraInclude" in objcCmd.arguments)
        assertTrue(simPodDir.toString() in objcCmd.arguments)
        assertFalse(osPodDir.toString() in objcCmd.arguments)
    }

    @Test
    fun swiftFileTypeSupportsSwiftAndSwiftInterface() {
        assertTrue(SwiftFileType.supportsFallbackExtension("swift"))
        assertTrue(SwiftFileType.supportsFallbackExtension("SWIFT"))
        assertTrue(SwiftFileType.supportsFallbackExtension("swiftinterface"))
        assertTrue(SwiftFileType.supportsFallbackExtension("SWIFTINTERFACE"))
        assertFalse(SwiftFileType.supportsFallbackExtension("txt"))
        assertFalse(SwiftFileType.supportsFallbackExtension(""))
        assertFalse(SwiftFileType.supportsFallbackExtension(null))
    }

    @Test
    fun lspWorkspaceRootsExcludesExternalPodsAndSecondaryMountRoots() {
        val root = temp.root.toPath().toRealPath()
        val exampleDir = Files.createDirectories(root.resolve("KiftShowcase/Example"))
        val sourcesDir = Files.createDirectories(root.resolve("KiftShowcase/Sources"))
        val extPodWithSwiftPm = Files.createDirectories(root.resolve("KiftShowcase/Modules/KiftShowcaseExtension"))
        Files.writeString(extPodWithSwiftPm.resolve("Package.swift"), "// swift-tools-version: 5.9\n")

        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            exampleDir.resolve("KiftShowcaseApp.xcworkspace"),
            exampleDir,
            "KiftShowcaseApp",
            AppleWorkspaceModel.Kind.XCWORKSPACE,
            emptyList(),
            setOf(exampleDir, sourcesDir),
            emptySet(),
            emptySet(),
            emptyList(),
            setOf(extPodWithSwiftPm)
        )
        assertEquals(listOf(exampleDir), SourceKitLspServerSupportProvider.lspWorkspaceRoots(snapshot))
    }

    @Test
    fun emitsImportUnderlyingModuleForMixedFrameworkAndStaticModuleMapOnlyWhenResolvable() {
        val root = temp.root.toPath().toRealPath()
        val podsDir = Files.createDirectories(root.resolve("Pods"))
        val products = Files.createDirectories(root.resolve("DerivedData/Build/Products/Debug-iphonesimulator"))
        val builtFwPodDir = Files.createDirectories(products.resolve("KiftShowcaseCore"))
        Files.createDirectories(builtFwPodDir.resolve("KiftShowcaseCore.framework/Modules"))
        Files.writeString(
            builtFwPodDir.resolve("KiftShowcaseCore.framework/Modules/module.modulemap"),
            "framework module KiftShowcaseCore { umbrella header \"KiftShowcaseCore-umbrella.h\" }\n"
        )

        val fwSwift = Files.writeString(podsDir.resolve("Compose.swift"), "protocol P: ComposeRenderEffect {}\n")
        val unbuiltSwift = Files.writeString(podsDir.resolve("Unbuilt.swift"), "struct Unbuilt {}\n")
        val staticSwift = Files.writeString(podsDir.resolve("Static.swift"), "struct Static {}\n")
        val bridgingHeader = Files.writeString(podsDir.resolve("App-Bridging-Header.h"), "// bridging\n")
        val appSwift = Files.writeString(podsDir.resolve("App.swift"), "struct App {}\n")

        val fwModuleMap = Files.createDirectories(podsDir.resolve("Target Support Files/KiftShowcaseCore"))
            .resolve("KiftShowcaseCore.modulemap")
        Files.writeString(fwModuleMap, "framework module KiftShowcaseCore {\n}\n")

        val unbuiltModuleMap = Files.createDirectories(podsDir.resolve("Target Support Files/UnbuiltPod"))
            .resolve("UnbuiltPod.modulemap")
        Files.writeString(unbuiltModuleMap, "framework module UnbuiltPod {\n}\n")

        val staticMapDir = Files.createDirectories(podsDir.resolve("Headers/Public/KiftShowcaseExtension"))
        val staticModuleMap = Files.writeString(
            staticMapDir.resolve("KiftShowcaseExtension.modulemap"),
            "module KiftShowcaseExtension {\n  umbrella header \"KiftShowcaseExtension-umbrella.h\"\n}\n"
        )

        val fwTarget = AppleWorkspaceModel.TargetInfo(
            "T_FW", "KiftShowcaseCore", "KiftShowcaseCore", podsDir, "iphonesimulator", "16.0",
            listOf(fwSwift), emptyList(), emptyList(), emptyList(), null, emptySet(),
            emptyList(), emptyList(), emptyList(), false, true, fwModuleMap
        )
        val unbuiltTarget = AppleWorkspaceModel.TargetInfo(
            "T_UNBUILT", "UnbuiltPod", "UnbuiltPod", podsDir, "iphonesimulator", "16.0",
            listOf(unbuiltSwift), emptyList(), emptyList(), emptyList(), null, emptySet(),
            emptyList(), emptyList(), emptyList(), false, true, unbuiltModuleMap
        )
        val staticTarget = AppleWorkspaceModel.TargetInfo(
            "T_STATIC", "KiftShowcaseExtension", "KiftShowcaseExtension", podsDir, "iphonesimulator", "16.0",
            listOf(staticSwift), emptyList(), emptyList(), emptyList(), null, emptySet(),
            emptyList(), emptyList(), emptyList(), false, false, staticModuleMap
        )
        val bridgingTarget = AppleWorkspaceModel.TargetInfo(
            "T_APP", "KiftShowcaseCoreApp", "KiftShowcaseCore", podsDir, "iphonesimulator", "16.0",
            listOf(appSwift), emptyList(), emptyList(), emptyList(), bridgingHeader, emptySet(),
            emptyList(), emptyList(), emptyList(), false, true, fwModuleMap
        )

        val project = AppleWorkspaceModel.ProjectInfo(
            "Pods", podsDir.resolve("Pods.xcodeproj"), podsDir,
            listOf(fwTarget, unbuiltTarget, staticTarget, bridgingTarget),
            emptySet(), emptySet(), null, null, listOf(products)
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            podsDir.resolve("Pods.xcodeproj"), podsDir, "Pods",
            AppleWorkspaceModel.Kind.XCODEPROJ, listOf(project),
            setOf(podsDir), emptySet(), emptySet(), emptyList()
        )

        val commands = CompileCommandsGenerator.buildCommands(
            snapshot, "/usr/bin/swiftc", "/usr/bin/clang"
        ) { p -> "/SDK/$p" }
        val byFile = commands.associate { it.file to it.arguments }

        // 1. Built framework target with DEFINES_MODULE=YES emits `-import-underlying-module`.
        val fwArgs = byFile.getValue(fwSwift.toString())
        assertTrue("-import-underlying-module" in fwArgs)
        assertFalse("-fmodule-map-file=$fwModuleMap" in fwArgs)

        // 2. Unbuilt framework modulemap does not blindly emit `-import-underlying-module`.
        assertFalse("-import-underlying-module" in byFile.getValue(unbuiltSwift.toString()))

        // 3. Static library target with non-framework modulemap emits `-import-underlying-module`, `-I <dir>`, `-Xcc -fmodule-map-file=...`.
        val staticArgs = byFile.getValue(staticSwift.toString())
        assertTrue("-import-underlying-module" in staticArgs)
        assertTrue(staticMapDir.toString() in staticArgs)
        assertTrue("-fmodule-map-file=$staticModuleMap" in staticArgs)

        // 4. Target with bridging header must NOT also emit `-import-underlying-module`.
        val appArgs = byFile.getValue(appSwift.toString())
        assertTrue("-import-objc-header" in appArgs)
        assertFalse("-import-underlying-module" in appArgs)
    }

    @Test
    fun emitsQuoteIncludePathsForNestedHeaderDirectoriesWithoutPollutingAngleIncludes() {
        val root = temp.root.toPath().toRealPath()
        val shimsDir = Files.createDirectories(root.resolve("Modules/Shims"))
        val paragraphDir = Files.createDirectories(shimsDir.resolve("Paragraph"))
        val factoryHeader = Files.writeString(shimsDir.resolve("ResourceFactory.h"), "#import \"TextStyle.h\"\n")
        val textStyleHeader = Files.writeString(paragraphDir.resolve("TextStyle.h"), "@protocol TextStyle @end\n")
        val dummyM = Files.writeString(shimsDir.resolve("Dummy.m"), "// dummy\n")
        val appSwift = Files.writeString(root.resolve("App.swift"), "struct App {}\n")
        val bridgingHeader = Files.writeString(root.resolve("Bridging.h"), "#import \"ResourceFactory.h\"\n")

        val target = AppleWorkspaceModel.TargetInfo(
            "T_SHIMS", "KiftShowcaseCore", "KiftShowcaseCore", root, "iphonesimulator", "16.0",
            listOf(appSwift), listOf(dummyM, factoryHeader, textStyleHeader),
            emptyList(), emptyList(), bridgingHeader, emptySet()
        )
        val project = AppleWorkspaceModel.ProjectInfo(
            "Pods", root.resolve("Pods.xcodeproj"), root,
            listOf(target), emptySet(), emptySet(), null, null, emptyList()
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            root.resolve("Pods.xcodeproj"), root, "Pods",
            AppleWorkspaceModel.Kind.XCODEPROJ, listOf(project),
            setOf(root), emptySet(), emptySet(), emptyList()
        )

        val commands = CompileCommandsGenerator.buildCommands(
            snapshot, "/usr/bin/swiftc", "/usr/bin/clang"
        ) { p -> "/SDK/$p" }
        val byFile = commands.associate { it.file to it.arguments }

        val clangArgs = byFile.getValue(dummyM.toString())
        val iquoteDirs = clangArgs.windowed(2).filter { it[0] == "-iquote" }.map { it[1] }
        assertTrue(shimsDir.toString() in iquoteDirs)
        assertTrue(paragraphDir.toString() in iquoteDirs)
        // Must use -iquote rather than -I so subdirectory headers cannot shadow system <...> headers.
        val systemIDirs = clangArgs.windowed(2).filter { it[0] == "-I" }.map { it[1] }
        assertFalse(paragraphDir.toString() in systemIDirs)

        val swiftArgs = byFile.getValue(appSwift.toString())
        val swiftIquoteDirs = swiftArgs.windowed(4)
            .filter { it[0] == "-Xcc" && it[1] == "-iquote" && it[2] == "-Xcc" }
            .map { it[3] }
        assertTrue(paragraphDir.toString() in swiftIquoteDirs)
    }

    @Test
    fun resolvesActiveDeveloperDirFromEnvSymlinkAndDefaults() {
        val root = temp.root.toPath().toRealPath()
        val xcode27Dev = Files.createDirectories(root.resolve("Xcode.app/Contents/Developer"))
        val xcode26Dev = Files.createDirectories(root.resolve("Xcode-26.6.0.app/Contents/Developer"))
        val envDev = Files.createDirectories(root.resolve("CustomXcode.app/Contents/Developer"))
        val linkDir = Files.createDirectories(root.resolve("var/db"))
        val selectLink = linkDir.resolve("xcode_select_link")

        // 1. DEVELOPER_DIR env var takes precedence over symlink and defaults.
        Files.createSymbolicLink(selectLink, xcode27Dev)
        assertEquals(
            envDev,
            CompileCommandsGenerator.resolveActiveDeveloperDir(envDev.toString(), selectLink, listOf(xcode26Dev))
        )

        // 2. Switching xcode_select_link changes the resolved developer dir when env var is blank.
        assertEquals(
            xcode27Dev,
            CompileCommandsGenerator.resolveActiveDeveloperDir("   ", selectLink, listOf(xcode26Dev))
        )
        Files.delete(selectLink)
        Files.createSymbolicLink(selectLink, xcode26Dev)
        assertEquals(
            xcode26Dev,
            CompileCommandsGenerator.resolveActiveDeveloperDir(null, selectLink, listOf(xcode27Dev))
        )

        // 3. Relative symlink resolves against the symlink's parent directory.
        Files.delete(selectLink)
        val relativeTarget = linkDir.relativize(xcode26Dev)
        Files.createSymbolicLink(selectLink, relativeTarget)
        assertEquals(
            xcode26Dev,
            CompileCommandsGenerator.resolveActiveDeveloperDir(null, selectLink, listOf(xcode27Dev))
        )

        // 4. Missing symlink falls back to first existing candidate, or null if none exist.
        Files.delete(selectLink)
        val missing = root.resolve("Missing.app/Contents/Developer")
        assertEquals(
            xcode26Dev,
            CompileCommandsGenerator.resolveActiveDeveloperDir(null, selectLink, listOf(missing, xcode26Dev, xcode27Dev))
        )
        assertNull(
            CompileCommandsGenerator.resolveActiveDeveloperDir(null, selectLink, listOf(missing))
        )
    }

    @Test
    fun resolvesXcodeAndSimulatorAppBundlesFromDeveloperDir() {
        val root = temp.root.toPath().toRealPath()
        val xcode26App = Files.createDirectories(root.resolve("Xcode-26.6.0.app"))
        val xcode26Dev = Files.createDirectories(xcode26App.resolve("Contents/Developer"))
        val cltDev = Files.createDirectories(root.resolve("Library/Developer/CommandLineTools"))
        val plainDev = Files.createDirectories(root.resolve("NotAnApp/Contents/Developer"))

        assertEquals(xcode26App, CompileCommandsGenerator.resolveXcodeAppBundle(xcode26Dev))
        assertEquals(xcode26App, CompileCommandsGenerator.activeXcodeApp(xcode26Dev))
        assertNull(CompileCommandsGenerator.resolveXcodeAppBundle(cltDev))
        assertNull(CompileCommandsGenerator.resolveXcodeAppBundle(plainDev))
        assertNull(CompileCommandsGenerator.resolveXcodeAppBundle(null))

        assertNull(CompileCommandsGenerator.activeSimulatorApp(xcode26Dev))
        val simulatorApp = Files.createDirectories(xcode26Dev.resolve("Applications/Simulator.app"))
        assertEquals(simulatorApp, CompileCommandsGenerator.activeSimulatorApp(xcode26Dev))
        assertNull(CompileCommandsGenerator.activeSimulatorApp(null))
    }

    @Test
    fun invalidatesToolCacheWhenActiveDeveloperDirChanges() {
        val xcode27Key = "/Applications/Xcode.app/Contents/Developer"
        val xcode26Key = "/Applications/Xcode-26.6.0.app/Contents/Developer"
        CompileCommandsGenerator.clearToolCache()
        try {
            var loads = 0
            val first = CompileCommandsGenerator.resolveCachedToolValue("tool:xcodebuild", xcode27Key) {
                loads++
                "$xcode27Key/usr/bin/xcodebuild"
            }
            val second = CompileCommandsGenerator.resolveCachedToolValue("tool:xcodebuild", xcode27Key) {
                loads++
                "should-not-run"
            }
            assertEquals("$xcode27Key/usr/bin/xcodebuild", first)
            assertEquals(first, second)
            assertEquals(1, loads)

            // Switching developerDirKey clears stale entries and re-invokes the loader.
            val switched = CompileCommandsGenerator.resolveCachedToolValue("tool:xcodebuild", xcode26Key) {
                loads++
                "$xcode26Key/usr/bin/xcodebuild"
            }
            assertEquals("$xcode26Key/usr/bin/xcodebuild", switched)
            assertEquals(2, loads)

            // Missing result cached under the old Xcode does not block finding the tool after switching.
            val missingOld = CompileCommandsGenerator.resolveCachedToolValue("tool:sourcekit-lsp", xcode26Key) {
                loads++
                ""
            }
            assertNull(missingOld)
            val foundNew = CompileCommandsGenerator.resolveCachedToolValue("tool:sourcekit-lsp", xcode27Key) {
                loads++
                "$xcode27Key/Toolchains/XcodeDefault.xctoolchain/usr/bin/sourcekit-lsp"
            }
            assertEquals("$xcode27Key/Toolchains/XcodeDefault.xctoolchain/usr/bin/sourcekit-lsp", foundNew)
            assertEquals(4, loads)
        } finally {
            CompileCommandsGenerator.clearToolCache()
        }
    }

    @Test
    fun probesSourceKitBypassWorkspaceTrustSupportFromHelpOutput() {
        val root = temp.root.toPath().toRealPath()
        val withFlag = Files.writeString(
            root.resolve("sourcekit-lsp-27"),
            "#!/bin/sh\necho '  --bypass-workspace-trust  Skip workspace trust prompt'\n"
        )
        val withoutFlag = Files.writeString(
            root.resolve("sourcekit-lsp-26"),
            "#!/bin/sh\necho '  --default-workspace-type <type>'\n"
        )
        assertTrue(withFlag.toFile().setExecutable(true))
        assertTrue(withoutFlag.toFile().setExecutable(true))

        assertTrue(CompileCommandsGenerator.probeHelpContains(withFlag.toString(), "--bypass-workspace-trust"))
        assertFalse(CompileCommandsGenerator.probeHelpContains(withoutFlag.toString(), "--bypass-workspace-trust"))
        assertFalse(
            CompileCommandsGenerator.probeHelpContains(
                root.resolve("missing-sourcekit-lsp").toString(),
                "--bypass-workspace-trust"
            )
        )

        CompileCommandsGenerator.clearToolCache()
        try {
            assertTrue(CompileCommandsGenerator.supportsSourceKitBypassWorkspaceTrust(withFlag.toString()))
            assertFalse(CompileCommandsGenerator.supportsSourceKitBypassWorkspaceTrust(withoutFlag.toString()))
        } finally {
            CompileCommandsGenerator.clearToolCache()
        }
    }
}
