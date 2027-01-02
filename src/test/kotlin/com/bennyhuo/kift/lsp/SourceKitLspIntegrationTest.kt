package com.bennyhuo.kift.lsp

import com.bennyhuo.kift.bridge.KmpHeaderResolver
import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * End-to-end integration test verifying that generated `compile_commands.json`
 * drives a live `xcrun sourcekit-lsp` process for both Swift and Objective-C.
 */
class SourceKitLspIntegrationTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun sourcekitLspResolvesSwiftAndObjCSymbolsViaGeneratedCompileDb() {
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        val macSdk = CompileCommandsGenerator.findSdkPath("macosx")
        Assume.assumeNotNull("Xcode sourcekit-lsp is required", lspPath)
        Assume.assumeNotNull("macOS SDK is required", macSdk)

        val root = temp.root.toPath().toRealPath()
        val iosDir = Files.createDirectories(root.resolve("iosApp"))
        val kmpBase = Files.createDirectories(root.resolve("kmpProject"))

        val swiftA = Files.writeString(
            iosDir.resolve("Greeter.swift"),
            """
            public struct Greeter {
                public init() {}
                public func hello() -> Int { return 42 }
            }
            """.trimIndent() + "\n"
        )
        val swiftB = Files.writeString(
            iosDir.resolve("Caller.swift"),
            """
            func callIt() -> Int {
                let g = Greeter()
                return g.hello()
            }
            """.trimIndent() + "\n"
        )
        val objcH = Files.writeString(
            iosDir.resolve("ObjCThing.h"),
            """
            #import <Foundation/Foundation.h>
            @interface ObjCThing : NSObject
            - (int)ping;
            @end
            """.trimIndent() + "\n"
        )
        val objcM = Files.writeString(
            iosDir.resolve("ObjCThing.m"),
            """
            #import "ObjCThing.h"
            @implementation ObjCThing
            - (int)ping { return 7; }
            - (int)callPing { return [self ping]; }
            @end
            """.trimIndent() + "\n"
        )

        val target = AppleWorkspaceModel.TargetInfo(
            "T1", "IosApp", "IosApp", iosDir, "macosx", "14.0",
            listOf(swiftA, swiftB), listOf(objcH, objcM),
            listOf(iosDir), emptyList(), null, emptySet()
        )
        val project = AppleWorkspaceModel.ProjectInfo(
            "IosApp", iosDir.resolve("IosApp.xcodeproj"), iosDir,
            listOf(target), emptySet(), emptySet(), null, null, emptyList()
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            iosDir.resolve("IosApp.xcodeproj"), iosDir, "IosApp",
            AppleWorkspaceModel.Kind.XCODEPROJ, listOf(project),
            setOf(iosDir), emptySet(), emptySet(), emptyList()
        )

        val prep = CompileCommandsGenerator.prepare(kmpBase, snapshot)
        assertEquals(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, prep.mode)
        assertTrue(prep.commandCount >= 3)

        val process = ProcessBuilder(
            buildLspCommand(
                lspPath!!,
                "--default-workspace-type", "compilationDatabase",
                "--compilation-db-search-path", prep.relativeSearchPath!!
            )
        ).directory(iosDir.toFile()).start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${iosDir.toUri()}","capabilities":{}}}"""
                    )
                    val initResp = readResponse(stdin, stdout, 1)
                    assertTrue("initialize succeeded", initResp.has("result"))

                    send(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    didOpen(stdin, swiftA, "swift")
                    didOpen(stdin, swiftB, "swift")
                    didOpen(stdin, objcH, "objective-c")
                    didOpen(stdin, objcM, "objective-c")

                    // 1. Swift cross-file goto definition: `g.hello()` in Caller.swift -> Greeter.swift
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"${swiftB.toUri()}"},"position":{"line":2,"character":14}}}"""
                    )
                    val swiftDef = readResponse(stdin, stdout, 2)
                    val swiftTargetUri = swiftDef.getAsJsonArray("result").get(0).asJsonObject.get("uri").asString
                    assertTrue(
                        "Swift definition points to Greeter.swift: $swiftTargetUri",
                        swiftTargetUri.endsWith("/Greeter.swift")
                    )

                    // 2. Objective-C document symbols & goto definition
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":3,"method":"textDocument/documentSymbol","params":{"textDocument":{"uri":"${objcM.toUri()}"}}}"""
                    )
                    val objcSyms = readResponse(stdin, stdout, 3)
                    assertTrue("ObjC symbols include ObjCThing", "ObjCThing" in objcSyms.get("result").toString())

                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":4,"method":"textDocument/definition","params":{"textDocument":{"uri":"${objcM.toUri()}"},"position":{"line":3,"character":32}}}"""
                    )
                    val objcDef = readResponse(stdin, stdout, 4)
                    val firstLoc = objcDef.getAsJsonArray("result").get(0).asJsonObject
                    assertEquals(2, firstLoc.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt)

                    send(stdin, """{"jsonrpc":"2.0","id":5,"method":"shutdown","params":null}""")
                    readResponse(stdin, stdout, 5)
                    send(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun sourcekitLspResolvesIosSystemTypesInSwiftPmPackage() {
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        val iosSdk = CompileCommandsGenerator.findSdkPath("iphonesimulator")
        Assume.assumeNotNull("Xcode sourcekit-lsp is required", lspPath)
        Assume.assumeNotNull("iOS Simulator SDK is required", iosSdk)

        val root = temp.root.toPath().toRealPath()
        val pkgDir = Files.createDirectories(root.resolve("IosPkg"))
        Files.writeString(
            pkgDir.resolve("Package.swift"),
            """
            // swift-tools-version: 5.9
            import PackageDescription
            let package = Package(
                name: "IosPkg",
                platforms: [.iOS(.v15)],
                targets: [.target(name: "IosPkg")]
            )
            """.trimIndent() + "\n"
        )
        val srcDir = Files.createDirectories(pkgDir.resolve("Sources/IosPkg"))
        val swiftFile = Files.writeString(
            srcDir.resolve("MyViewController.swift"),
            """
            import UIKit
            public class MyViewController: UIViewController {
                let label: String = "ok"
            }
            """.trimIndent() + "\n"
        )

        val snapshot = AppleWorkspaceModel.read(pkgDir.resolve("Package.swift"))
        assertEquals("iphonesimulator", snapshot.preferredSdkPlatform())
        val arch = if (System.getProperty("os.arch", "").contains("aarch64")) "arm64" else "x86_64"
        val triple = CompileCommandsGenerator.targetTriple(
            arch,
            "iphonesimulator",
            snapshot.preferredDeploymentTarget("iphonesimulator")
        )

        val process = ProcessBuilder(
            buildLspCommand(
                lspPath!!,
                "-Xswiftc", "-sdk", "-Xswiftc", iosSdk!!,
                "-Xswiftc", "-target", "-Xswiftc", triple,
                "-Xcc", "-isysroot", "-Xcc", iosSdk,
                "-Xcc", "-target", "-Xcc", triple
            )
        ).directory(pkgDir.toFile()).start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${pkgDir.toUri()}","capabilities":{}}}"""
                    )
                    readResponse(stdin, stdout, 1)
                    send(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    didOpen(stdin, swiftFile, "swift")

                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"${swiftFile.toUri()}"},"position":{"line":1,"character":33}}}"""
                    )
                    val vcDef = readResponse(stdin, stdout, 2)
                    val vcUri = vcDef.getAsJsonArray("result").get(0).asJsonObject.get("uri").asString
                    assertTrue(
                        "Expected UIViewController swiftinterface, got: $vcUri",
                        "UIViewController" in vcUri
                    )

                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":3,"method":"textDocument/definition","params":{"textDocument":{"uri":"${swiftFile.toUri()}"},"position":{"line":2,"character":16}}}"""
                    )
                    val strDef = readResponse(stdin, stdout, 3)
                    val strUri = strDef.getAsJsonArray("result").get(0).asJsonObject.get("uri").asString
                    assertTrue(
                        "Expected Swift.String swiftinterface, got: $strUri",
                        "Swift.String" in strUri
                    )

                    send(stdin, """{"jsonrpc":"2.0","id":4,"method":"shutdown","params":null}""")
                    readResponse(stdin, stdout, 4)
                    send(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun sourcekitLspResolvesKmpFrameworkHeaderAndNeverHijacksSwiftString() {
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        val iosSdk = CompileCommandsGenerator.findSdkPath("iphonesimulator")
        val swiftc = CompileCommandsGenerator.findTool("swiftc")
        val clang = CompileCommandsGenerator.findTool("clang")
        Assume.assumeNotNull("Xcode sourcekit-lsp is required", lspPath)
        Assume.assumeNotNull("iOS Simulator SDK is required", iosSdk)
        Assume.assumeNotNull("swiftc is required", swiftc)
        Assume.assumeNotNull("clang is required", clang)

        val root = temp.root.toPath().toRealPath()
        val fwDir = Files.createDirectories(root.resolve("Frameworks"))
        val sharedHeaders = Files.createDirectories(fwDir.resolve("Shared.framework/Headers"))
        val sharedModules = Files.createDirectories(fwDir.resolve("Shared.framework/Modules"))
        val sharedHeader = Files.writeString(
            sharedHeaders.resolve("Shared.h"),
            """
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
            - (NSString *)makeTitle:(NSString *)input __attribute__((swift_name("makeTitle(input:)")));
            @end
            """.trimIndent() + "\n"
        )
        Files.writeString(
            sharedModules.resolve("module.modulemap"),
            """
            framework module Shared {
                umbrella header "Shared.h"
                export *
                module * { export * }
            }
            """.trimIndent() + "\n"
        )

        val swiftFile = Files.writeString(
            root.resolve("Demo.swift"),
            """
            import Foundation
            import Shared
            func run() {
                let vc = HelloWorldKt.SimpleBoxViewController()
                let t = DemoFactory.shared.makeTitle(input: "hi")
                let s: String = t
                _ = (vc, s)
            }
            """.trimIndent() + "\n"
        )
        val objcFile = Files.writeString(
            root.resolve("Demo.m"),
            """
            #import <Shared/Shared.h>
            void runObjC(void) {
                id vc = [SharedHelloWorldKt SimpleBoxViewController];
                (void)vc;
            }
            """.trimIndent() + "\n"
        )

        val arch = if (System.getProperty("os.arch", "").contains("aarch64")) "arm64" else "x86_64"
        val triple = CompileCommandsGenerator.targetTriple(arch, "iphonesimulator", "16.0")
        val cdb = GsonBuilder().setPrettyPrinting().create().toJson(
            listOf(
                CompileCommandsGenerator.CompileCommand(
                    root.toString(),
                    swiftFile.toString(),
                    listOf(swiftc!!, "-module-name", "Demo", "-sdk", iosSdk!!, "-target", triple, "-F", fwDir.toString(), swiftFile.toString())
                ),
                CompileCommandsGenerator.CompileCommand(
                    root.toString(),
                    objcFile.toString(),
                    listOf(clang!!, "-x", "objective-c", "-isysroot", iosSdk, "-target", triple, "-fobjc-arc", "-fmodules", "-F", fwDir.toString(), "-c", objcFile.toString())
                )
            )
        )
        Files.writeString(root.resolve("compile_commands.json"), cdb)

        val process = ProcessBuilder(buildLspCommand(lspPath!!))
            .directory(root.toFile())
            .start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${root.toUri()}","capabilities":{}}}"""
                    )
                    readResponse(stdin, stdout, 1)
                    send(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    didOpen(stdin, swiftFile, "swift")
                    didOpen(stdin, objcFile, "objective-c")

                    // 1. Swift call to HelloWorldKt.SimpleBoxViewController() -> Shared.h -> HelloWorldKt.SimpleBoxViewController
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"${swiftFile.toUri()}"},"position":{"line":3,"character":30}}}"""
                    )
                    val vcLoc = readResponse(stdin, stdout, 2).getAsJsonArray("result").get(0).asJsonObject
                    val vcPath = Path.of(URI.create(vcLoc.get("uri").asString))
                    val vcLine = vcLoc.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt
                    val info = KmpHeaderResolver.inspectHeader(vcPath)
                    assertTrue(info.isKmpHeader)
                    assertEquals("Shared", info.classPrefix)
                    val vcTarget = KmpHeaderResolver.parseTargetAtLine(Files.readString(sharedHeader), vcLine, info.classPrefix)
                    assertNotNull(vcTarget)
                    assertEquals("HelloWorldKt", vcTarget!!.ownerKotlinName)
                    assertEquals("SimpleBoxViewController", vcTarget.memberName)

                    // 2. Swift instance method makeTitle(input:) -> Shared.h -> DemoFactory.makeTitle
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":3,"method":"textDocument/definition","params":{"textDocument":{"uri":"${swiftFile.toUri()}"},"position":{"line":4,"character":34}}}"""
                    )
                    val titleLoc = readResponse(stdin, stdout, 3).getAsJsonArray("result").get(0).asJsonObject
                    val titleLine = titleLoc.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt
                    val titleTarget = KmpHeaderResolver.parseTargetAtLine(Files.readString(sharedHeader), titleLine, info.classPrefix)
                    assertNotNull(titleTarget)
                    assertEquals("DemoFactory", titleTarget!!.ownerKotlinName)
                    assertEquals("makeTitle", titleTarget.memberName)
                    assertEquals(listOf("input"), titleTarget.swiftLabels)

                    // 3. Swift `String` -> Swift.String.swiftinterface -> NOT a KMP header (never hijacked)
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":4,"method":"textDocument/definition","params":{"textDocument":{"uri":"${swiftFile.toUri()}"},"position":{"line":5,"character":13}}}"""
                    )
                    val strLoc = readResponse(stdin, stdout, 4).getAsJsonArray("result").get(0).asJsonObject
                    val strPath = Path.of(URI.create(strLoc.get("uri").asString))
                    assertFalse("Swift.String must not be treated as a KMP header", KmpHeaderResolver.inspectHeader(strPath).isKmpHeader)
                    assertTrue("Swift.String" in strPath.toString())

                    // 4. ObjC `[SharedHelloWorldKt SimpleBoxViewController]` -> Shared.h -> HelloWorldKt.SimpleBoxViewController
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":5,"method":"textDocument/definition","params":{"textDocument":{"uri":"${objcFile.toUri()}"},"position":{"line":2,"character":36}}}"""
                    )
                    val objcLoc = readResponse(stdin, stdout, 5).getAsJsonArray("result").get(0).asJsonObject
                    val objcTargetPath = Path.of(URI.create(objcLoc.get("uri").asString))
                    val objcLine = objcLoc.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt
                    assertTrue(KmpHeaderResolver.inspectHeader(objcTargetPath).isKmpHeader)
                    val objcTarget = KmpHeaderResolver.parseTargetAtLine(Files.readString(sharedHeader), objcLine, info.classPrefix)
                    assertNotNull(objcTarget)
                    assertEquals("HelloWorldKt", objcTarget!!.ownerKotlinName)
                    assertEquals("SimpleBoxViewController", objcTarget.memberName)

                    send(stdin, """{"jsonrpc":"2.0","id":6,"method":"shutdown","params":null}""")
                    readResponse(stdin, stdout, 6)
                    send(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun sourcekitLspResolvesDerivedDataFrameworkModuleAndStdlibSwiftInterface() {
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        val iosSdk = CompileCommandsGenerator.findSdkPath("iphonesimulator")
        val swiftc = CompileCommandsGenerator.findTool("swiftc")
        Assume.assumeNotNull("Xcode sourcekit-lsp is required", lspPath)
        Assume.assumeNotNull("iOS Simulator SDK is required", iosSdk)
        Assume.assumeNotNull("swiftc is required", swiftc)

        val root = temp.root.toPath().toRealPath()
        val exampleDir = Files.createDirectories(root.resolve("Example"))
        val workspace = Files.createDirectories(exampleDir.resolve("DemoApp.xcworkspace"))
        val projBundle = Files.createDirectories(exampleDir.resolve("DemoApp.xcodeproj"))
        val podSrc = Files.createDirectories(root.resolve("Sources/MyUI"))
        val viewSwift = Files.writeString(
            podSrc.resolve("MyView.swift"),
            """
            public protocol MyView {}
            public struct MyScrollView<Content: MyView>: MyView {
                public init(_ content: () -> Content) {}
            }
            """.trimIndent() + "\n"
        )
        val appSwift = Files.writeString(
            exampleDir.resolve("ContentView.swift"),
            """
            import MyUI
            struct ContentView: MyView {
                var body: some MyView {
                    MyScrollView { self }
                }
                var flag: Bool = true
            }
            """.trimIndent() + "\n"
        )

        val derivedRoot = Files.createDirectories(root.resolve("DerivedData"))
        val derivedApp = Files.createDirectories(derivedRoot.resolve("DemoApp-test"))
        val prodDir = Files.createDirectories(derivedApp.resolve("Build/Products/Debug-iphonesimulator"))
        val podFwModules = Files.createDirectories(prodDir.resolve("MyUI/MyUI.framework/Modules/MyUI.swiftmodule"))
        Files.writeString(derivedApp.resolve("info.plist"), "{ WorkspacePath = \"$workspace\"; }")

        val arch = if (System.getProperty("os.arch", "").contains("aarch64")) "arm64" else "x86_64"
        val triple = CompileCommandsGenerator.targetTriple(arch, "iphonesimulator", "16.0")
        val moduleTriple = "$arch-apple-ios-simulator"
        val buildPod = ProcessBuilder(
            swiftc!!, "-emit-module", "-module-name", "MyUI",
            "-sdk", iosSdk!!, "-target", triple,
            "-emit-module-path", podFwModules.resolve("$moduleTriple.swiftmodule").toString(),
            viewSwift.toString()
        ).redirectErrorStream(true).start()
        val buildOut = String(buildPod.inputStream.readAllBytes(), StandardCharsets.UTF_8)
        assertEquals("swiftc build MyUI.swiftmodule failed: $buildOut", 0, buildPod.waitFor())

        Files.writeString(
            projBundle.resolve("project.pbxproj"),
            """
            {
              rootObject = ROOT;
              objects = {
                ROOT = { isa = PBXProject; mainGroup = MAIN; targets = (APP); buildConfigurationList = PC; };
                PC = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (PD); };
                PD = { isa = XCBuildConfiguration; name = Debug; buildSettings = { IPHONEOS_DEPLOYMENT_TARGET = 16.0; }; };
                MAIN = { isa = PBXGroup; sourceTree = "<group>"; children = (F1); };
                F1 = { isa = PBXFileReference; sourceTree = "<group>"; path = "ContentView.swift"; };
                APP = { isa = PBXNativeTarget; name = "DemoApp"; productType = "com.apple.product-type.application"; buildPhases = (PH); buildConfigurationList = AC; };
                AC = { isa = XCConfigurationList; defaultConfigurationName = Debug; buildConfigurations = (AD); };
                AD = { isa = XCBuildConfiguration; name = Debug; buildSettings = { PRODUCT_NAME = "$(TARGET_NAME)"; SDKROOT = iphoneos; }; };
                PH = { isa = PBXSourcesBuildPhase; files = (BF); };
                BF = { isa = PBXBuildFile; fileRef = F1; };
              };
            }
            """.trimIndent() + "\n"
        )
        Files.writeString(
            workspace.resolve("contents.xcworkspacedata"),
            """
            <Workspace version="1.0">
              <FileRef location="group:DemoApp.xcodeproj"/>
            </Workspace>
            """.trimIndent() + "\n"
        )

        val kmpBase = Files.createDirectories(root.resolve("KmpBase"))
        val snapshot = AppleWorkspaceModel.read(workspace, kmpBase, derivedRoot)
        val prep = CompileCommandsGenerator.prepare(kmpBase, snapshot)
        assertEquals(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, prep.mode)

        val process = ProcessBuilder(
            buildLspCommand(
                lspPath!!,
                "--default-workspace-type", "compilationDatabase",
                "--compilation-db-search-path", prep.relativeSearchPath!!
            )
        ).directory(exampleDir.toFile()).start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${exampleDir.toUri()}","capabilities":{}}}"""
                    )
                    readResponse(stdin, stdout, 1)
                    send(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    didOpen(stdin, appSwift, "swift")

                    // 1. Cross-module `MyView` -> MyView.swift line 0
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"${appSwift.toUri()}"},"position":{"line":2,"character":20}}}"""
                    )
                    val viewLoc = readResponse(stdin, stdout, 2).getAsJsonArray("result").get(0).asJsonObject
                    val viewTarget = Path.of(URI.create(viewLoc.get("uri").asString))
                    assertEquals(viewSwift, viewTarget)
                    assertEquals(0, viewLoc.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt)

                    // 2. Stdlib `Bool` -> Swift.Bool.swiftinterface at non-zero declaration line
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":3,"method":"textDocument/definition","params":{"textDocument":{"uri":"${appSwift.toUri()}"},"position":{"line":5,"character":15}}}"""
                    )
                    val boolLoc = readResponse(stdin, stdout, 3).getAsJsonArray("result").get(0).asJsonObject
                    val boolPath = Path.of(URI.create(boolLoc.get("uri").asString))
                    val boolLine = boolLoc.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt
                    val fileName = boolPath.fileName.toString()
                    assertTrue(AppleWorkspaceModel.isSwiftInterfaceExtension(fileName.substring(fileName.lastIndexOf('.') + 1)))
                    assertTrue("Expected non-zero declaration line for Bool, got $boolLine", boolLine > 0)
                    val boolDecl = Files.readAllLines(boolPath)[boolLine]
                    assertTrue("Expected Bool declaration at line $boolLine, got: $boolDecl", "struct Bool" in boolDecl)

                    send(stdin, """{"jsonrpc":"2.0","id":4,"method":"shutdown","params":null}""")
                    readResponse(stdin, stdout, 4)
                    send(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun sourcekitLspResolvesImplementationsAndSubtypesForSwiftAndObjC() {
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        val macSdk = CompileCommandsGenerator.findSdkPath("macosx")
        val swiftc = CompileCommandsGenerator.findTool("swiftc")
        val clang = CompileCommandsGenerator.findTool("clang")
        Assume.assumeNotNull("Xcode sourcekit-lsp is required", lspPath)
        Assume.assumeNotNull("macOS SDK is required", macSdk)
        Assume.assumeNotNull("swiftc is required", swiftc)
        Assume.assumeNotNull("clang is required", clang)

        val root = temp.root.toPath().toRealPath()
        val indexStore = Files.createDirectories(root.resolve("index-store"))
        val swiftFile = Files.writeString(
            root.resolve("Hierarchy.swift"),
            """
            protocol Greeter {
                func greet() -> String
            }
            class BaseGreeter: Greeter {
                func greet() -> String { return "hi" }
            }
            class SubGreeter: BaseGreeter {
                override func greet() -> String { return "hello" }
            }
            """.trimIndent() + "\n"
        )
        val objcH = Files.writeString(
            root.resolve("ObjcHierarchy.h"),
            """
            @protocol MyProto
            - (void)doWork;
            @end
            @interface MyBase <MyProto>
            @end
            @interface MySub : MyBase
            @end
            """.trimIndent() + "\n"
        )
        val objcM = Files.writeString(
            root.resolve("ObjcHierarchy.m"),
            """
            #import "ObjcHierarchy.h"
            @implementation MyBase
            - (void)doWork {}
            @end
            @implementation MySub
            @end
            """.trimIndent() + "\n"
        )

        assertEquals(
            0,
            ProcessBuilder(swiftc!!, "-sdk", macSdk!!, "-index-store-path", indexStore.toString(), "-typecheck", swiftFile.toString())
                .redirectErrorStream(true).start().waitFor()
        )
        assertEquals(
            0,
            ProcessBuilder(clang!!, "-x", "objective-c", "-isysroot", macSdk, "-index-store-path", indexStore.toString(), "-fsyntax-only", objcM.toString())
                .redirectErrorStream(true).start().waitFor()
        )

        val cdb = GsonBuilder().setPrettyPrinting().create().toJson(
            listOf(
                CompileCommandsGenerator.CompileCommand(
                    root.toString(),
                    swiftFile.toString(),
                    listOf(swiftc, "-sdk", macSdk, "-index-store-path", indexStore.toString(), swiftFile.toString())
                ),
                CompileCommandsGenerator.CompileCommand(
                    root.toString(),
                    objcM.toString(),
                    listOf(clang, "-x", "objective-c", "-isysroot", macSdk, "-index-store-path", indexStore.toString(), "-c", objcM.toString())
                )
            )
        )
        Files.writeString(root.resolve("compile_commands.json"), cdb)

        val process = ProcessBuilder(buildLspCommand(lspPath!!))
            .directory(root.toFile())
            .start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${root.toUri()}","capabilities":{"textDocument":{"implementation":{"linkSupport":true},"typeHierarchy":{"dynamicRegistration":false}}}}}"""
                    )
                    readResponse(stdin, stdout, 1)
                    send(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    didOpen(stdin, swiftFile, "swift")
                    didOpen(stdin, objcH, "objective-c")

                    // 1. Swift protocol `Greeter` -> implementation `BaseGreeter` (line 3)
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/implementation","params":{"textDocument":{"uri":"${swiftFile.toUri()}"},"position":{"line":0,"character":10}}}"""
                    )
                    val swiftProtoImpl = readResponse(stdin, stdout, 2)
                    assertEquals(
                        3,
                        swiftProtoImpl.getAsJsonArray("result").get(0).asJsonObject
                            .getAsJsonObject("range").getAsJsonObject("start").get("line").asInt
                    )

                    // 2. Swift class `BaseGreeter` -> implementation `SubGreeter` (line 6)
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":3,"method":"textDocument/implementation","params":{"textDocument":{"uri":"${swiftFile.toUri()}"},"position":{"line":3,"character":8}}}"""
                    )
                    val swiftClassImpl = readResponse(stdin, stdout, 3)
                    assertEquals(
                        6,
                        swiftClassImpl.getAsJsonArray("result").get(0).asJsonObject
                            .getAsJsonObject("range").getAsJsonObject("start").get("line").asInt
                    )

                    // 3. ObjC protocol `MyProto` -> implementation `MyBase` in ObjcHierarchy.h (line 3)
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":4,"method":"textDocument/implementation","params":{"textDocument":{"uri":"${objcH.toUri()}"},"position":{"line":0,"character":12}}}"""
                    )
                    val objcProtoImpl = readResponse(stdin, stdout, 4)
                    val firstObjcImpl = objcProtoImpl.getAsJsonArray("result").get(0).asJsonObject
                    assertTrue(firstObjcImpl.get("uri").asString.endsWith("/ObjcHierarchy.h"))
                    assertEquals(3, firstObjcImpl.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt)

                    // 4. ObjC class `MyBase` -> typeHierarchy/subtypes returns `MySub` in ObjcHierarchy.m (line 4)
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":5,"method":"textDocument/prepareTypeHierarchy","params":{"textDocument":{"uri":"${objcH.toUri()}"},"position":{"line":3,"character":12}}}"""
                    )
                    val objcPrep = readResponse(stdin, stdout, 5)
                    val baseItem = objcPrep.getAsJsonArray("result").get(0).asJsonObject
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":6,"method":"typeHierarchy/subtypes","params":{"item":$baseItem}}"""
                    )
                    val objcSubtypes = readResponse(stdin, stdout, 6)
                    val subItem = objcSubtypes.getAsJsonArray("result").get(0).asJsonObject
                    assertEquals("MySub", subItem.get("name").asString)
                    assertEquals(4, subItem.getAsJsonObject("selectionRange").getAsJsonObject("start").get("line").asInt)

                    send(stdin, """{"jsonrpc":"2.0","id":7,"method":"shutdown","params":null}""")
                    readResponse(stdin, stdout, 7)
                    send(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun sourcekitLspResolvesUnderlyingObjCModuleInMixedFramework() {
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        val iosSdk = CompileCommandsGenerator.findSdkPath("iphonesimulator")
        Assume.assumeNotNull("Xcode sourcekit-lsp is required", lspPath)
        Assume.assumeNotNull("iOS Simulator SDK is required", iosSdk)

        val root = temp.root.toPath().toRealPath()
        val podDir = Files.createDirectories(root.resolve("Pods"))
        val srcDir = Files.createDirectories(root.resolve("Modules/KiftShowcaseCore/Sources/KiftShowcaseCore"))
        val shimsDir = Files.createDirectories(root.resolve("Modules/KiftShowcaseCore/Sources/KiftShowcaseCoreShims"))

        val headerFile = Files.writeString(
            shimsDir.resolve("KiftShowcaseCoreRenderEffect.h"),
            """
            #import <Foundation/Foundation.h>
            API_AVAILABLE(ios(13.0))
            NS_SWIFT_NAME(ComposeRenderEffect)
            @protocol KiftShowcaseCoreRenderEffect <NSObject>
            @property (nonatomic, strong, nullable) id<KiftShowcaseCoreRenderEffect> renderEffect;
            @end
            """.trimIndent() + "\n"
        )
        val umbrellaHeader = Files.writeString(
            shimsDir.resolve("KiftShowcaseCore-umbrella.h"),
            """
            #import <Foundation/Foundation.h>
            #import "KiftShowcaseCoreRenderEffect.h"
            """.trimIndent() + "\n"
        )
        val swiftFile = Files.writeString(
            srcDir.resolve("ComposeRenderEffect.swift"),
            """
            import Foundation
            @available(iOS 13.0, *)
            internal protocol AnyComposeRenderEffect: ComposeRenderEffect {
                var renderEffect: ComposeRenderEffect? { get }
            }
            """.trimIndent() + "\n"
        )

        // Built product directory with `.framework/Headers` + `Modules/module.modulemap`
        val derivedProducts = Files.createDirectories(root.resolve("DerivedData/Build/Products/Debug-iphonesimulator"))
        val fwRoot = Files.createDirectories(derivedProducts.resolve("KiftShowcaseCore/KiftShowcaseCore.framework"))
        val fwHeaders = Files.createDirectories(fwRoot.resolve("Headers"))
        val fwModules = Files.createDirectories(fwRoot.resolve("Modules"))
        Files.copy(headerFile, fwHeaders.resolve("KiftShowcaseCoreRenderEffect.h"))
        Files.copy(umbrellaHeader, fwHeaders.resolve("KiftShowcaseCore-umbrella.h"))
        Files.writeString(
            fwModules.resolve("module.modulemap"),
            """
            framework module KiftShowcaseCore {
              umbrella header "KiftShowcaseCore-umbrella.h"
              export *
              module * { export * }
            }
            """.trimIndent() + "\n"
        )

        val target = AppleWorkspaceModel.TargetInfo(
            "T_COMPOSE", "KiftShowcaseCore", "KiftShowcaseCore", podDir, "iphonesimulator", "16.0",
            listOf(swiftFile), listOf(headerFile), listOf(shimsDir), emptyList(), null, emptySet(),
            emptyList(), emptyList(), emptyList(), false, true, fwModules.resolve("module.modulemap")
        )
        val project = AppleWorkspaceModel.ProjectInfo(
            "Pods", podDir.resolve("Pods.xcodeproj"), podDir,
            listOf(target), emptySet(), emptySet(), null, null, listOf(derivedProducts)
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            podDir.resolve("Pods.xcodeproj"), podDir, "Pods",
            AppleWorkspaceModel.Kind.XCODEPROJ, listOf(project),
            setOf(podDir, srcDir, shimsDir), emptySet(), emptySet(), emptyList()
        )

        val kmpBase = Files.createDirectories(root.resolve("KmpBase"))
        val prep = CompileCommandsGenerator.prepare(kmpBase, snapshot)
        assertEquals(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, prep.mode)

        val process = ProcessBuilder(
            buildLspCommand(
                lspPath!!,
                "--default-workspace-type", "compilationDatabase",
                "--compilation-db-search-path", prep.relativeSearchPath!!
            )
        ).directory(podDir.toFile()).start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${podDir.toUri()}","capabilities":{}}}"""
                    )
                    readResponse(stdin, stdout, 1)
                    send(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    didOpen(stdin, swiftFile, "swift")

                    // Line 2: `internal protocol AnyComposeRenderEffect: ComposeRenderEffect {`
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"${swiftFile.toUri()}"},"position":{"line":2,"character":44}}}"""
                    )
                    val defResp = readResponse(stdin, stdout, 2)
                    assertTrue(
                        "Expected non-empty definition for underlying ObjC protocol: $defResp",
                        defResp.has("result") && !defResp.getAsJsonArray("result").isEmpty
                    )
                    val uri = defResp.getAsJsonArray("result").get(0).asJsonObject.get("uri").asString
                    assertTrue(
                        "Expected KiftShowcaseCoreRenderEffect.h, got: $uri",
                        uri.endsWith("/KiftShowcaseCoreRenderEffect.h")
                    )

                    send(stdin, """{"jsonrpc":"2.0","id":3,"method":"shutdown","params":null}""")
                    readResponse(stdin, stdout, 3)
                    send(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun sourcekitLspResolvesFlatQuotedSubdirectoryHeaderImportsInObjC() {
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        val iosSdk = CompileCommandsGenerator.findSdkPath("iphonesimulator")
        Assume.assumeNotNull("Xcode sourcekit-lsp is required", lspPath)
        Assume.assumeNotNull("iOS Simulator SDK is required", iosSdk)

        val root = temp.root.toPath().toRealPath()
        val podDir = Files.createDirectories(root.resolve("Pods"))
        val shimsDir = Files.createDirectories(root.resolve("Modules/KiftShowcaseCore/Sources/KiftShowcaseCoreShims"))
        val paragraphDir = Files.createDirectories(shimsDir.resolve("Paragraph"))

        val textStyleHeader = Files.writeString(
            paragraphDir.resolve("KiftShowcaseCoreTextStyle.h"),
            """
            #import <Foundation/Foundation.h>
            @protocol KiftShowcaseCoreTextStyle <NSObject>
            @end
            """.trimIndent() + "\n"
        )
        val factoryHeader = Files.writeString(
            shimsDir.resolve("KiftShowcaseCoreResourceFactory.h"),
            """
            #import <Foundation/Foundation.h>
            #import "KiftShowcaseCoreTextStyle.h"
            @protocol KiftShowcaseCoreResourceFactory <NSObject>
            - (id<KiftShowcaseCoreTextStyle>)makeTextStyle;
            @end
            """.trimIndent() + "\n"
        )
        val dummyM = Files.writeString(shimsDir.resolve("KiftShowcaseCoreInterfaceDummy.m"), "// dummy\n")

        val target = AppleWorkspaceModel.TargetInfo(
            "T_COMPOSE", "KiftShowcaseCore", "KiftShowcaseCore", podDir, "iphonesimulator", "16.0",
            emptyList(), listOf(dummyM, factoryHeader, textStyleHeader), emptyList(), emptyList(), null, emptySet()
        )
        val project = AppleWorkspaceModel.ProjectInfo(
            "Pods", podDir.resolve("Pods.xcodeproj"), podDir,
            listOf(target), emptySet(), emptySet(), null, null, emptyList()
        )
        val snapshot = AppleWorkspaceModel.WorkspaceSnapshot(
            podDir.resolve("Pods.xcodeproj"), podDir, "Pods",
            AppleWorkspaceModel.Kind.XCODEPROJ, listOf(project),
            setOf(podDir, shimsDir), emptySet(), emptySet(), emptyList()
        )

        val kmpBase = Files.createDirectories(root.resolve("KmpBase"))
        val prep = CompileCommandsGenerator.prepare(kmpBase, snapshot)
        assertEquals(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, prep.mode)

        val process = ProcessBuilder(
            buildLspCommand(
                lspPath!!,
                "--default-workspace-type", "compilationDatabase",
                "--compilation-db-search-path", prep.relativeSearchPath!!
            )
        ).directory(podDir.toFile()).start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${podDir.toUri()}","capabilities":{}}}"""
                    )
                    readResponse(stdin, stdout, 1)
                    send(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    didOpen(stdin, factoryHeader, "objective-c")

                    // Line 3: `- (id<KiftShowcaseCoreTextStyle>)makeTextStyle;`
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"${factoryHeader.toUri()}"},"position":{"line":3,"character":10}}}"""
                    )
                    val defResp = readResponse(stdin, stdout, 2)
                    assertTrue(
                        "Expected definition for subdirectory protocol KiftShowcaseCoreTextStyle: $defResp",
                        defResp.has("result") && !defResp.getAsJsonArray("result").isEmpty
                    )
                    val uri = defResp.getAsJsonArray("result").get(0).asJsonObject.get("uri").asString
                    assertTrue(
                        "Expected Paragraph/KiftShowcaseCoreTextStyle.h, got: $uri",
                        uri.endsWith("/Paragraph/KiftShowcaseCoreTextStyle.h")
                    )

                    send(stdin, """{"jsonrpc":"2.0","id":3,"method":"shutdown","params":null}""")
                    readResponse(stdin, stdout, 3)
                    send(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun sourcekitLspFindsUsagesWhenDefinitionResolvesToSwiftExtensionDeclaration() {
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        val macSdk = CompileCommandsGenerator.findSdkPath("macosx")
        val swiftc = CompileCommandsGenerator.findTool("swiftc")
        Assume.assumeNotNull("Xcode sourcekit-lsp is required", lspPath)
        Assume.assumeNotNull("macOS SDK is required", macSdk)
        Assume.assumeNotNull("swiftc is required", swiftc)

        val root = temp.root.toPath().toRealPath()
        val indexStore = Files.createDirectories(root.resolve("index-store"))
        val featureSwift = Files.writeString(
            root.resolve("Feature.swift"),
            """
            struct FeatureRegistry<K> {}
            struct SafeMapKey {}
            @available(macOS 12.0, *)
            extension FeatureRegistry where K == SafeMapKey {
                internal static var sortedSetSafeMap: Self.Type {
                    Self.self
                }
            }
            """.trimIndent() + "\n"
        )
        val callerSwift = Files.writeString(
            root.resolve("Caller.swift"),
            """
            @available(macOS 12.0, *)
            func useFeature() -> Any {
                return FeatureRegistry<SafeMapKey>.sortedSetSafeMap
            }
            """.trimIndent() + "\n"
        )

        assertEquals(
            0,
            ProcessBuilder(
                swiftc!!, "-sdk", macSdk!!,
                "-index-store-path", indexStore.toString(),
                "-typecheck", featureSwift.toString(), callerSwift.toString()
            ).redirectErrorStream(true).start().waitFor()
        )
        val cdb = GsonBuilder().setPrettyPrinting().create().toJson(
            listOf(
                CompileCommandsGenerator.CompileCommand(
                    root.toString(),
                    featureSwift.toString(),
                    listOf(swiftc, "-sdk", macSdk, "-index-store-path", indexStore.toString(), featureSwift.toString(), callerSwift.toString())
                ),
                CompileCommandsGenerator.CompileCommand(
                    root.toString(),
                    callerSwift.toString(),
                    listOf(swiftc, "-sdk", macSdk, "-index-store-path", indexStore.toString(), featureSwift.toString(), callerSwift.toString())
                )
            )
        )
        Files.writeString(root.resolve("compile_commands.json"), cdb)

        val process = ProcessBuilder(buildLspCommand(lspPath!!))
            .directory(root.toFile())
            .start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${root.toUri()}","capabilities":{}}}"""
                    )
                    readResponse(stdin, stdout, 1)
                    send(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    didOpen(stdin, featureSwift, "swift")
                    didOpen(stdin, callerSwift, "swift")

                    // Definition on the declaration itself resolves back to Feature.swift line 4 (self-location)
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"${featureSwift.toUri()}"},"position":{"line":4,"character":26}}}"""
                    )
                    val defArr = readResponse(stdin, stdout, 2).getAsJsonArray("result")
                    assertEquals(1, defArr.size())
                    val defObj = defArr.get(0).asJsonObject
                    val defPath = Path.of(URI.create(defObj.get("uri").asString))
                    val defStart = defObj.getAsJsonObject("range").getAsJsonObject("start")
                    val featureText = Files.readString(featureSwift)
                    val declStartOffset = featureText.indexOf("sortedSetSafeMap")
                    val declRange = com.intellij.openapi.util.TextRange.from(declStartOffset, "sortedSetSafeMap".length)
                    val defLoc = SourceKitLspNavigation.LspTargetLocation(
                        null, defPath, null, defStart.get("line").asInt, defStart.get("character").asInt, null
                    )
                    assertTrue(
                        "Expected definition on declaration to resolve to self location",
                        SourceKitLspNavigation.isSelfLocation(featureSwift.toString(), featureText, declRange, defLoc)
                    )

                    // References from the declaration resolve to Caller.swift and expand cleanly to the identifier
                    send(
                        stdin,
                        """{"jsonrpc":"2.0","id":3,"method":"textDocument/references","params":{"textDocument":{"uri":"${featureSwift.toUri()}"},"position":{"line":4,"character":26},"context":{"includeDeclaration":false}}}"""
                    )
                    val refArr = readResponse(stdin, stdout, 3).getAsJsonArray("result")
                    assertEquals(1, refArr.size())
                    val refObj = refArr.get(0).asJsonObject
                    assertTrue(refObj.get("uri").asString.endsWith("/Caller.swift"))
                    val refStart = refObj.getAsJsonObject("range").getAsJsonObject("start")
                    val refEnd = refObj.getAsJsonObject("range").getAsJsonObject("end")
                    val lspRange = org.eclipse.lsp4j.Range(
                        org.eclipse.lsp4j.Position(refStart.get("line").asInt, refStart.get("character").asInt),
                        org.eclipse.lsp4j.Position(refEnd.get("line").asInt, refEnd.get("character").asInt)
                    )
                    val callerText = Files.readString(callerSwift)
                    val usageRange = SourceKitLspNavigation.resolveUsageRange(
                        callerText, lspRange, refStart.get("line").asInt, refStart.get("character").asInt
                    )
                    assertEquals("sortedSetSafeMap", usageRange.substring(callerText))

                    send(stdin, """{"jsonrpc":"2.0","id":4,"method":"shutdown","params":null}""")
                    readResponse(stdin, stdout, 4)
                    send(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    private companion object {
        private fun buildLspCommand(lspPath: String, vararg extraArgs: String): List<String> = buildList {
            add(lspPath)
            if (CompileCommandsGenerator.supportsSourceKitBypassWorkspaceTrust(lspPath)) {
                add("--bypass-workspace-trust")
            }
            addAll(extraArgs)
        }

        private fun didOpen(stdin: OutputStream, file: Path, languageId: String) {
            val text = Files.readString(file)
            val escaped = Gson().toJson(text)
            val payload =
                """{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"${file.toUri()}","languageId":"$languageId","version":1,"text":$escaped}}}"""
            send(stdin, payload)
        }

        private fun send(out: OutputStream, json: String) {
            val bytes = json.toByteArray(StandardCharsets.UTF_8)
            val header = "Content-Length: ${bytes.size}\r\n\r\n"
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(bytes)
            out.flush()
        }

        private fun readResponse(stdin: OutputStream, stdout: InputStream, expectedId: Int): JsonObject {
            while (true) {
                var contentLength = -1
                val line = ByteArrayOutputStream()
                while (true) {
                    val b = stdout.read()
                    if (b < 0) throw EOFException("Unexpected EOF from sourcekit-lsp")
                    line.write(b)
                    val buf = line.toByteArray()
                    if (buf.size >= 2 && buf[buf.size - 2] == '\r'.code.toByte() && buf[buf.size - 1] == '\n'.code.toByte()) {
                        val headerLine = String(buf, 0, buf.size - 2, StandardCharsets.US_ASCII)
                        line.reset()
                        if (headerLine.isEmpty()) break
                        val colon = headerLine.indexOf(':')
                        if (colon > 0 && headerLine.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                            contentLength = headerLine.substring(colon + 1).trim().toInt()
                        }
                    }
                }
                val body = stdout.readNBytes(contentLength)
                val msg = JsonParser.parseString(String(body, StandardCharsets.UTF_8)).asJsonObject
                val id = msg.get("id")
                if (id != null && id.isJsonPrimitive && id.asInt == expectedId) {
                    return msg
                }
                if (id != null && msg.has("method")) {
                    send(stdin, """{"jsonrpc":"2.0","id":$id,"result":null}""")
                }
            }
        }
    }
}
