package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class AppleSdkHeaderResolverTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun resolvesHeadersInSyntheticSdkLayout() {
        val sdk = temp.root.toPath().toRealPath()
        val uiKitHeaders = Files.createDirectories(sdk.resolve("System/Library/Frameworks/UIKit.framework/Headers"))
        val quartzHeaders = Files.createDirectories(sdk.resolve("System/Library/Frameworks/QuartzCore.framework/Headers"))
        val objcDir = Files.createDirectories(sdk.resolve("usr/include/objc"))

        val vcHeader = Files.writeString(
            uiKitHeaders.resolve("UIViewController.h"),
            """
            @interface UIViewController : UIResponder
            @end
            """.trimIndent()
        )
        val caHeader = Files.writeString(
            quartzHeaders.resolve("CALayer.h"),
            """
            @interface CALayer : NSObject
            @end
            @interface CAMetalLayer : CALayer
            @end
            """.trimIndent()
        )
        val nsObjectHeader = Files.writeString(
            objcDir.resolve("NSObject.h"),
            """
            @protocol NSObject
            @end
            @interface NSObject <NSObject>
            @end
            """.trimIndent()
        )

        val vc = AppleSdkHeaderResolver.resolveInSdk(sdk, "platform.UIKit", "UIViewController", false)
        assertNotNull(vc)
        assertEquals(vcHeader, vc!!.path)

        val metal = AppleSdkHeaderResolver.resolveInSdk(sdk, "platform.QuartzCore", "CAMetalLayer", false)
        assertNotNull(metal)
        assertEquals(caHeader, metal!!.path)

        val nsObjClass = AppleSdkHeaderResolver.resolveInSdk(sdk, "platform.darwin", "NSObject", false)
        assertNotNull(nsObjClass)
        assertEquals(nsObjectHeader, nsObjClass!!.path)

        val nsObjProto = AppleSdkHeaderResolver.resolveInSdk(sdk, "platform.darwin", "NSObject", true)
        assertNotNull(nsObjProto)
        assertEquals(nsObjectHeader, nsObjProto!!.path)
        assertNotEquals(nsObjClass.offset, nsObjProto.offset)
    }

    @Test
    fun resolvesRealXcodeIosSimulatorSdkHeaders() {
        val sdkPath = CompileCommandsGenerator.findSdkPath("iphonesimulator")
        Assume.assumeNotNull("iOS Simulator SDK is required", sdkPath)

        val vc = AppleSdkHeaderResolver.resolve("platform.UIKit", "UIViewController", false)
        assertNotNull("Expected UIViewController in iOS Simulator SDK", vc)
        assertTrue(vc!!.path.toString().endsWith("UIViewController.h"))

        val nsObj = AppleSdkHeaderResolver.resolve("platform.darwin", "NSObject", false)
        assertNotNull("Expected NSObject class in iOS Simulator SDK", nsObj)
        assertTrue(nsObj!!.path.toString().endsWith("NSObject.h"))

        val nsObjProto = AppleSdkHeaderResolver.resolve("platform.Foundation", "NSObject", true)
        assertNotNull("Expected NSObject protocol in iOS Simulator SDK", nsObjProto)

        val metalLayer = AppleSdkHeaderResolver.resolve("platform.QuartzCore", "CAMetalLayer", false)
        assertNotNull("Expected CAMetalLayer in iOS Simulator SDK", metalLayer)
    }
}
