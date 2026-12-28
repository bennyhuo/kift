package com.bennyhuo.kift.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class KmpExportedApiFinderTest {
    @Test
    fun extractsExportedObjCClassAndMethodWithSwiftName() {
        val header = """
            __attribute__((objc_subclassing_restricted))
            __attribute__((swift_name("GreetingService")))
            @interface SharedGreetingService : SharedBase
            - (instancetype)init __attribute__((swift_name("init()"))) __attribute__((objc_designated_initializer));
            - (NSString *)greetName:(NSString *)name __attribute__((swift_name("greet(name:)")));
            @property (readonly) NSString *platform __attribute__((swift_name("platform")));
            @end
        """.trimIndent()

        val info = KmpHeaderResolver.HeaderInfo(isKmpHeader = true, frameworkName = "Shared", classPrefix = "Shared")
        val fakePath = Path.of("/tmp/Shared.framework/Headers/Shared.h")

        val classMatch = KmpExportedApiFinder.findInHeaderText(fakePath, info, header, "GreetingService", null)
        assertNotNull(classMatch)
        assertEquals("GreetingService", classMatch!!.swiftNameHint)
        assertTrue(classMatch.objcSnippet.contains("@interface SharedGreetingService"))

        val methodMatch = KmpExportedApiFinder.findInHeaderText(fakePath, info, header, "GreetingService", "greet")
        assertNotNull(methodMatch)
        assertEquals("greet(name:)", methodMatch!!.swiftNameHint)
        assertTrue(methodMatch.objcSnippet.contains("greetName:"))
    }
}
