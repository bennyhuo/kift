package com.bennyhuo.kift

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.intellij.openapi.util.IconLoader
import java.nio.file.Path
import javax.swing.Icon

/**
 * Shared Xcode, target-product, and Apple device icons for tool windows, run configurations, and device selectors.
 */
object AppleIcons {
    @JvmField
    val XcodeToolWindow: Icon = IconLoader.getIcon("/icons/xcodeToolWindow.svg", AppleIcons::class.java)

    @JvmField
    val Xcode: Icon = IconLoader.getIcon("/icons/xcode.svg", AppleIcons::class.java)

    @JvmField
    val XcodeProject: Icon = IconLoader.getIcon("/icons/xcodeProject.svg", AppleIcons::class.java)

    @JvmField
    val SwiftPackage: Icon = IconLoader.getIcon("/icons/swiftPackage.svg", AppleIcons::class.java)

    @JvmField
    val TargetApplication: Icon = IconLoader.getIcon("/icons/targetApplication.svg", AppleIcons::class.java)

    @JvmField
    val TargetExtension: Icon = IconLoader.getIcon("/icons/targetExtension.svg", AppleIcons::class.java)

    @JvmField
    val TargetTest: Icon = IconLoader.getIcon("/icons/targetTest.svg", AppleIcons::class.java)

    @JvmField
    val TargetFramework: Icon = IconLoader.getIcon("/icons/targetFramework.svg", AppleIcons::class.java)

    @JvmField
    val TargetLibrary: Icon = IconLoader.getIcon("/icons/targetLibrary.svg", AppleIcons::class.java)

    @JvmField
    val TargetTool: Icon = IconLoader.getIcon("/icons/targetTool.svg", AppleIcons::class.java)

    @JvmField
    val TargetGeneric: Icon = IconLoader.getIcon("/icons/targetGeneric.svg", AppleIcons::class.java)

    @JvmField
    val IosDevice: Icon = IconLoader.getIcon("/icons/iosDevice.svg", AppleIcons::class.java)

    @JvmField
    val IosSimulator: Icon = IconLoader.getIcon("/icons/iosSimulator.svg", AppleIcons::class.java)

    fun forWorkspaceKind(kind: AppleWorkspaceModel.Kind): Icon = when (kind) {
        AppleWorkspaceModel.Kind.XCWORKSPACE -> Xcode
        AppleWorkspaceModel.Kind.XCODEPROJ -> XcodeProject
        AppleWorkspaceModel.Kind.SWIFT_PACKAGE -> SwiftPackage
    }

    fun forWorkspaceEntry(entry: Path): Icon {
        val name = entry.fileName?.toString().orEmpty()
        return when {
            name.endsWith(".xcworkspace", ignoreCase = true) -> Xcode
            name.endsWith(".xcodeproj", ignoreCase = true) -> XcodeProject
            else -> SwiftPackage
        }
    }

    fun forProductKind(kind: AppleWorkspaceModel.ProductKind): Icon = when (kind) {
        AppleWorkspaceModel.ProductKind.APPLICATION -> TargetApplication
        AppleWorkspaceModel.ProductKind.APP_EXTENSION -> TargetExtension
        AppleWorkspaceModel.ProductKind.UNIT_TEST,
        AppleWorkspaceModel.ProductKind.UI_TEST -> TargetTest
        AppleWorkspaceModel.ProductKind.FRAMEWORK -> TargetFramework
        AppleWorkspaceModel.ProductKind.LIBRARY -> TargetLibrary
        AppleWorkspaceModel.ProductKind.COMMAND_LINE_TOOL -> TargetTool
        AppleWorkspaceModel.ProductKind.BUNDLE,
        AppleWorkspaceModel.ProductKind.OTHER -> TargetGeneric
    }
}
