package com.bennyhuo.kift.workspace

import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class XcodeProjectReaderTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun parsesXcodeProjVariablesBridgingHeaderAndWorkspace() {
        val root = temp.root.toPath().toRealPath()
        val corePkg = root.resolve("Core")
        write(
            corePkg.resolve("Package.swift"),
            """
            // swift-tools-version: 5.9
            import PackageDescription
            let package = Package(
                name: "Core",
                products: [.library(name: "CoreAPI", targets: ["Core"])],
                targets: [.target(name: "Core")]
            )
            """.trimIndent()
        )
        val coreSwift = write(corePkg.resolve("Sources/Core/Core.swift"), "public func corePing() {}\n")

        val xcodeDir = root.resolve("Xcode")
        val appSwift = write(xcodeDir.resolve("App Source/App.swift"), "import Core\nfunc makeApp() {}\n")
        val objcM = write(xcodeDir.resolve("ObjC/Legacy.m"), "#import \"Legacy.h\"\n@implementation Legacy @end\n")
        val bridging = write(xcodeDir.resolve("App-Bridging-Header.h"), "#import \"ObjC/Legacy.h\"\n")
        val syncedAdded = write(xcodeDir.resolve("Synced/Added.swift"), "func added() {}\n")
        val syncedExcluded = write(xcodeDir.resolve("Synced/Excluded.swift"), "func excluded() {}\n")
        Files.createDirectories(xcodeDir.resolve("Pods/Headers"))

        val projBundle = xcodeDir.resolve("App.xcodeproj")
        write(
            projBundle.resolve("project.pbxproj"),
            """
            {
              rootObject = ROOT;
              objects = {
                ROOT = { isa = PBXProject; mainGroup = MAIN; targets = (APP); packageReferences = (PKG); buildConfigurationList = PROJ_CFGS; };
                PROJ_CFGS = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (PROJ_DEBUG); };
                PROJ_DEBUG = { isa = XCBuildConfiguration; name = Debug; buildSettings = { IPHONEOS_DEPLOYMENT_TARGET = 17.0; }; };
                MAIN = { isa = PBXGroup; sourceTree = "<group>"; children = (GROUP, OBJC, SYNC); };
                GROUP = { isa = PBXGroup; sourceTree = "<group>"; path = "App Source"; children = (SRC); };
                SRC = { isa = PBXFileReference; sourceTree = "<group>"; path = App.swift; };
                OBJC = { isa = PBXFileReference; sourceTree = SOURCE_ROOT; path = "$(SRCROOT)/ObjC/Legacy.m"; };
                SYNC = { isa = PBXFileSystemSynchronizedRootGroup; path = Synced; sourceTree = "<group>"; exceptions = (EXC); };
                EXC = { isa = PBXFileSystemSynchronizedBuildFileExceptionSet; target = APP; membershipExceptions = (Excluded.swift); };
                APP = { isa = PBXNativeTarget; name = "My App"; buildPhases = (SOURCES); fileSystemSynchronizedGroups = (SYNC); packageProductDependencies = (PROD); buildConfigurationList = APP_CFGS; };
                APP_CFGS = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (APP_DEBUG); };
                APP_DEBUG = {
                  isa = XCBuildConfiguration;
                  name = Debug;
                  buildSettings = {
                    PRODUCT_NAME = "My App";
                    PRODUCT_MODULE_NAME = "$(PRODUCT_NAME:c99extidentifier)";
                    SDKROOT = iphoneos;
                    SWIFT_OBJC_BRIDGING_HEADER = "$(SRCROOT)/App-Bridging-Header.h";
                    HEADER_SEARCH_PATHS = ("$(inherited)", "$(PODS_ROOT)/Headers");
                  };
                };
                SOURCES = { isa = PBXSourcesBuildPhase; files = (B1, B2); };
                B1 = { isa = PBXBuildFile; fileRef = SRC; };
                B2 = { isa = PBXBuildFile; fileRef = OBJC; };
                PKG = { isa = XCLocalSwiftPackageReference; relativePath = ../Core; };
                PROD = { isa = XCSwiftPackageProductDependency; productName = CoreAPI; };
              };
            }
            """.trimIndent()
        )

        val workspace = root.resolve("Demo.xcworkspace")
        write(
            workspace.resolve("contents.xcworkspacedata"),
            """
            <Workspace version="1.0">
              <Group location="group:Xcode"><FileRef location="group:App.xcodeproj"/></Group>
              <FileRef location="container:Missing.xcodeproj"/>
            </Workspace>
            """.trimIndent()
        )

        val snapshot = AppleWorkspaceModel.read(workspace)
        assertEquals(AppleWorkspaceModel.Kind.XCWORKSPACE, snapshot.kind)
        assertEquals("Demo", snapshot.displayName)
        assertTrue(snapshot.warnings.any { "Missing.xcodeproj" in it })

        val appTarget = snapshot.projects.flatMap { it.targets }.first { it.name == "My App" }
        assertEquals("My_App", appTarget.moduleName)
        assertEquals("iphonesimulator", appTarget.sdkPlatform)
        assertEquals("17.0", appTarget.deploymentTarget)
        assertEquals(bridging, appTarget.bridgingHeader)
        assertTrue(appTarget.swiftFiles.contains(appSwift))
        assertTrue(appTarget.swiftFiles.contains(syncedAdded))
        assertFalse(appTarget.swiftFiles.contains(syncedExcluded))
        assertTrue(appTarget.cLikeFiles.contains(objcM))
        assertTrue(appTarget.headerSearchPaths.contains(xcodeDir.resolve("Pods/Headers")))

        val coreTarget = snapshot.projects.flatMap { it.targets }.first { it.name == "Core" }
        assertEquals(setOf(coreSwift), coreTarget.swiftFiles.toSet())
    }

    @Test
    fun discoversMatchingDerivedDataIndexAndCheckouts() {
        val root = temp.root.toPath().toRealPath()
        val workspace = Files.createDirectories(root.resolve("Demo.xcworkspace"))
        val derivedRoot = root.resolve("DerivedData")
        val correct = derivedRoot.resolve("Demo-correct")
        val foreign = derivedRoot.resolve("Demo-foreign")
        val checkouts = Files.createDirectories(correct.resolve("SourcePackages/checkouts"))
        val indexStore = Files.createDirectories(correct.resolve("Index.noindex/DataStore"))
        val debugProducts = Files.createDirectories(correct.resolve("Build/Products/Debug-iphonesimulator"))
        Files.createDirectories(foreign.resolve("SourcePackages/checkouts"))

        write(correct.resolve("info.plist"), "{ WorkspacePath = \"$workspace\"; }")
        write(foreign.resolve("info.plist"), "{ WorkspacePath = \"${root.resolve("Other.xcworkspace")}\"; }")

        val info = XcodeProjectReader.discoverDerivedData(derivedRoot, workspace)
        assertNotNull(info)
        assertEquals(checkouts, info!!.checkoutsDir)
        assertEquals(indexStore, info.indexStorePath)
        assertTrue(info.productDirs.contains(debugProducts))
    }

    @Test
    fun resolvesWorkspaceDerivedDataXcconfigInheritedAndSwiftFlags() {
        val root = temp.root.toPath().toRealPath()
        val exampleDir = Files.createDirectories(root.resolve("KiftShowcase/Example"))
        val workspace = Files.createDirectories(exampleDir.resolve("DemoApp.xcworkspace"))
        val projBundle = Files.createDirectories(exampleDir.resolve("DemoApp.xcodeproj"))
        val podsDir = Files.createDirectories(exampleDir.resolve("Pods"))
        val podsHeaders = Files.createDirectories(podsDir.resolve("Headers/Public"))
        val kmpFwDir = Files.createDirectories(root.resolve("KiftShowcaseKMP/build/framework"))
        val appSwift = write(exampleDir.resolve("DemoApp/ContentView.swift"), "struct ContentView {}\n")
        val testSwift = write(exampleDir.resolve("DemoAppTests/AppTests.swift"), "final class AppTests {}\n")

        val derivedRoot = Files.createDirectories(root.resolve("DerivedData"))
        val derivedApp = Files.createDirectories(derivedRoot.resolve("DemoApp-abc"))
        val prodSim = Files.createDirectories(derivedApp.resolve("Build/Products/Debug-iphonesimulator"))
        val podModuleDir = Files.createDirectories(prodSim.resolve("KiftShowcase"))
        val extIncludeDir = Files.createDirectories(prodSim.resolve("KiftShowcaseExtension"))
        val xcFwDir = Files.createDirectories(prodSim.resolve("XCFrameworkIntermediates/KiftShowcaseGraph"))
        val moduleMap = write(extIncludeDir.resolve("KiftShowcaseExtension.modulemap"), "framework module KiftShowcaseExtension {}\n")
        write(derivedApp.resolve("info.plist"), "{ WorkspacePath = \"$workspace\"; }")

        write(
            podsDir.resolve("Base.xcconfig"),
            """
            // comment line
            FRAMEWORK_SEARCH_PATHS = "${'$'}{PODS_CONFIGURATION_BUILD_DIR}/KiftShowcase" "${'$'}{PODS_XCFRAMEWORKS_BUILD_DIR}/KiftShowcaseGraph"
            HEADER_SEARCH_PATHS = "${'$'}{PODS_ROOT}/Headers/Public"
            OTHER_SWIFT_FLAGS = -Xcc -fmodule-map-file="${'$'}{PODS_CONFIGURATION_BUILD_DIR}/KiftShowcaseExtension/KiftShowcaseExtension.modulemap"
            OTHER_CFLAGS = -fmodule-map-file="${'$'}{PODS_CONFIGURATION_BUILD_DIR}/KiftShowcaseExtension/KiftShowcaseExtension.modulemap" -I"${'$'}{PODS_ROOT}/Headers/Public"
            """.trimIndent()
        )
        write(
            podsDir.resolve("Pods-DemoApp.debug.xcconfig"),
            """
            #include "Base.xcconfig"
            FRAMEWORK_SEARCH_PATHS[sdk=iphonesimulator*] = $(inherited) "${'$'}{PODS_ROOT}/../../../KiftShowcaseKMP/build/framework"
            FRAMEWORK_SEARCH_PATHS[sdk=iphoneos*] = /nonexistent/iphoneos/only
            SWIFT_INCLUDE_PATHS = "${'$'}{PODS_CONFIGURATION_BUILD_DIR}/KiftShowcaseExtension"
            OTHER_SWIFT_FLAGS = $(inherited) -load-plugin-executable /nonexistent/macro-tool#MacroTool
            """.trimIndent()
        )

        write(
            projBundle.resolve("project.pbxproj"),
            """
            {
              rootObject = ROOT;
              objects = {
                ROOT = { isa = PBXProject; mainGroup = MAIN; targets = (TEST_TARGET, APP_TARGET); buildConfigurationList = PROJ_CFGS; };
                PROJ_CFGS = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (PROJ_DEBUG); };
                PROJ_DEBUG = { isa = XCBuildConfiguration; name = Debug; buildSettings = { IPHONEOS_DEPLOYMENT_TARGET = 15.0; }; };
                MAIN = { isa = PBXGroup; sourceTree = "<group>"; children = (XCCFG, APP_SRC, TEST_SRC); };
                XCCFG = { isa = PBXFileReference; sourceTree = "<group>"; path = "Pods/Pods-DemoApp.debug.xcconfig"; };
                APP_SRC = { isa = PBXFileReference; sourceTree = "<group>"; path = "DemoApp/ContentView.swift"; };
                TEST_SRC = { isa = PBXFileReference; sourceTree = "<group>"; path = "DemoAppTests/AppTests.swift"; };
                APP_TARGET = {
                  isa = PBXNativeTarget;
                  name = "DemoApp";
                  productType = "com.apple.product-type.application";
                  buildPhases = (APP_SOURCES);
                  buildConfigurationList = APP_CFGS;
                };
                APP_CFGS = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (APP_DEBUG); };
                APP_DEBUG = {
                  isa = XCBuildConfiguration;
                  name = Debug;
                  baseConfigurationReference = XCCFG;
                  buildSettings = {
                    PRODUCT_NAME = "$(TARGET_NAME)";
                    SDKROOT = iphoneos;
                    SWIFT_ACTIVE_COMPILATION_CONDITIONS = "$(inherited) APP_COND";
                    OTHER_SWIFT_FLAGS = "$(inherited) -D COCOAPODS";
                  };
                };
                TEST_TARGET = {
                  isa = PBXNativeTarget;
                  name = "DemoAppTests";
                  productType = "com.apple.product-type.bundle.unit-test";
                  buildPhases = (TEST_SOURCES);
                  buildConfigurationList = TEST_CFGS;
                };
                TEST_CFGS = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (TEST_DEBUG); };
                TEST_DEBUG = {
                  isa = XCBuildConfiguration;
                  name = Debug;
                  buildSettings = { PRODUCT_NAME = "$(TARGET_NAME)"; SDKROOT = iphoneos; };
                };
                APP_SOURCES = { isa = PBXSourcesBuildPhase; files = (B1); };
                TEST_SOURCES = { isa = PBXSourcesBuildPhase; files = (B2); };
                B1 = { isa = PBXBuildFile; fileRef = APP_SRC; };
                B2 = { isa = PBXBuildFile; fileRef = TEST_SRC; };
              };
            }
            """.trimIndent()
        )
        write(
            workspace.resolve("contents.xcworkspacedata"),
            """
            <Workspace version="1.0">
              <FileRef location="group:DemoApp.xcodeproj"/>
            </Workspace>
            """.trimIndent()
        )

        val snapshot = AppleWorkspaceModel.read(workspace, root.resolve("KiftShowcaseKMP"), derivedRoot)
        val appTarget = snapshot.projects.first().targets.first { it.name == "DemoApp" }
        val testTarget = snapshot.projects.first().targets.first { it.name == "DemoAppTests" }

        assertEquals("DemoApp", appTarget.moduleName)
        assertEquals(AppleWorkspaceModel.ProductKind.APPLICATION, appTarget.productKind)
        assertEquals(AppleWorkspaceModel.ProductKind.UNIT_TEST, testTarget.productKind)
        assertFalse(appTarget.testTarget)
        assertTrue(testTarget.testTarget)
        assertTrue(appTarget.swiftFiles.contains(appSwift))
        assertTrue(testTarget.swiftFiles.contains(testSwift))
        assertTrue(appTarget.frameworkSearchPaths.contains(podModuleDir))
        assertTrue(appTarget.frameworkSearchPaths.contains(xcFwDir))
        assertTrue(appTarget.frameworkSearchPaths.contains(kmpFwDir))
        assertTrue(appTarget.headerSearchPaths.contains(podsHeaders))
        assertTrue(appTarget.swiftIncludePaths.contains(extIncludeDir))
        assertTrue(appTarget.swiftFlags.contains("-D"))
        assertTrue(appTarget.swiftFlags.contains("COCOAPODS"))
        assertTrue(appTarget.swiftFlags.contains("APP_COND"))
        assertTrue(appTarget.swiftFlags.contains("-fmodule-map-file=$moduleMap"))
        assertFalse(appTarget.swiftFlags.contains("-load-plugin-executable"))
        assertTrue(appTarget.cFlags.contains("-fmodule-map-file=$moduleMap"))
        assertTrue(appTarget.cFlags.contains("-I$podsHeaders"))
    }

    @Test
    fun findBestOwnerPrefersNestedWorkspaceOverAncestorPackage() {
        val root = temp.root.toPath().toRealPath()
        val kiftShowcaseDir = Files.createDirectories(root.resolve("KiftShowcase"))
        val pkgManifest = write(kiftShowcaseDir.resolve("Package.swift"), "// swift-tools-version: 5.9\n")
        val pkgViewSwift = write(kiftShowcaseDir.resolve("Sources/KiftShowcase/View.swift"), "public protocol View {}\n")

        val exampleDir = Files.createDirectories(kiftShowcaseDir.resolve("Example"))
        val xcworkspace = Files.createDirectories(exampleDir.resolve("KiftShowcaseApp.xcworkspace"))
        val appSwift = write(exampleDir.resolve("KiftShowcaseApp/ContentView.swift"), "struct ContentView: View {}\n")

        val pkgTarget = AppleWorkspaceModel.TargetInfo(
            "T_PKG", "KiftShowcase", "KiftShowcase", kiftShowcaseDir, "iphonesimulator", "13.0",
            listOf(pkgViewSwift), emptyList(), emptyList(), emptyList(), null, emptySet()
        )
        val pkgSnapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            pkgManifest, kiftShowcaseDir, "KiftShowcase", AppleWorkspaceModel.Kind.SWIFT_PACKAGE,
            listOf(AppleWorkspaceModel.ProjectInfo("KiftShowcase", pkgManifest, kiftShowcaseDir, listOf(pkgTarget), emptySet(), emptySet(), null, null, emptyList())),
            setOf(kiftShowcaseDir), emptySet(), emptySet(), emptyList()
        )

        val podsTarget = AppleWorkspaceModel.TargetInfo(
            "T_POD", "KiftShowcase", "KiftShowcase", exampleDir.resolve("Pods"), "iphonesimulator", "13.0",
            listOf(pkgViewSwift), emptyList(), emptyList(), emptyList(), null, emptySet()
        )
        val appTarget = AppleWorkspaceModel.TargetInfo(
            "T_APP", "KiftShowcaseApp", "KiftShowcaseApp", exampleDir, "iphonesimulator", "13.0",
            listOf(appSwift), emptyList(), emptyList(), emptyList(), null, emptySet()
        )
        val appSnapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            xcworkspace, exampleDir, "KiftShowcaseApp", AppleWorkspaceModel.Kind.XCWORKSPACE,
            listOf(AppleWorkspaceModel.ProjectInfo("KiftShowcaseApp", exampleDir.resolve("KiftShowcaseApp.xcodeproj"), exampleDir, listOf(appTarget, podsTarget), emptySet(), emptySet(), null, null, emptyList())),
            setOf(exampleDir), emptySet(), emptySet(), emptyList()
        )

        val pkgState = AppleWorkspaceService.WorkspaceEntryState(
            pkgSnapshot,
            CompileCommandsGenerator.Result(CompileCommandsGenerator.Mode.SWIFT_PM, null, null, 0),
            "KiftShowcase"
        )
        val appState = AppleWorkspaceService.WorkspaceEntryState(
            appSnapshot,
            CompileCommandsGenerator.Result(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, null, null, 2),
            "KiftShowcaseApp"
        )

        assertEquals(appState, AppleWorkspaceService.findBestOwner(listOf(pkgState, appState), appSwift))
        assertEquals(pkgState, AppleWorkspaceService.findBestOwner(listOf(pkgState, appState), pkgViewSwift))
        assertEquals(appState, AppleWorkspaceService.findBestOwner(listOf(appState), pkgViewSwift))
    }

    @Test
    fun collectsExternalPodSourceRootsWithoutSwallowingWorkspaceOrKmpRoot() {
        val root = temp.root.toPath().toRealPath()
        val repoRoot = Files.createDirectories(root.resolve("KiftShowcase"))
        val podModuleDir = Files.createDirectories(repoRoot.resolve("Modules/KiftShowcaseCore"))
        write(podModuleDir.resolve("KiftShowcaseCore.podspec"), "Pod::Spec.new {}\n")
        val podHeader = write(podModuleDir.resolve("Sources/KiftShowcaseCoreShims/Service.h"), "@protocol Service @end\n")

        val exampleDir = Files.createDirectories(repoRoot.resolve("Example"))
        val workspace = Files.createDirectories(exampleDir.resolve("App.xcworkspace"))
        val projBundle = Files.createDirectories(exampleDir.resolve("App.xcodeproj"))
        val podsProjBundle = Files.createDirectories(exampleDir.resolve("Pods/Pods.xcodeproj"))
        write(exampleDir.resolve("App/ContentView.swift"), "struct ContentView {}\n")

        val kmpBase = Files.createDirectories(root.resolve("KiftShowcaseKMP"))
        val kmpLocalSwift = write(kmpBase.resolve("business/Kit/Local.swift"), "struct Local {}\n")

        write(
            projBundle.resolve("project.pbxproj"),
            """
            {
              rootObject = ROOT;
              objects = {
                ROOT = { isa = PBXProject; mainGroup = MAIN; targets = (APP); buildConfigurationList = PC; };
                PC = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (PD); };
                PD = { isa = XCBuildConfiguration; name = Debug; buildSettings = {}; };
                MAIN = { isa = PBXGroup; sourceTree = "<group>"; children = (F1, F2); };
                F1 = { isa = PBXFileReference; sourceTree = "<group>"; path = "App/ContentView.swift"; };
                F2 = { isa = PBXFileReference; sourceTree = "<absolute>"; path = "$kmpLocalSwift"; };
                APP = { isa = PBXNativeTarget; name = "App"; buildPhases = (PH); buildConfigurationList = AC; };
                AC = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (AD); };
                AD = { isa = XCBuildConfiguration; name = Debug; buildSettings = { PRODUCT_NAME = "$(TARGET_NAME)"; }; };
                PH = { isa = PBXSourcesBuildPhase; files = (BF1, BF2); };
                BF1 = { isa = PBXBuildFile; fileRef = F1; };
                BF2 = { isa = PBXBuildFile; fileRef = F2; };
              };
            }
            """.trimIndent()
        )
        write(
            podsProjBundle.resolve("project.pbxproj"),
            """
            {
              rootObject = ROOT;
              objects = {
                ROOT = { isa = PBXProject; mainGroup = MAIN; targets = (POD); buildConfigurationList = PC; };
                PC = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (PD); };
                PD = { isa = XCBuildConfiguration; name = Debug; buildSettings = {}; };
                MAIN = { isa = PBXGroup; sourceTree = "<group>"; children = (H1); };
                H1 = { isa = PBXFileReference; sourceTree = "<absolute>"; path = "$podHeader"; };
                POD = { isa = PBXNativeTarget; name = "KiftShowcaseCore"; buildPhases = (PH); buildConfigurationList = AC; };
                AC = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (AD); };
                AD = { isa = XCBuildConfiguration; name = Debug; buildSettings = { PRODUCT_NAME = "KiftShowcaseCore"; }; };
                PH = { isa = PBXHeadersBuildPhase; files = (BH1); };
                BH1 = { isa = PBXBuildFile; fileRef = H1; };
              };
            }
            """.trimIndent()
        )
        write(
            workspace.resolve("contents.xcworkspacedata"),
            """
            <Workspace version="1.0">
              <FileRef location="group:App.xcodeproj"/>
              <FileRef location="group:Pods/Pods.xcodeproj"/>
            </Workspace>
            """.trimIndent()
        )

        val snapshot = AppleWorkspaceModel.read(workspace, kmpBase, root.resolve("EmptyDerived"))
        assertTrue(snapshot.externalSourceRoots.contains(podModuleDir))
        assertFalse(snapshot.externalSourceRoots.contains(repoRoot))
        assertFalse(snapshot.externalSourceRoots.contains(exampleDir))
        assertFalse(snapshot.externalSourceRoots.contains(kmpBase))
        assertFalse(snapshot.ownsFile(podHeader))
        assertTrue(snapshot.containsTargetSourceFile(podHeader))
    }

    @Test
    fun plansNonOverlappingModuleContentRootsAcrossWorkspacesAndKmp() {
        val root = temp.root.toPath().toRealPath()
        val kiftShowcase = root.resolve("KiftShowcase")
        val example = kiftShowcase.resolve("Example")
        val composeModule = kiftShowcase.resolve("Modules/KiftShowcaseCore")
        val coreSources = kiftShowcase.resolve("Sources")
        val kmpLocal = root.resolve("KiftShowcaseKMP/iosPod")

        val single = AppleWorkspaceModules.planContentRoots(
            listOf(example, composeModule, coreSources, kmpLocal),
            listOf(kmpLocal)
        )
        assertEquals(setOf(example, composeModule, coreSources), single.keys)
        assertTrue(single.values.all { it.isEmpty() })

        val appUnderPkg = AppleWorkspaceModules.planContentRoots(
            listOf(example, composeModule, coreSources),
            listOf(kiftShowcase)
        )
        assertTrue(appUnderPkg.isEmpty())

        val pkgOverApp = AppleWorkspaceModules.planContentRoots(
            listOf(kiftShowcase),
            listOf(example, composeModule, coreSources)
        )
        assertEquals(setOf(kiftShowcase), pkgOverApp.keys)
        assertEquals(setOf(example, composeModule, coreSources), pkgOverApp[kiftShowcase])
    }

    @Test
    fun findBestOwnerUsesExternalSourceRootsWhenPackageIsNotImported() {
        val root = temp.root.toPath().toRealPath()
        val kiftShowcaseDir = Files.createDirectories(root.resolve("KiftShowcase"))
        val pkgManifest = write(kiftShowcaseDir.resolve("Package.swift"), "// swift-tools-version: 5.9\n")
        val pkgViewSwift = write(kiftShowcaseDir.resolve("Sources/KiftShowcase/View.swift"), "public protocol View {}\n")

        val composePodRoot = Files.createDirectories(kiftShowcaseDir.resolve("Modules/KiftShowcaseCore"))
        val composeNewFile = write(composePodRoot.resolve("Sources/NewFile.swift"), "struct NewFile {}\n")

        val exampleDir = Files.createDirectories(kiftShowcaseDir.resolve("Example"))
        val xcworkspace = Files.createDirectories(exampleDir.resolve("KiftShowcaseApp.xcworkspace"))
        val appSwift = write(exampleDir.resolve("KiftShowcaseApp/ContentView.swift"), "struct ContentView: View {}\n")

        val pkgSnapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            pkgManifest, kiftShowcaseDir, "KiftShowcase", AppleWorkspaceModel.Kind.SWIFT_PACKAGE,
            emptyList(), setOf(kiftShowcaseDir), emptySet(), emptySet(), emptyList()
        )
        val appSnapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            xcworkspace, exampleDir, "KiftShowcaseApp", AppleWorkspaceModel.Kind.XCWORKSPACE,
            emptyList(), setOf(exampleDir), emptySet(), emptySet(), emptyList(),
            setOf(composePodRoot, kiftShowcaseDir.resolve("Sources"))
        )

        val pkgState = AppleWorkspaceService.WorkspaceEntryState(
            pkgSnapshot,
            CompileCommandsGenerator.Result(CompileCommandsGenerator.Mode.SWIFT_PM, null, null, 0),
            "KiftShowcase"
        )
        val appState = AppleWorkspaceService.WorkspaceEntryState(
            appSnapshot,
            CompileCommandsGenerator.Result(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, null, null, 1),
            "KiftShowcaseApp"
        )

        assertEquals(appState, AppleWorkspaceService.findBestOwner(listOf(appState), composeNewFile))
        assertEquals(pkgState, AppleWorkspaceService.findBestOwner(listOf(pkgState, appState), pkgViewSwift))
        assertEquals(pkgState, AppleWorkspaceService.findBestOwner(listOf(pkgState, appState), composeNewFile))
        assertEquals(appState, AppleWorkspaceService.findBestOwner(listOf(pkgState, appState), appSwift))
    }

    @Test
    fun parsesDefinesModuleAndModuleMapFileOnFrameworkTarget() {
        val root = temp.root.toPath().toRealPath()
        val podsDir = root.resolve("Pods")
        write(podsDir.resolve("ComposeRenderEffect.swift"), "protocol AnyComposeRenderEffect: ComposeRenderEffect {}\n")
        val moduleMap = write(
            podsDir.resolve("Target Support Files/KiftShowcaseCore/KiftShowcaseCore.modulemap"),
            "framework module KiftShowcaseCore {\n  umbrella header \"KiftShowcaseCore-umbrella.h\"\n}\n"
        )
        val projBundle = podsDir.resolve("Pods.xcodeproj")
        write(
            projBundle.resolve("project.pbxproj"),
            """
            {
              rootObject = ROOT;
              objects = {
                ROOT = { isa = PBXProject; mainGroup = MAIN; targets = (POD); buildConfigurationList = PC; };
                PC = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (PD); };
                PD = { isa = XCBuildConfiguration; name = Debug; buildSettings = { IPHONEOS_DEPLOYMENT_TARGET = 13.0; }; };
                MAIN = { isa = PBXGroup; sourceTree = "<group>"; children = (F1); };
                F1 = { isa = PBXFileReference; sourceTree = "<group>"; path = "ComposeRenderEffect.swift"; };
                POD = { isa = PBXNativeTarget; name = "KiftShowcaseCore"; productType = "com.apple.product-type.framework"; buildPhases = (PH); buildConfigurationList = AC; };
                AC = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (AD); };
                AD = {
                  isa = XCBuildConfiguration;
                  name = Debug;
                  buildSettings = {
                    PRODUCT_NAME = KiftShowcaseCore;
                    PRODUCT_MODULE_NAME = KiftShowcaseCore;
                    SDKROOT = iphoneos;
                    DEFINES_MODULE = YES;
                    MODULEMAP_FILE = "Target Support Files/KiftShowcaseCore/KiftShowcaseCore.modulemap";
                  };
                };
                PH = { isa = PBXSourcesBuildPhase; files = (BF); };
                BF = { isa = PBXBuildFile; fileRef = F1; };
              };
            }
            """.trimIndent()
        )

        val snapshot = AppleWorkspaceModel.read(projBundle)
        val podTarget = snapshot.projects.first().targets.first()
        assertEquals(AppleWorkspaceModel.ProductKind.FRAMEWORK, podTarget.productKind)
        assertTrue(podTarget.definesModule)
        assertEquals(moduleMap, podTarget.moduleMapFile)
    }

    private fun write(file: Path, content: String): Path {
        Files.createDirectories(file.parent)
        return Files.writeString(file, content).toRealPath()
    }
}
