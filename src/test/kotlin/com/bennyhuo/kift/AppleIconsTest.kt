package com.bennyhuo.kift

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import org.junit.Assert.assertNotNull
import org.junit.Test

class AppleIconsTest {

    @Test
    fun allIconResourcesAndDarkVariantsExistOnClasspath() {
        val bases = listOf(
            "xcodeToolWindow",
            "xcode",
            "xcodeProject",
            "swiftPackage",
            "targetApplication",
            "targetExtension",
            "targetTest",
            "targetFramework",
            "targetLibrary",
            "targetTool",
            "targetGeneric",
            "iosDevice",
            "iosSimulator"
        )
        val loader = AppleIcons::class.java
        for (base in bases) {
            assertNotNull("Missing /icons/$base.svg", loader.getResource("/icons/$base.svg"))
            assertNotNull("Missing /icons/${base}_dark.svg", loader.getResource("/icons/${base}_dark.svg"))
        }

        assertNotNull(AppleIcons.XcodeToolWindow)
        for (kind in AppleWorkspaceModel.Kind.entries) {
            assertNotNull(AppleIcons.forWorkspaceKind(kind))
        }
        for (kind in AppleWorkspaceModel.ProductKind.entries) {
            assertNotNull(AppleIcons.forProductKind(kind))
        }
    }
}
