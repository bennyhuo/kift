package com.bennyhuo.kift.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceScannerTest {
    @Test
    fun skipsCommentsRawStringsAndParsesNestedInterpolations() {
        val swift = """
            /* /* nested */ @_cdecl("Ignored") func nope() {} */
            let raw = #"OtherStoreKt.refresh()"#
            let msg = "prefix \(OtherStore.shared.refresh(id: "nested")) suffix"
            WorkerFactoryKt
                .open(job: job)
            UserRepo.companion.create(name: "Ada")
            @available(*, unavailable)
            @cdecl("BridgeMake") public func `repeat`() {}
        """.trimIndent() + "\n"

        val exports = SourceScanner.extractSwiftExports(swift)
        assertEquals(listOf(SourceScanner.SymbolOffset("BridgeMake", swift.indexOf("repeat"))), exports)

        val calls = SourceScanner.extractSwiftBridgeCalls(swift)
        assertEquals(3, calls.size)

        assertEquals(SourceScanner.BridgeKind.SHARED_OBJECT, calls[0].kind)
        assertEquals("OtherStore", calls[0].owner)
        assertEquals("refresh", calls[0].member)
        assertEquals(listOf("id"), calls[0].labels)

        assertEquals(SourceScanner.BridgeKind.FILE_FACADE, calls[1].kind)
        assertEquals("WorkerFactoryKt", calls[1].owner)
        assertEquals("open", calls[1].member)
        assertEquals(listOf("job"), calls[1].labels)

        assertEquals(SourceScanner.BridgeKind.COMPANION, calls[2].kind)
        assertEquals("UserRepo", calls[2].owner)
        assertEquals("create", calls[2].member)
        assertEquals(listOf("name"), calls[2].labels)
    }

    @Test
    fun extractsCaretContextForBridgeOwnerAndMember() {
        val swift = "let x = SharedRepo.shared.fetch(id: 1)\n"
        val ownerOffset = swift.indexOf("SharedRepo") + 2
        val ownerCtx = SourceScanner.extractSwiftContextAt(swift, ownerOffset)
        assertNotNull(ownerCtx)
        assertEquals("SharedRepo", ownerCtx!!.identifier)
        assertEquals(ownerCtx.ownerOffset, ownerCtx.identifierOffset)
        assertEquals(SourceScanner.BridgeKind.SHARED_OBJECT, ownerCtx.bridgeKind)

        val memberOffset = swift.indexOf("fetch") + 1
        val memberCtx = SourceScanner.extractSwiftContextAt(swift, memberOffset)
        assertNotNull(memberCtx)
        assertEquals("fetch", memberCtx!!.identifier)
        assertEquals("SharedRepo", memberCtx.owner)
        assertEquals(listOf("id"), memberCtx.callLabels)
    }

    @Test
    fun extractsObjCProtocolsAndClassesWhileIgnoringForwardsAndCategories() {
        val objc = """
            @protocol ForwardA, ForwardB;
            @protocol SingleForward;
            NSString *s = @"@protocol InString";
            // @interface CommentedOut
            @protocol Factory <NSObject>
            @end
            @interface Child : NSObject <Factory>
            @end
            @interface Child (Extras) <Delegate>
            @end
            @implementation Child
            @end
        """.trimIndent() + "\n"
        val decls = SourceScanner.extractObjCDeclarations(objc)
        assertEquals(3, decls.size)
        assertEquals(SourceScanner.ObjCKind.PROTOCOL, decls[0].kind)
        assertEquals("Factory", decls[0].name)
        assertEquals(SourceScanner.ObjCKind.CLASS, decls[1].kind)
        assertEquals("Child", decls[1].name)
        assertEquals(SourceScanner.ObjCKind.IMPLEMENTATION, decls[2].kind)
        assertEquals("Child", decls[2].name)
    }

    @Test
    fun extractsSwiftObjCDeclarationsAndIgnoresClassMembers() {
        val swift = """
            @objc protocol PlainProto {
                func ping()
            }
            @objc(CustomProto) @MainActor public protocol SwiftProto: NSObjectProtocol {}
            @objc final class ExposedService: NSObject {}
            @objc(CustomObjCService) open class SwiftService: NSObject {
                @objc class func deviceID() -> String { "" }
                @objc var enabled: Bool { true }
            }
        """.trimIndent() + "\n"
        val decls = SourceScanner.extractSwiftObjCDeclarations(swift)
        assertEquals(6, decls.size)
        assertEquals(SourceScanner.ObjCKind.PROTOCOL, decls[0].kind)
        assertEquals("PlainProto", decls[0].name)
        assertEquals("CustomProto", decls[1].name)
        assertEquals("SwiftProto", decls[2].name)
        assertEquals(SourceScanner.ObjCKind.CLASS, decls[3].kind)
        assertEquals("ExposedService", decls[3].name)
        assertEquals("CustomObjCService", decls[4].name)
        assertEquals("SwiftService", decls[5].name)
    }

    @Test
    fun extractsCSymbolDeclarationsAndMemberOffsets() {
        val header = """
            #import <Foundation/Foundation.h>
            typedef NS_ENUM(NSInteger, MyBoundary) {
                MyBoundaryBegin = 0,
                MyBoundaryEnd = 1
            } NS_SWIFT_NAME(Boundary);
            typedef NSString *MyRecordName NS_SWIFT_NAME(RecordName);
            FOUNDATION_EXPORT MyRecordName const MyKeyName;
            struct MyStruct { int x; };
            API_AVAILABLE(ios(13.0)) @protocol MyService <NSObject>
            @property (nonatomic, readonly, getter=isEnabled) BOOL enabled;
            - (BOOL)isPerformancePipelineEnabled;
            - (void)withPipeline:(nullable NSString *)pipelineId
                          hostId:(nullable NSString *)hostId
                            body:(void (NS_NOESCAPE ^)(void))body;
            @end
        """.trimIndent() + "\n"
        val cSyms = SourceScanner.extractCSymbolDeclarations(header).map { it.name }
        assertTrue("MyBoundary" in cSyms)
        assertTrue("MyBoundaryBegin" in cSyms)
        assertTrue("MyBoundaryEnd" in cSyms)
        assertTrue("MyRecordName" in cSyms)
        assertTrue("MyKeyName" in cSyms)
        assertTrue("MyStruct" in cSyms)

        val protoOffset = SourceScanner.extractObjCDeclarations(header).first().offset
        val withPipelineOffset = SourceScanner.findMemberOffsetInTypeBlock(
            header,
            protoOffset,
            "withPipeline:hostId:body:",
            "withPipeline",
            false
        )
        assertEquals(header.indexOf("withPipeline:("), withPipelineOffset)

        val boolPropOffset = SourceScanner.findMemberOffsetInTypeBlock(
            header,
            protoOffset,
            null,
            "isPerformancePipelineEnabled",
            false
        )
        assertEquals(header.indexOf("isPerformancePipelineEnabled"), boolPropOffset)

        val getterPropOffset = SourceScanner.findMemberOffsetInTypeBlock(
            header,
            protoOffset,
            "isEnabled",
            "enabled",
            false
        )
        assertEquals(header.indexOf("enabled;"), getterPropOffset)

        val swift = """
            @objc protocol MySwiftService {
                var flag: Bool { get }
                func runTask(name: String)
            }
        """.trimIndent() + "\n"
        val swiftOffset = SourceScanner.extractSwiftObjCDeclarations(swift).first().offset
        assertEquals(
            swift.indexOf("runTask"),
            SourceScanner.findMemberOffsetInTypeBlock(swift, swiftOffset, "runTaskWithName:", "runTask", true)
        )
        assertEquals(
            swift.indexOf("flag"),
            SourceScanner.findMemberOffsetInTypeBlock(swift, swiftOffset, null, "flag", true)
        )
    }

    @Test
    fun findsEnclosingSwiftComputedPropertyFunctionAndObjCMethod() {
        val swift = """
            struct RenderMetricsTestListView: View {
                private var demoEntries: [DemoEntry] {
                    var entries: [DemoEntry] = []
                    entries.append(contentsOf: [
                        DemoEntry(
                            id: "compose_simple_text",
                            makeViewController: { HelloWorldKt.TextSimpleViewController() }
                        )
                    ])
                    return entries
                }
            }

            final class DemoTests {
                func testSimpleBoxViewController() {
                    if true {
                        let vc = HelloWorldKt.SimpleBoxViewController()
                    }
                }
            }

            func topLevelCaller() {
                HelloWorldKt.SimpleBoxViewController()
            }
        """.trimIndent() + "\n"

        val propCall = SourceScanner.findEnclosingAppleCallable(
            swift,
            swift.indexOf("TextSimpleViewController"),
            isSwift = true
        )
        assertNotNull(propCall)
        assertEquals("RenderMetricsTestListView.demoEntries", propCall!!.displayName)
        assertEquals("demoEntries", propCall.shortName)
        assertEquals(swift.indexOf("demoEntries: [DemoEntry]"), propCall.declOffset)

        val methodCall = SourceScanner.findEnclosingAppleCallable(
            swift,
            swift.lastIndexOf("SimpleBoxViewController", swift.indexOf("topLevelCaller")),
            isSwift = true
        )
        assertNotNull(methodCall)
        assertEquals("DemoTests.testSimpleBoxViewController()", methodCall!!.displayName)
        assertEquals("testSimpleBoxViewController", methodCall.shortName)
        assertEquals(swift.indexOf("testSimpleBoxViewController()"), methodCall.declOffset)

        val topCall = SourceScanner.findEnclosingAppleCallable(
            swift,
            swift.lastIndexOf("SimpleBoxViewController"),
            isSwift = true
        )
        assertNotNull(topCall)
        assertEquals("topLevelCaller()", topCall!!.displayName)
        assertEquals("topLevelCaller", topCall.shortName)

        val objc = """
            @implementation DemoRunner
            - (void)launchDemo:(NSString *)name withCount:(NSInteger)count {
                if (count > 0) {
                    [LauncherHelloWorldKt TextSimpleViewController];
                }
            }
            @end
        """.trimIndent() + "\n"
        val objcCall = SourceScanner.findEnclosingAppleCallable(
            objc,
            objc.indexOf("TextSimpleViewController"),
            isSwift = false
        )
        assertNotNull(objcCall)
        assertEquals("-[DemoRunner launchDemo:withCount:]", objcCall!!.displayName)
        assertEquals("launchDemo:withCount:", objcCall.shortName)
        assertEquals(objc.indexOf("launchDemo:"), objcCall.declOffset)
    }

    @Test
    fun extractsObjCHeaderDeclarationsAtCaretForReverseNavigation() {
        val header = """
            #import <Foundation/Foundation.h>
            @protocol ForwardOnly;
            typedef NS_ENUM(NSInteger, DemoPhase) {
                DemoPhaseBegan = 0
            };
            typedef struct { int x; } DemoMatrix;
            static inline DemoMatrix DemoMatrixMake(int x) { DemoMatrix m = { x }; return m; }
            static const DemoMatrix DemoMatrixIdentity = { 0 };
            API_AVAILABLE(ios(13.0)) @protocol DemoView <NSObject>
            @property (nonatomic, readwrite, copy, nullable) NSString *hostId;
            @property (nonatomic, readonly, getter=isEnabled) BOOL enabled;
            @property (nonatomic, readwrite, copy) void (^_Nullable onAttached)(void) NS_SWIFT_NAME(onAttached);
            - (void)onTouchesEventWithID:(NSInteger)identity
                                       x:(double)x
                                   phase:(DemoPhase)phase NS_SWIFT_NAME(onTouchesEvent(_:x:phase:));
            - (void)needRedraw;
            + (instancetype)sharedInstance;
            @end
            @interface DemoHost : NSObject
            @end
            @interface DemoHost (Extra)
            @property (nonatomic, readonly) NSInteger extraCount;
            - (void)resetExtra;
            @end
        """.trimIndent() + "\n"

        // Forward declaration ignored.
        assertNull(SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("ForwardOnly")))

        // Enum, enum constant, typedef struct, static inline function, static const.
        assertEquals(
            SourceScanner.ObjCHeaderDeclKind.C_SYMBOL,
            SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("DemoPhase"))?.kind
        )
        assertEquals(
            "DemoPhaseBegan",
            SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("DemoPhaseBegan"))?.name
        )
        assertEquals(
            "DemoMatrix",
            SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("DemoMatrix;"))?.name
        )
        assertEquals(
            "DemoMatrixMake",
            SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("DemoMatrixMake"))?.name
        )
        assertEquals(
            "DemoMatrixIdentity",
            SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("DemoMatrixIdentity"))?.name
        )

        // Protocol and class declarations.
        val protoDecl = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("DemoView"))
        assertEquals(SourceScanner.ObjCHeaderDeclKind.OBJC_PROTOCOL, protoDecl?.kind)
        assertEquals("DemoView", protoDecl?.name)

        val classDecl = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("DemoHost :"))
        assertEquals(SourceScanner.ObjCHeaderDeclKind.OBJC_CLASS, classDecl?.kind)
        assertEquals("DemoHost", classDecl?.name)

        // Regular property: property name matches, type reference returns null.
        val hostId = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("hostId"))
        assertEquals(SourceScanner.ObjCHeaderDeclKind.OBJC_PROPERTY, hostId?.kind)
        assertEquals("hostId", hostId?.name)
        assertEquals("DemoView", hostId?.ownerName)
        assertEquals("hostId", hostId?.objcSelector)
        assertEquals("setHostId:", hostId?.setterSelector)
        assertNull(SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("NSString *hostId")))

        // Readonly property with custom getter.
        val enabled = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("enabled;"))
        assertEquals("isEnabled", enabled?.objcSelector)
        assertNull(enabled?.setterSelector)

        // Block-typed property with trailing NS_SWIFT_NAME.
        val onAttached = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("onAttached)"))
        assertEquals(SourceScanner.ObjCHeaderDeclKind.OBJC_PROPERTY, onAttached?.kind)
        assertEquals("onAttached", onAttached?.name)

        // Multi-part method: selector labels match; param type and param name return null.
        val multi = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("onTouchesEventWithID"))
        assertEquals(SourceScanner.ObjCHeaderDeclKind.OBJC_METHOD, multi?.kind)
        assertEquals("onTouchesEventWithID:x:phase:", multi?.objcSelector)
        assertEquals(false, multi?.isClassMethod)
        val multiSecond = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("phase:(DemoPhase)"))
        assertEquals("onTouchesEventWithID:x:phase:", multiSecond?.objcSelector)
        assertNull(SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("identity")))
        assertNull(SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("DemoPhase)phase")))

        // Unary instance & class methods.
        val unary = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("needRedraw"))
        assertEquals("needRedraw", unary?.objcSelector)
        assertEquals(false, unary?.isClassMethod)
        val classMethod = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("sharedInstance"))
        assertEquals("sharedInstance", classMethod?.objcSelector)
        assertEquals(true, classMethod?.isClassMethod)

        // Category members keep category flag and owner name.
        val catProp = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("extraCount"))
        assertEquals(true, catProp?.isCategoryOwner)
        assertEquals("DemoHost", catProp?.ownerName)
        val catMethod = SourceScanner.extractObjCHeaderDeclarationAt(header, header.indexOf("resetExtra"))
        assertEquals(true, catMethod?.isCategoryOwner)
        assertEquals("resetExtra", catMethod?.objcSelector)
    }
}
