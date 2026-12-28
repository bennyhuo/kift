package com.bennyhuo.kift.workspace

import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class AppleWorkspaceServiceTest {

    @Test
    fun hasMissingXcodeIndexReportsOnlyXcodeWorkspacesWithoutIndexStore() {
        val wsDir = Path.of("/Users/dev/App")
        val entry = wsDir.resolve("App.xcworkspace")
        val indexStore = Path.of("/Users/dev/DerivedData/App/Index.noindex/DataStore")

        val xcodeNoIndex = AppleWorkspaceModel.WorkspaceSnapshot(
            entry, wsDir, "App", AppleWorkspaceModel.Kind.XCWORKSPACE,
            listOf(
                AppleWorkspaceModel.ProjectInfo(
                    "App", entry, wsDir, emptyList(), emptySet(), emptySet(), null, null, emptyList()
                )
            ),
            setOf(wsDir), emptySet(), emptySet(), emptyList()
        )
        val xcodeWithIndex = AppleWorkspaceModel.WorkspaceSnapshot(
            entry, wsDir, "App", AppleWorkspaceModel.Kind.XCWORKSPACE,
            listOf(
                AppleWorkspaceModel.ProjectInfo(
                    "App", entry, wsDir, emptyList(), emptySet(), emptySet(), null, indexStore, emptyList()
                )
            ),
            setOf(wsDir), emptySet(), emptySet(), emptyList()
        )
        val swiftPm = AppleWorkspaceModel.WorkspaceSnapshot(
            wsDir.resolve("Package.swift"), wsDir, "Pkg", AppleWorkspaceModel.Kind.SWIFT_PACKAGE,
            emptyList(), setOf(wsDir), emptySet(), emptySet(), emptyList()
        )

        val generatedDb = CompileCommandsGenerator.Result(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, wsDir, ".", 5)
        val bspDb = CompileCommandsGenerator.Result(CompileCommandsGenerator.Mode.BUILD_SERVER, null, null, 0)
        val swiftPmDb = CompileCommandsGenerator.Result(CompileCommandsGenerator.Mode.SWIFT_PM, null, null, 0)

        assertTrue(AppleWorkspaceService.hasMissingXcodeIndex(xcodeNoIndex, generatedDb))
        assertFalse(AppleWorkspaceService.hasMissingXcodeIndex(xcodeWithIndex, generatedDb))
        assertFalse(AppleWorkspaceService.hasMissingXcodeIndex(xcodeNoIndex, bspDb))
        assertFalse(AppleWorkspaceService.hasMissingXcodeIndex(swiftPm, swiftPmDb))
    }

    @Test
    fun storageKeyAndResolveEntryPathSupportBothInRepoAndExternalPaths() {
        val base = Path.of("/Users/dev/workspace/KiftShowcaseKMP")
        val external = Path.of("/Users/dev/workspace/KiftShowcase/Example/KiftShowcaseApp.xcworkspace")
        val internal = Path.of("/Users/dev/workspace/KiftShowcaseKMP/iosApp/iosApp.xcodeproj")

        val extKey = AppleWorkspaceService.storageKey(base, external)
        assertEquals("/Users/dev/workspace/KiftShowcase/Example/KiftShowcaseApp.xcworkspace", extKey)
        assertEquals(external, AppleWorkspaceService.resolveEntryPath(base, extKey))

        val intKey = AppleWorkspaceService.storageKey(base, internal)
        assertEquals("iosApp/iosApp.xcodeproj", intKey)
        assertEquals(internal, AppleWorkspaceService.resolveEntryPath(base, intKey))

        assertEquals(external, AppleWorkspaceService.resolveEntryPath(base, "../KiftShowcase/Example/KiftShowcaseApp.xcworkspace"))
    }

    @Test
    fun displayNameForEntryFormatsWorkspaceProjectAndSwiftPackageNames() {
        assertEquals("KiftShowcaseApp", AppleWorkspaceService.displayNameForEntry(Path.of("/tmp/KiftShowcaseApp.xcworkspace")))
        assertEquals("iosApp", AppleWorkspaceService.displayNameForEntry(Path.of("/tmp/iosApp.xcodeproj")))
        assertEquals("MyKit", AppleWorkspaceService.displayNameForEntry(Path.of("/tmp/MyKit/Package.swift")))
    }
}
