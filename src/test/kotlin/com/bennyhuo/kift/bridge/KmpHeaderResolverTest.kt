package com.bennyhuo.kift.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class KmpHeaderResolverTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun inspectsKmpAndNonKmpHeadersAccurately() {
        val root = temp.root.toPath().toRealPath()
        val kmpHeader = Files.createDirectories(root.resolve("Shared.framework/Headers")).resolve("Shared.h")
        Files.writeString(kmpHeader, SAMPLE_KMP_HEADER)

        val info = KmpHeaderResolver.inspectHeader(kmpHeader)
        assertTrue(info.isKmpHeader)
        assertEquals("Shared", info.frameworkName)
        assertEquals("Shared", info.classPrefix)

        val unprefixedHeader = Files.createDirectories(root.resolve("Plain.framework/Headers")).resolve("Plain.h")
        Files.writeString(
            unprefixedHeader,
            """
            __attribute__((swift_name("KotlinBase")))
            @interface KotlinBase : NSObject
            @end
            @interface KotlinInt : NSNumber
            @end
            """.trimIndent()
        )
        val unprefixedInfo = KmpHeaderResolver.inspectHeader(unprefixedHeader)
        assertTrue(unprefixedInfo.isKmpHeader)
        assertEquals("", unprefixedInfo.classPrefix)

        val normalHeader = Files.createDirectories(root.resolve("Normal.framework/Headers")).resolve("Normal.h")
        Files.writeString(normalHeader, "@interface NormalObj : NSObject\n@end\n")
        assertFalse(KmpHeaderResolver.inspectHeader(normalHeader).isKmpHeader)

        val nonFramework = Files.writeString(root.resolve("Foo.h"), SAMPLE_KMP_HEADER)
        assertFalse(KmpHeaderResolver.inspectHeader(nonFramework).isKmpHeader)
    }

    @Test
    fun parsesFacadeObjectMethodPropertyAndProtocolLines() {
        val lines = SAMPLE_KMP_HEADER.split("\n")

        val facadeLine = indexOfLine(lines, "@interface SharedHelloWorldKt")
        val facade = KmpHeaderResolver.parseTargetAtLine(SAMPLE_KMP_HEADER, facadeLine, "Shared")
        assertNotNull(facade)
        assertEquals(KmpHeaderResolver.TargetKind.FILE_FACADE, facade!!.kind)
        assertEquals("HelloWorldKt", facade.ownerKotlinName)

        val topFuncLine = indexOfLine(lines, "SimpleBoxViewController")
        val topFunc = KmpHeaderResolver.parseTargetAtLine(SAMPLE_KMP_HEADER, topFuncLine, "Shared")
        assertNotNull(topFunc)
        assertEquals(KmpHeaderResolver.TargetKind.METHOD, topFunc!!.kind)
        assertTrue(topFunc.ownerIsFacade)
        assertEquals("HelloWorldKt", topFunc.ownerKotlinName)
        assertEquals("SimpleBoxViewController", topFunc.memberName)
        assertEquals(emptyList<String>(), topFunc.swiftLabels)

        val sharedLine = indexOfLine(lines, "+ (instancetype)shared")
        val shared = KmpHeaderResolver.parseTargetAtLine(SAMPLE_KMP_HEADER, sharedLine, "Shared")
        assertNotNull(shared)
        assertEquals(KmpHeaderResolver.TargetKind.OBJECT_SINGLETON, shared!!.kind)
        assertEquals("DemoFactory", shared.ownerKotlinName)

        val methodLine = indexOfLine(lines, "- (NSString *)makeTitle:")
        val method = KmpHeaderResolver.parseTargetAtLine(SAMPLE_KMP_HEADER, methodLine, "Shared")
        assertNotNull(method)
        assertEquals(KmpHeaderResolver.TargetKind.METHOD, method!!.kind)
        assertEquals("DemoFactory", method.ownerKotlinName)
        assertEquals("makeTitle", method.memberName)
        assertEquals(listOf("input", "count"), method.swiftLabels)

        val propLine = indexOfLine(lines, "@property (readonly) NSString *endpoint")
        val prop = KmpHeaderResolver.parseTargetAtLine(SAMPLE_KMP_HEADER, propLine, "Shared")
        assertNotNull(prop)
        assertEquals(KmpHeaderResolver.TargetKind.PROPERTY, prop!!.kind)
        assertEquals("endpoint", prop.memberName)

        val protoLine = indexOfLine(lines, "@protocol SharedWorker")
        val proto = KmpHeaderResolver.parseTargetAtLine(SAMPLE_KMP_HEADER, protoLine, "Shared")
        assertNotNull(proto)
        assertEquals(KmpHeaderResolver.TargetKind.PROTOCOL, proto!!.kind)
        assertEquals("Worker", proto.ownerKotlinName)

        // Parsing the preceding __attribute__((swift_name("HelloWorldKt"))) line resolves to the facade class.
        val facadeAttrLine = indexOfLine(lines, "__attribute__((swift_name(\"HelloWorldKt\")))")
        val facadeFromAttr = KmpHeaderResolver.parseTargetAtLine(SAMPLE_KMP_HEADER, facadeAttrLine, "Shared")
        assertNotNull(facadeFromAttr)
        assertEquals(KmpHeaderResolver.TargetKind.FILE_FACADE, facadeFromAttr!!.kind)
        assertEquals("HelloWorldKt", facadeFromAttr.ownerKotlinName)
    }

    @Test
    fun matchesSourceSymbolFiltersUnrelatedDriftedDeclarationsAndRecoversOnShift() {
        val swiftExpr = "HelloWorldKt.TextSimpleViewController()"
        val ownerCtx = SourceScanner.extractSwiftContextAt(swiftExpr, 0)
        val memberCtx = SourceScanner.extractSwiftContextAt(swiftExpr, swiftExpr.indexOf("TextSimpleViewController"))

        val headerLines = DRIFTED_HEADER.split("\n")
        val facadeTarget = KmpHeaderResolver.parseTargetAtLine(
            DRIFTED_HEADER,
            indexOfLine(headerLines, "@interface LauncherHelloWorldKt"),
            "Launcher"
        )!!
        val unrelatedScrollMethod = KmpHeaderResolver.parseTargetAtLine(
            DRIFTED_HEADER,
            indexOfLine(headerLines, "MppDemo_ScrollDraggingTest_7e259cc5ViewController"),
            "Launcher"
        )!!
        val unrelatedOpacityMethod = KmpHeaderResolver.parseTargetAtLine(
            DRIFTED_HEADER,
            indexOfLine(headerLines, "OpacityOverlaySample0ViewController"),
            "Launcher"
        )!!
        val unrelatedSpanMethod = KmpHeaderResolver.parseTargetAtLine(
            DRIFTED_HEADER,
            indexOfLine(headerLines, "TextParagraphWithSpanContentViewController"),
            "Launcher"
        )!!
        val expectedTextSimple = KmpHeaderResolver.parseTargetAtLine(
            DRIFTED_HEADER,
            indexOfLine(headerLines, "TextSimpleViewController"),
            "Launcher"
        )!!

        // Clicking TextSimpleViewController accepts ONLY TextSimpleViewController.
        assertTrue(KmpHeaderResolver.matchesSourceSymbol(expectedTextSimple, "TextSimpleViewController", memberCtx, "Launcher"))
        assertFalse(KmpHeaderResolver.matchesSourceSymbol(unrelatedOpacityMethod, "TextSimpleViewController", memberCtx, "Launcher"))
        assertFalse(KmpHeaderResolver.matchesSourceSymbol(unrelatedSpanMethod, "TextSimpleViewController", memberCtx, "Launcher"))

        // Clicking HelloWorldKt accepts ONLY the HelloWorldKt facade, never drifted methods.
        assertTrue(KmpHeaderResolver.matchesSourceSymbol(facadeTarget, "HelloWorldKt", ownerCtx, "Launcher"))
        assertFalse(KmpHeaderResolver.matchesSourceSymbol(unrelatedScrollMethod, "HelloWorldKt", ownerCtx, "Launcher"))
        assertFalse(KmpHeaderResolver.matchesSourceSymbol(expectedTextSimple, "HelloWorldKt", ownerCtx, "Launcher"))

        // Objective-C / non-Swift callers match both ObjC prefixed class name and ObjC selector head.
        val sampleLines = SAMPLE_KMP_HEADER.split("\n")
        val makeTitleTarget = KmpHeaderResolver.parseTargetAtLine(
            SAMPLE_KMP_HEADER,
            indexOfLine(sampleLines, "- (NSString *)makeTitle:"),
            "Shared"
        )!!
        assertTrue(KmpHeaderResolver.matchesSourceSymbol(facadeTarget, "LauncherHelloWorldKt", null, "Launcher"))
        assertTrue(KmpHeaderResolver.matchesSourceSymbol(makeTitleTarget, "makeTitle", null, "Shared"))
        assertFalse(KmpHeaderResolver.matchesSourceSymbol(makeTitleTarget, "otherMethod", null, "Shared"))

        // Stale-line scan recovery picks the exact shifted declaration closest to hint line.
        val recoveredMember = KmpHeaderResolver.findMatchingTargetsInHeader(
            headerText = DRIFTED_HEADER,
            sourceWord = "TextSimpleViewController",
            swiftContext = memberCtx,
            classPrefix = "Launcher",
            hintLines = listOf(indexOfLine(headerLines, "OpacityOverlaySample0ViewController"))
        )
        assertEquals(listOf(expectedTextSimple), recoveredMember)
    }

    private companion object {
        private val SAMPLE_KMP_HEADER = """
            #import <Foundation/Foundation.h>
            __attribute__((objc_subclassing_restricted))
            __attribute__((swift_name("KotlinBase")))
            @interface SharedBase : NSObject
            @end
            __attribute__((swift_name("KotlinNumber")))
            @interface SharedNumber : NSNumber
            @end
            __attribute__((objc_subclassing_restricted))
            __attribute__((swift_name("HelloWorldKt")))
            @interface SharedHelloWorldKt : SharedBase
            + (NSObject *)SimpleBoxViewController __attribute__((swift_name("SimpleBoxViewController()")));
            @end

            __attribute__((swift_name("DemoFactory")))
            @interface SharedDemoFactory : SharedBase
            + (instancetype)shared __attribute__((swift_name("shared")));
            - (NSString *)makeTitle:(NSString *)input
                count:(int32_t)count
                __attribute__((swift_name("makeTitle(input:count:)")));
            @property (readonly) NSString *endpoint __attribute__((swift_name("endpoint")));
            @end

            @protocol SharedWorker
            - (void)work;
            @end
        """.trimIndent() + "\n"

        private val DRIFTED_HEADER = """
            #import <Foundation/Foundation.h>
            __attribute__((swift_name("KotlinBase")))
            @interface LauncherBase : NSObject
            @end
            @interface LauncherScrollKt : LauncherBase
            + (id)MppDemo_ScrollDraggingTest_7e259cc5ViewController __attribute__((swift_name("MppDemo_ScrollDraggingTest_7e259cc5ViewController()")));
            + (id)MppDemo_Scrollable_text_fields_1c03a947ViewController __attribute__((swift_name("MppDemo_Scrollable_text_fields_1c03a947ViewController()")));
            @end
            __attribute__((swift_name("HelloWorldKt")))
            @interface LauncherHelloWorldKt : LauncherBase
            + (id)OpacityOverlaySample0ViewController __attribute__((swift_name("OpacityOverlaySample0ViewController()")));
            + (id)OpacityOverlaySample1ViewController __attribute__((swift_name("OpacityOverlaySample1ViewController()")));
            + (id)TextParagraphWithSpanContentViewController __attribute__((swift_name("TextParagraphWithSpanContentViewController()")));
            + (id)TextSimpleViewController __attribute__((swift_name("TextSimpleViewController()")));
            @end
        """.trimIndent() + "\n"

        private fun indexOfLine(lines: List<String>, needle: String): Int {
            val idx = lines.indexOfFirst { needle in it }
            if (idx >= 0) return idx
            throw AssertionError("Line not found: $needle")
        }
    }
}
