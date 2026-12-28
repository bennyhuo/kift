package com.bennyhuo.kift.run

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class XcodeSchemeReaderTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun discoversSharedAndUserAppSchemesIgnoresPodsAndPrioritizesPrimaryApps() {
        val root = temp.root.toPath().toRealPath()
        val workspace = Files.createDirectories(root.resolve("KiftShowcaseApp.xcworkspace"))
        val appProj = Files.createDirectories(root.resolve("KiftShowcaseApp.xcodeproj"))
        val podsProj = Files.createDirectories(root.resolve("Pods/Pods.xcodeproj"))

        Files.writeString(
            workspace.resolve("contents.xcworkspacedata"),
            """
            <Workspace version="1.0">
              <FileRef location="group:KiftShowcaseApp.xcodeproj"/>
              <FileRef location="group:Pods/Pods.xcodeproj"/>
            </Workspace>
            """.trimIndent()
        )

        val sharedDir = Files.createDirectories(appProj.resolve("xcshareddata/xcschemes"))
        Files.writeString(sharedDir.resolve("KiftShowcaseApp.xcscheme"), appSchemeXml("KiftShowcaseApp", "KiftShowcaseApp.app", "Debug"))
        Files.writeString(sharedDir.resolve("KiftShowcaseApp-Inhouse.xcscheme"), appSchemeXml("KiftShowcaseApp", "KiftShowcaseApp.app", "Inhouse"))
        Files.writeString(sharedDir.resolve("KiftShowcaseAppRenderer.xcscheme"), appSchemeXml("KiftShowcaseAppRenderer", "KiftShowcaseAppRenderer.app", "Debug"))
        Files.writeString(sharedDir.resolve("KiftShowcaseCoreConsistencyTest.xcscheme"), appSchemeXml("KiftShowcaseApp", "KiftShowcaseApp.app", "Debug"))
        Files.writeString(sharedDir.resolve("KiftShowcaseBenchmarkApp.xcscheme"), appSchemeXml("KiftShowcaseBenchmarkApp", "KiftShowcaseBenchmarkApp.app", "Release"))
        Files.writeString(sharedDir.resolve("KiftShowcaseAppProfile.xcscheme"), appSchemeXml("KiftShowcaseAppProfile", "KiftShowcaseAppProfile.app", "Debug"))
        // Non-.app framework scheme should be filtered out.
        Files.writeString(sharedDir.resolve("KiftShowcaseKit.xcscheme"), appSchemeXml("KiftShowcaseKit", "KiftShowcaseKit.framework", "Debug"))

        val userDir = Files.createDirectories(appProj.resolve("xcuserdata/dev.xcuserdatad/xcschemes"))
        // Duplicate of shared scheme in xcuserdata should keep shared version (Debug, not Release).
        Files.writeString(userDir.resolve("KiftShowcaseApp.xcscheme"), appSchemeXml("KiftShowcaseApp", "KiftShowcaseApp.app", "Release"))
        Files.writeString(userDir.resolve("CustomDevApp.xcscheme"), appSchemeXml("CustomDevApp", "CustomDevApp.app", "Debug"))

        // Pods schemes hidden by xcschememanagement.plist are excluded from auto-sync, but shown when includeHiddenPods=true.
        val podsSchemesDir = Files.createDirectories(podsProj.resolve("xcuserdata/dev.xcuserdatad/xcschemes"))
        Files.writeString(podsSchemesDir.resolve("KiftShowcaseTests-CoreApp.xcscheme"), appSchemeXml("KiftShowcaseTests-CoreApp", "KiftShowcaseTests-CoreApp.app", "Debug"))
        Files.writeString(podsSchemesDir.resolve("ExplicitShownPodApp.xcscheme"), appSchemeXml("ExplicitShownPodApp", "ExplicitShownPodApp.app", "Debug"))
        Files.writeString(
            podsSchemesDir.resolve("xcschememanagement.plist"),
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
              <key>SchemeUserState</key>
              <dict>
                <key>KiftShowcaseTests-CoreApp.xcscheme</key>
                <dict><key>isShown</key><false/></dict>
                <key>ExplicitShownPodApp.xcscheme</key>
                <dict><key>isShown</key><true/></dict>
              </dict>
            </dict>
            </plist>
            """.trimIndent()
        )

        val discovered = XcodeSchemeReader.discoverRunnableSchemes(workspace)
        assertEquals(8, discovered.size)
        assertEquals("KiftShowcaseApp", discovered.first().name)
        assertEquals("Debug", discovered.first().buildConfiguration)
        assertEquals("ExplicitShownPodApp", discovered.last().name)

        // Editor discovery with includeHiddenPods=true also surfaces hidden Pods app schemes at the end.
        val withHiddenPods = XcodeSchemeReader.discoverRunnableSchemes(workspace, includeHiddenPods = true)
        assertEquals(9, withHiddenPods.size)
        assertEquals(
            listOf("ExplicitShownPodApp", "KiftShowcaseTests-CoreApp"),
            withHiddenPods.filter { it.fromPods }.map { it.name }
        )

        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            workspace, root, "KiftShowcaseApp", AppleWorkspaceModel.Kind.XCWORKSPACE,
            listOf(
                AppleWorkspaceModel.ProjectInfo("KiftShowcaseApp", appProj, root, emptyList(), emptySet(), emptySet(), null, null, emptyList()),
                AppleWorkspaceModel.ProjectInfo("Pods", podsProj, root.resolve("Pods"), emptyList(), emptySet(), emptySet(), null, null, emptyList())
            ),
            setOf(root), emptySet(), emptySet(), emptyList()
        )
        // Auto-sync retains all visible schemes (including KiftShowcaseAppRenderer & secondary variants) in priority order.
        val autoSelected = XcodeSchemeReader.selectAutoSyncSchemes(snapshot, discovered)
        assertEquals(
            listOf(
                "KiftShowcaseApp",
                "CustomDevApp",
                "KiftShowcaseApp-Inhouse",
                "KiftShowcaseAppProfile",
                "KiftShowcaseAppRenderer",
                "KiftShowcaseBenchmarkApp",
                "KiftShowcaseCoreConsistencyTest",
                "ExplicitShownPodApp"
            ),
            autoSelected.map { it.name }
        )
    }

    @Test
    fun mapsProductKindsAndEnrichesSchemesFromTargetInfo() {
        assertEquals(
            AppleWorkspaceModel.ProductKind.APPLICATION,
            AppleWorkspaceModel.ProductKind.fromProductType("com.apple.product-type.application")
        )
        assertEquals(
            AppleWorkspaceModel.ProductKind.APP_EXTENSION,
            AppleWorkspaceModel.ProductKind.fromProductType("com.apple.product-type.app-extension")
        )
        assertEquals(
            AppleWorkspaceModel.ProductKind.UNIT_TEST,
            AppleWorkspaceModel.ProductKind.fromProductType("com.apple.product-type.bundle.unit-test")
        )
        assertEquals(
            AppleWorkspaceModel.ProductKind.UI_TEST,
            AppleWorkspaceModel.ProductKind.fromProductType("com.apple.product-type.bundle.ui-testing")
        )
        assertEquals(
            AppleWorkspaceModel.ProductKind.FRAMEWORK,
            AppleWorkspaceModel.ProductKind.fromProductType("com.apple.product-type.framework")
        )
        assertEquals(
            AppleWorkspaceModel.ProductKind.LIBRARY,
            AppleWorkspaceModel.ProductKind.fromProductType("com.apple.product-type.library.static")
        )
        assertEquals(
            AppleWorkspaceModel.ProductKind.COMMAND_LINE_TOOL,
            AppleWorkspaceModel.ProductKind.fromProductType("com.apple.product-type.tool")
        )

        val root = temp.root.toPath().toRealPath()
        val proj = Files.createDirectories(root.resolve("Host.xcodeproj"))
        val schemesDir = Files.createDirectories(proj.resolve("xcshareddata/xcschemes"))
        Files.writeString(schemesDir.resolve("HostApp.xcscheme"), appSchemeXml("HostApp", "HostApp.app", "Debug"))
        Files.writeString(schemesDir.resolve("ShareExt.xcscheme"), appSchemeXml("ShareExt", "ShareExt.appex", "Debug"))
        Files.writeString(schemesDir.resolve("HelperTool.xcscheme"), appSchemeXml("HelperTool", "HelperTool", "Debug"))
        Files.writeString(schemesDir.resolve("CoreKit.xcscheme"), appSchemeXml("CoreKit", "CoreKit.framework", "Debug"))

        val extTarget = AppleWorkspaceModel.TargetInfo(
            "EXT", "ShareExt", "ShareExt", root, "iphonesimulator", "17.0",
            emptyList(), emptyList(), emptyList(), emptyList(), null, emptySet(),
            productType = "com.apple.product-type.app-extension"
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            proj, root, "Host", AppleWorkspaceModel.Kind.XCODEPROJ,
            listOf(AppleWorkspaceModel.ProjectInfo("Host", proj, root, listOf(extTarget), emptySet(), emptySet(), null, null, emptyList())),
            setOf(root), emptySet(), emptySet(), emptyList()
        )
        val discovered = XcodeSchemeReader.discoverRunnableSchemes(snapshot)
        assertEquals(listOf("HostApp", "HelperTool", "ShareExt"), discovered.map { it.name })
        assertEquals(
            mapOf(
                "HostApp" to AppleWorkspaceModel.ProductKind.APPLICATION,
                "HelperTool" to AppleWorkspaceModel.ProductKind.COMMAND_LINE_TOOL,
                "ShareExt" to AppleWorkspaceModel.ProductKind.APP_EXTENSION
            ),
            discovered.associate { it.name to it.productKind }
        )
    }

    @Test
    fun fallsBackToNonTestTargetsWhenNoXcschemeFilesExist() {
        val root = temp.root.toPath().toRealPath()
        val proj = Files.createDirectories(root.resolve("MyApp.xcodeproj"))
        val swiftFile = Files.writeString(root.resolve("App.swift"), "struct App {}\n")

        val appTarget = AppleWorkspaceModel.TargetInfo(
            "APP", "MyApp", "MyApp", root, "iphonesimulator", "16.0",
            listOf(swiftFile), emptyList(), emptyList(), emptyList(), null, emptySet(), testTarget = false
        )
        val testTarget = AppleWorkspaceModel.TargetInfo(
            "TEST", "MyAppTests", "MyAppTests", root, "iphonesimulator", "16.0",
            listOf(swiftFile), emptyList(), emptyList(), emptyList(), null, emptySet(), testTarget = true
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            proj, root, "MyApp", AppleWorkspaceModel.Kind.XCODEPROJ,
            listOf(
                AppleWorkspaceModel.ProjectInfo("MyApp", proj, root, listOf(testTarget, appTarget), emptySet(), emptySet(), null, null, emptyList())
            ),
            setOf(root), emptySet(), emptySet(), emptyList()
        )

        val schemes = XcodeSchemeReader.discoverRunnableSchemes(snapshot)
        assertEquals(listOf("MyApp"), schemes.map { it.name })
    }

    private fun appSchemeXml(blueprintName: String, buildableName: String, config: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <Scheme version="1.7">
          <LaunchAction buildConfiguration="$config">
            <BuildableProductRunnable runnableDebuggingMode="0">
              <BuildableReference
                BuildableIdentifier="primary"
                BlueprintIdentifier="1234"
                BuildableName="$buildableName"
                BlueprintName="$blueprintName"
                ReferencedContainer="container:KiftShowcaseApp.xcodeproj"/>
            </BuildableProductRunnable>
          </LaunchAction>
        </Scheme>
    """.trimIndent()
}
