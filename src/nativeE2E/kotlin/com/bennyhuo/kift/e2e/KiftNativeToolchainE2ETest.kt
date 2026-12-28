package com.bennyhuo.kift.e2e

import com.bennyhuo.kift.bridge.KmpBridgeNavigation
import com.bennyhuo.kift.bridge.KmpHeaderResolver
import com.bennyhuo.kift.bridge.SourceScanner
import com.bennyhuo.kift.lsp.SourceKitLspNavigation
import com.bennyhuo.kift.console.AppleLogDeduplicator
import com.bennyhuo.kift.console.AppleLogEntry
import com.bennyhuo.kift.console.AppleLogOrigin
import com.bennyhuo.kift.console.AppleLogParser
import com.bennyhuo.kift.console.AppleUnifiedLogStreamer
import com.bennyhuo.kift.debug.DapClient
import com.bennyhuo.kift.debug.KotlinMemoryLayoutReport
import com.bennyhuo.kift.debug.LldbDapConfigBuilder
import com.bennyhuo.kift.debug.LldbDapValue
import com.bennyhuo.kift.explorer.AppleDeviceFileSystem
import com.bennyhuo.kift.explorer.BinaryPlistDecoder
import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import com.bennyhuo.kift.run.AppleDeviceService
import com.bennyhuo.kift.run.XcodeAppDebugRunner
import com.bennyhuo.kift.run.XcodeAppRunProfileState
import com.bennyhuo.kift.run.XcodeSchemeReader
import com.bennyhuo.kift.run.XcodeTestOutputParser
import com.bennyhuo.kift.run.XcodeTestRunProfileState
import com.bennyhuo.kift.run.XcodeTestSourceDetector
import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Tier 1 real Apple toolchain End-to-End verification suite against `sample/` (KiftShowcase).
 *
 * Exercises Kift's real production implementations against real Xcode, `xcodebuild`, `simctl`,
 * `sourcekit-lsp`, `lldb-dap`, `kmp_kotlin_lldb.py`, and a live booted iOS Simulator without
 * requiring GUI automation or macOS Accessibility permissions.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class KiftNativeToolchainE2ETest {

    companion object {
        private const val BUNDLE_ID = "com.bennyhuo.kift.showcase"
        private const val SCHEME = "KiftShowcase"

        private lateinit var repoRoot: Path
        private lateinit var sampleRoot: Path
        private lateinit var workspaceEntry: Path
        private lateinit var swiftPmEntry: Path
        private lateinit var artifactsDir: Path
        private lateinit var simulator: AppleDeviceService.AppleDevice
        private lateinit var appPath: Path
        private lateinit var executablePath: String
        private lateinit var xcodebuildPath: String

        @JvmStatic
        @BeforeClass
        fun setUpFixtureAndSimulator() {
            repoRoot = Path.of(
                System.getProperty("kift.repoRoot") ?: Path.of("").toAbsolutePath().toString()
            ).toAbsolutePath().normalize()
            sampleRoot = repoRoot.resolve("sample")
            workspaceEntry = sampleRoot.resolve("iosApp/KiftShowcase.xcworkspace")
            swiftPmEntry = sampleRoot.resolve("applePackages/KiftDesignKit/Package.swift")
            artifactsDir = Path.of(
                System.getProperty("kift.artifactsDir") ?: repoRoot.resolve("build/e2e-artifacts").toString()
            )
            Files.createDirectories(artifactsDir)

            assertTrue("Missing sample workspace at $workspaceEntry", Files.exists(workspaceEntry))

            val foundXcodebuild = CompileCommandsGenerator.findTool("xcodebuild")
            Assume.assumeNotNull("Xcode xcodebuild is required for Tier 1 E2E", foundXcodebuild)
            xcodebuildPath = foundXcodebuild!!

            val devices = AppleDeviceService().listDevicesBlocking()
            val candidate = devices.firstOrNull { !it.isPhysical && it.isBooted }
                ?: devices.firstOrNull { !it.isPhysical && it.name.contains("iPhone", ignoreCase = true) }
                ?: devices.firstOrNull { !it.isPhysical }
            Assume.assumeNotNull("At least one available iOS Simulator is required for Tier 1 E2E", candidate)
            simulator = candidate!!

            if (!simulator.isBooted) {
                runCmd(listOf("/usr/bin/xcrun", "simctl", "boot", simulator.udid), timeoutSec = 60L)
                runCmd(listOf("/usr/bin/xcrun", "simctl", "bootstatus", simulator.udid, "-b"), timeoutSec = 90L)
                simulator = simulator.copy(state = "Booted")
            }

            // Build KiftShowcase once for the simulator and install it.
            val buildCmd = listOf(
                xcodebuildPath,
                "-workspace", workspaceEntry.toString(),
                "-scheme", SCHEME,
                "-configuration", "Debug",
                "-destination", "id=${simulator.udid}",
                "build"
            )
            val buildResult = runCmd(buildCmd, workDir = workspaceEntry.parent, timeoutSec = 240L)
            assertEquals("xcodebuild build failed:\n${buildResult.tail()}", 0, buildResult.exitCode)

            val settingsCmd = listOf(
                xcodebuildPath,
                "-workspace", workspaceEntry.toString(),
                "-scheme", SCHEME,
                "-configuration", "Debug",
                "-destination", "id=${simulator.udid}",
                "-showBuildSettings"
            )
            val settingsResult = runCmd(settingsCmd, workDir = workspaceEntry.parent, timeoutSec = 60L)
            assertEquals("xcodebuild -showBuildSettings failed", 0, settingsResult.exitCode)

            val parsed = XcodeAppRunProfileState.parseBuildSettings(settingsResult.stdout)
            assertNotNull("Failed to parse build settings from xcodebuild", parsed)
            assertEquals(BUNDLE_ID, parsed!!.bundleIdentifier)
            appPath = parsed.appPath
            assertTrue("Built .app missing at $appPath", Files.isDirectory(appPath))
            executablePath = appPath.resolve(parsed.fullProductName.removeSuffix(".app")).toString()

            val installRes = runCmd(
                listOf("/usr/bin/xcrun", "simctl", "install", simulator.udid, appPath.toString()),
                timeoutSec = 60L
            )
            assertEquals("simctl install failed:\n${installRes.tail()}", 0, installRes.exitCode)
        }

        private data class CmdResult(val exitCode: Int, val stdout: String, val stderr: String) {
            fun tail(maxChars: Int = 2500): String {
                val combined = (stdout + "\n" + stderr).trim()
                return if (combined.length <= maxChars) combined else combined.takeLast(maxChars)
            }
        }

        private fun runCmd(
            cmd: List<String>,
            workDir: Path? = null,
            env: Map<String, String> = emptyMap(),
            timeoutSec: Long = 120L
        ): CmdResult {
            val pb = ProcessBuilder(cmd)
            if (workDir != null) pb.directory(workDir.toFile())
            if (env.isNotEmpty()) pb.environment().putAll(env)
            val proc = pb.start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val outT = Thread {
                proc.inputStream.bufferedReader(StandardCharsets.UTF_8).use { r ->
                    outBuf.append(r.readText())
                }
            }.apply { isDaemon = true; start() }
            val errT = Thread {
                proc.errorStream.bufferedReader(StandardCharsets.UTF_8).use { r ->
                    errBuf.append(r.readText())
                }
            }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                throw AssertionError("Command timed out after ${timeoutSec}s: ${cmd.joinToString(" ")}")
            }
            outT.join(5_000L)
            errT.join(5_000L)
            return CmdResult(proc.exitValue(), outBuf.toString(), errBuf.toString())
        }
    }

    @Test
    fun t1_workspaceModelSchemesCompileDbAndLiveSourceKitLspBridge() {
        val wsSnapshot = AppleWorkspaceModel.read(workspaceEntry, sampleRoot)
        assertEquals(AppleWorkspaceModel.Kind.XCWORKSPACE, wsSnapshot.kind)
        assertEquals("KiftShowcase", wsSnapshot.displayName)
        assertTrue(
            "Expected KiftShowcase & KiftShowcaseTests targets",
            wsSnapshot.projects.flatMap { it.targets }.map { it.name }.containsAll(listOf("KiftShowcase", "KiftShowcaseTests"))
        )

        val spmSnapshot = AppleWorkspaceModel.read(swiftPmEntry, sampleRoot)
        assertEquals(AppleWorkspaceModel.Kind.SWIFT_PACKAGE, spmSnapshot.kind)
        assertEquals("KiftDesignKit", spmSnapshot.displayName)

        // Scheme & Test Plan discovery.
        val runnable = XcodeSchemeReader.discoverRunnableSchemes(wsSnapshot)
        assertTrue("Expected runnable KiftShowcase scheme", runnable.any { it.name == SCHEME })
        val testable = XcodeSchemeReader.discoverTestableSchemes(wsSnapshot)
        val mainTestable = testable.firstOrNull { it.name == SCHEME }
        assertNotNull("Expected testable KiftShowcase scheme", mainTestable)
        assertEquals(listOf("AllTests", "SmokeTests"), mainTestable!!.testPlans)
        assertEquals("AllTests", mainTestable.defaultTestPlan)

        // Gutter test detector on Swift XCTest, Swift Testing, and ObjC XCTest files.
        val swiftTests = XcodeTestSourceDetector.detectTestDeclarations(
            Files.readString(sampleRoot.resolve("iosApp/KiftShowcaseTests/ShowcaseEngineTests.swift")),
            isObjC = false
        )
        assertTrue(swiftTests.any { it.className == "ShowcaseEngineTests" && it.methodName == "testCreateDefaultSnapshot" })

        val swiftTesting = XcodeTestSourceDetector.detectTestDeclarations(
            Files.readString(sampleRoot.resolve("iosApp/KiftShowcaseTests/SwiftTestingShowcaseTests.swift")),
            isObjC = false
        )
        assertTrue(swiftTesting.any { it.className == "SwiftTestingShowcaseSuite" && it.methodName == "formatsSummaryCorrectly" })

        val objcTests = XcodeTestSourceDetector.detectTestDeclarations(
            Files.readString(sampleRoot.resolve("iosApp/KiftShowcaseTests/ObjCBridgeTests.m")),
            isObjC = true
        )
        assertTrue(objcTests.any { it.className == "ObjCBridgeTests" && it.methodName == "testObjCFormatterCallsKotlin" })

        // Compile DB + live sourcekit-lsp resolving Swift & ObjC calls into real KiftShared.h.
        val lspPath = CompileCommandsGenerator.findTool("sourcekit-lsp")
        Assume.assumeNotNull("sourcekit-lsp required", lspPath)

        val prep = CompileCommandsGenerator.prepare(sampleRoot, wsSnapshot)
        assertEquals(CompileCommandsGenerator.Mode.GENERATED_COMPILE_DB, prep.mode)
        assertTrue("Expected generated compile commands", prep.commandCount >= 5)

        val swiftVm = sampleRoot.resolve("iosApp/KiftShowcase/ShowcaseViewModel.swift").toRealPath()
        val objcFmt = sampleRoot.resolve("iosApp/NativeBridge/ObjCSnapshotFormatter.m").toRealPath()

        val process = ProcessBuilder(
            lspPath!!,
            "--default-workspace-type", "compilationDatabase",
            "--compilation-db-search-path", prep.relativeSearchPath!!
        ).directory(wsSnapshot.workspaceRoot.toFile()).start()

        try {
            BufferedOutputStream(process.outputStream).use { stdin ->
                BufferedInputStream(process.inputStream).use { stdout ->
                    sendLsp(
                        stdin,
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"processId":${ProcessHandle.current().pid()},"rootUri":"${wsSnapshot.workspaceRoot.toUri()}","capabilities":{}}}"""
                    )
                    assertTrue(readLspResponse(stdin, stdout, 1).has("result"))
                    sendLsp(stdin, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    openLspFile(stdin, swiftVm, "swift")
                    openLspFile(stdin, objcFmt, "objective-c")

                    // Swift `ShowcaseEngineKt.formatSummary(snapshot: initial)` -> KiftShared.h -> Kotlin target
                    val vmText = Files.readString(swiftVm)
                    val vmLines = vmText.lines()
                    val swiftCallLine = vmLines.indexOfFirst { "ShowcaseEngineKt.formatSummary" in it }
                    val swiftCallCol = vmLines[swiftCallLine].indexOf("formatSummary") + 2
                    sendLsp(
                        stdin,
                        """{"jsonrpc":"2.0","id":2,"method":"textDocument/definition","params":{"textDocument":{"uri":"${swiftVm.toUri()}"},"position":{"line":$swiftCallLine,"character":$swiftCallCol}}}"""
                    )
                    val swiftDef = readLspResponse(stdin, stdout, 2).getAsJsonArray("result")
                    assertTrue("Expected non-empty definition result from sourcekit-lsp", swiftDef != null && swiftDef.size() > 0)
                    val swiftLocs = swiftDef.map { el ->
                        val loc = el.asJsonObject
                        SourceKitLspNavigation.LspTargetLocation(
                            targetFile = null,
                            targetPath = Path.of(URI.create(loc.get("uri").asString)),
                            targetRange = null,
                            zeroBasedLine = loc.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt,
                            zeroBasedCol = loc.getAsJsonObject("range").getAsJsonObject("start").get("character").asInt,
                            originSelectionRange = null
                        )
                    }
                    assertTrue("Expected KMP header in definition result: $swiftLocs", KmpHeaderResolver.inspectHeader(swiftLocs.first().targetPath).isKmpHeader)
                    val swiftCtx = SourceScanner.extractSwiftContextAt(vmText, vmText.indexOf("ShowcaseEngineKt.formatSummary") + "ShowcaseEngineKt.".length)
                    val resolvedTargets = KmpBridgeNavigation.resolveHeaderTargetsForLocations(
                        lspLocations = swiftLocs,
                        sourceWord = "formatSummary",
                        swiftContext = swiftCtx
                    )
                    assertTrue("Expected resolved KMP target from KiftShared.h", resolvedTargets.isNotEmpty())
                    val target = resolvedTargets.first().first
                    assertEquals("ShowcaseEngineKt", target.ownerKotlinName)
                    assertEquals("formatSummary", target.memberName)

                    // ObjC `[KiftSharedShowcaseEngineKt createDefaultSnapshot]` -> KiftShared.h
                    val objcLines = Files.readAllLines(objcFmt)
                    val objcCallLine = objcLines.indexOfFirst { "createDefaultSnapshot" in it }
                    val objcCallCol = objcLines[objcCallLine].indexOf("createDefaultSnapshot") + 2
                    sendLsp(
                        stdin,
                        """{"jsonrpc":"2.0","id":3,"method":"textDocument/definition","params":{"textDocument":{"uri":"${objcFmt.toUri()}"},"position":{"line":$objcCallLine,"character":$objcCallCol}}}"""
                    )
                    val objcDef = readLspResponse(stdin, stdout, 3).getAsJsonArray("result")
                    assertTrue("Expected ObjC definition result", objcDef != null && objcDef.size() > 0)
                    val objcLocs = objcDef.map { el ->
                        val loc = el.asJsonObject
                        SourceKitLspNavigation.LspTargetLocation(
                            targetFile = null,
                            targetPath = Path.of(URI.create(loc.get("uri").asString)),
                            targetRange = null,
                            zeroBasedLine = loc.getAsJsonObject("range").getAsJsonObject("start").get("line").asInt,
                            zeroBasedCol = loc.getAsJsonObject("range").getAsJsonObject("start").get("character").asInt,
                            originSelectionRange = null
                        )
                    }
                    assertTrue(KmpHeaderResolver.inspectHeader(objcLocs.first().targetPath).isKmpHeader)
                    val resolvedObjc = KmpBridgeNavigation.resolveHeaderTargetsForLocations(
                        lspLocations = objcLocs,
                        sourceWord = "createDefaultSnapshot",
                        swiftContext = null
                    )
                    assertTrue("Expected resolved ObjC->Kotlin target", resolvedObjc.isNotEmpty())
                    assertEquals("createDefaultSnapshot", resolvedObjc.first().first.memberName)

                    sendLsp(stdin, """{"jsonrpc":"2.0","id":4,"method":"shutdown","params":null}""")
                    readLspResponse(stdin, stdout, 4)
                    sendLsp(stdin, """{"jsonrpc":"2.0","method":"exit","params":null}""")
                }
            }
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun t2_realLldbDapDebugsSwiftAndKotlinWithZeroJitFormatterAndMemoryLayout() {
        val lldbDapPath = LldbDapConfigBuilder.findLldbDapTool()
        Assume.assumeNotNull("Xcode lldb-dap is required", lldbDapPath)

        // Ensure clean app process before paused debug launch.
        runCmd(listOf("/usr/bin/xcrun", "simctl", "terminate", simulator.udid, BUNDLE_ID), timeoutSec = 15L)

        val launchCmd = XcodeAppDebugRunner.buildSimulatorDebugLaunchArgs(simulator, BUNDLE_ID, emptyList())
        val launchRes = runCmd(launchCmd, timeoutSec = 30L)
        assertEquals("simctl paused launch failed:\n${launchRes.tail()}", 0, launchRes.exitCode)
        val pid = XcodeAppDebugRunner.parseSimctlLaunchPid(launchRes.stdout)
            ?: XcodeAppDebugRunner.parseSimctlLaunchPid(launchRes.stderr)
        assertNotNull("Could not parse paused PID from: ${launchRes.stdout}", pid)

        val formatterCache = Files.createTempDirectory("kift-e2e-lldb-")
        val (kotlinScript, isBundled) = LldbDapConfigBuilder.resolveKotlinLldbScript(cacheDir = formatterCache)
        assertTrue("Expected bundled zero-JIT kmp_kotlin_lldb.py", isBundled && kotlinScript != null)

        val dsymPairs = LldbDapConfigBuilder.discoverDsymSymbolPairs(appPath)
        assertTrue("Expected KiftShowcase.app.dSYM to be discovered next to $appPath", dsymPairs.isNotEmpty())

        val swiftFile = sampleRoot.resolve("iosApp/KiftShowcase/ShowcaseViewModel.swift").toRealPath()
        val kotlinFile = sampleRoot.resolve("shared/src/commonMain/kotlin/com/bennyhuo/kift/sample/ShowcaseEngine.kt").toRealPath()
        val swiftBpLine = findLineOneBased(swiftFile, "KIFT_BREAKPOINT_SWIFT")
        val kotlinBpLine = findLineOneBased(kotlinFile, "KIFT_BREAKPOINT_KOTLIN")

        val stoppedEvents = LinkedBlockingQueue<JsonObject>()
        val dapProc = ProcessBuilder(lldbDapPath!!.toString(), "--repl-mode", "auto").start()
        val stderrRef = StringBuilder()
        Thread {
            dapProc.errorStream.bufferedReader(StandardCharsets.UTF_8).use { r ->
                r.forEachLine { stderrRef.appendLine(it) }
            }
        }.apply { isDaemon = true; start() }

        val client = DapClient(
            input = dapProc.inputStream,
            output = dapProc.outputStream,
            onEvent = { event, body ->
                if (event == "stopped") {
                    stoppedEvents.offer(body)
                }
            }
        )

        try {
            client.sendRequest(
                "initialize",
                mapOf(
                    "clientID" to "kift-e2e",
                    "adapterID" to "lldb-dap",
                    "linesStartAt1" to true,
                    "columnsStartAt1" to true,
                    "pathFormat" to "path"
                )
            ).get(15, TimeUnit.SECONDS)

            val attachArgs = LldbDapConfigBuilder.buildAttachArguments(
                device = simulator,
                pid = pid!!,
                executablePath = executablePath,
                konanLldbScript = kotlinScript,
                dsymPairs = dsymPairs
            )
            // Mirror LldbDapDebugProcess: await attach (which runs initCommands & postRunCommands dSYM load)
            // before sending setBreakpoints and configurationDone.
            client.sendRequest("attach", attachArgs).get(45, TimeUnit.SECONDS)

            val swiftBpResp = client.sendRequest(
                "setBreakpoints",
                mapOf(
                    "source" to mapOf("path" to swiftFile.toString()),
                    "breakpoints" to listOf(mapOf("line" to swiftBpLine))
                )
            ).get(15, TimeUnit.SECONDS)
            assertBreakpointRegistered(swiftBpResp, "Swift breakpoint at $swiftFile:$swiftBpLine")

            val kotlinBpResp = client.sendRequest(
                "setBreakpoints",
                mapOf(
                    "source" to mapOf("path" to kotlinFile.toString()),
                    "breakpoints" to listOf(mapOf("line" to kotlinBpLine))
                )
            ).get(15, TimeUnit.SECONDS)
            assertBreakpointRegistered(kotlinBpResp, "Kotlin breakpoint at $kotlinFile:$kotlinBpLine")

            client.sendRequest("configurationDone").get(15, TimeUnit.SECONDS)

            // 1. Wait for Swift breakpoint hit.
            val swiftStop = waitForBreakpointStop(stoppedEvents, timeoutSec = 30L)
            val swiftThreadId = swiftStop.get("threadId").asInt
            val swiftTopFrame = topFrame(client, swiftThreadId)
            val swiftSourcePath = swiftTopFrame.getAsJsonObject("source")?.get("path")?.asString.orEmpty()
            assertTrue("Expected stop in ShowcaseViewModel.swift, got: $swiftSourcePath", swiftSourcePath.endsWith("ShowcaseViewModel.swift"))

            // Continue to Kotlin breakpoint.
            client.sendRequest("continue", mapOf("threadId" to swiftThreadId)).get(10, TimeUnit.SECONDS)

            // 2. Wait for Kotlin breakpoint hit inside `inspectLiveSnapshot(snapshot: DiagnosticSnapshot)`.
            val kotlinStop = waitForBreakpointStop(stoppedEvents, timeoutSec = 30L)
            val kotlinThreadId = kotlinStop.get("threadId").asInt
            val kotlinTopFrame = topFrame(client, kotlinThreadId)
            val kotlinFrameId = kotlinTopFrame.get("id").asInt
            val kotlinSourcePath = kotlinTopFrame.getAsJsonObject("source")?.get("path")?.asString.orEmpty()
            assertTrue("Expected stop in ShowcaseEngine.kt, got: $kotlinSourcePath", kotlinSourcePath.endsWith("ShowcaseEngine.kt"))

            // 3. Verify real zero-JIT Kotlin/Native variable formatting via DAP scopes/variables.
            val vars = readLocals(client, kotlinFrameId)
            assertTrue("Expected `snapshot` local variable, got keys=${vars.keys}", vars.containsKey("snapshot"))
            val snapshotVar = vars["snapshot"]!!
            val snapshotValStr = snapshotVar.get("value")?.asString.orEmpty()
            val snapshotParsed = LldbDapValue.parsePresentation(
                snapshotVar.get("type")?.asString,
                snapshotValStr,
                snapshotVar.get("memoryReference")?.asString
            )
            assertEquals("DiagnosticSnapshot", snapshotParsed.displayType)
            assertTrue("Expected formatted DiagnosticSnapshot fields, got: $snapshotValStr", snapshotValStr.contains("Kift Showcase v0.11"))
            assertTrue("Expected payloadSize in summary, got: $snapshotValStr", snapshotValStr.contains("4096"))

            val highlightsVal = vars["highlights"]?.get("value")?.asString.orEmpty()
            assertTrue("Expected ArrayList (5 values), got: $highlightsVal", highlightsVal.contains("ArrayList (5 values)"))

            val metricsVal = vars["metrics"]?.get("value")?.asString.orEmpty()
            assertTrue("Expected HashMap/LinkedHashMap (4 entries), got: $metricsVal", metricsVal.contains("HashMap (4 entries)"))

            val flagsVal = vars["flags"]?.get("value")?.asString.orEmpty()
            assertTrue("Expected HashSet (4 values), got: $flagsVal", flagsVal.contains("HashSet (4 values)"))

            // 4. Verify real Kotlin/Native Memory Layout Inspector (`kift-layout snapshot`).
            val layoutEval = client.sendRequest(
                "evaluate",
                mapOf(
                    "expression" to "kift-layout snapshot",
                    "frameId" to kotlinFrameId,
                    "context" to "repl"
                )
            ).get(20, TimeUnit.SECONDS)
            val layoutRaw = layoutEval.get("result")?.asString.orEmpty()
            val report = KotlinMemoryLayoutReport.parseFromLldbOutput(layoutRaw).getOrThrow()
            // Always persist layout report artifact first for diagnostic visibility.
            Files.writeString(
                artifactsDir.resolve("memory-layout-snapshot.txt"),
                KotlinMemoryLayoutReport.formatPlainTextReport(report),
                StandardCharsets.UTF_8
            )
            assertEquals("com.bennyhuo.kift.sample.DiagnosticSnapshot", report.qualifiedName)
            assertTrue("Expected totalSize > 0, got ${report.totalSize}", report.totalSize > 0)
            assertTrue("Expected real alignment padding in DiagnosticSnapshot : BaseDiagnostic, got ${report.paddingSize}", report.paddingSize > 0)

            val segByName = report.segments.associateBy { it.name }
            assertEquals("202612", segByName["buildNumber"]?.value)
            assertEquals("\"Kift Showcase v0.11\"", segByName["title"]?.value)
            assertTrue("Expected highlights segment to be GC reference", segByName["highlights"]?.isGcRef == true)
            assertNotNull("Expected highlights childAddress for drill-down", segByName["highlights"]?.childAddress)

            // Verify real Objective-C associatedObject_ was detected on the bridged Kotlin object!
            assertTrue("Expected ExtraObjectData on Swift-bridged DiagnosticSnapshot", report.hasExtraObjectData)
            assertNotNull("Expected live Objective-C associatedObject_ on bridged DiagnosticSnapshot", report.associatedObjC)
            assertTrue(
                "Expected ObjC wrapper class name containing DiagnosticSnapshot, got ${report.associatedObjC?.className}",
                report.associatedObjC!!.className.contains("DiagnosticSnapshot")
            )

            // 5. Verify container backing-array overhead on `highlights` (5 items in 16-slot capacity).
            val listEval = client.sendRequest(
                "evaluate",
                mapOf(
                    "expression" to "kift-layout highlights",
                    "frameId" to kotlinFrameId,
                    "context" to "repl"
                )
            ).get(20, TimeUnit.SECONDS)
            val listReport = KotlinMemoryLayoutReport.parseFromLldbOutput(listEval.get("result")?.asString.orEmpty()).getOrThrow()
            val stats = listReport.containerStats
            assertNotNull("Expected containerStats for ArrayList highlights", stats)
            assertEquals(5, stats!!.usedCount)
            assertTrue("Expected capacity >= 16, got ${stats.capacity}", stats.capacity >= 16)
            assertTrue("Expected wastedBytes > 0, got ${stats.wastedBytes}", stats.wastedBytes > 0)

            // Save layout report text artifact for quick inspection.
            Files.writeString(
                artifactsDir.resolve("memory-layout-snapshot.txt"),
                KotlinMemoryLayoutReport.formatPlainTextReport(report),
                StandardCharsets.UTF_8
            )

            runCatching {
                client.sendRequest("disconnect", mapOf("terminateDebuggee" to true)).get(5, TimeUnit.SECONDS)
            }
        } finally {
            client.close()
            dapProc.destroyForcibly()
            runCmd(listOf("/usr/bin/xcrun", "simctl", "terminate", simulator.udid, BUNDLE_ID), timeoutSec = 10L)
            formatterCache.toFile().deleteRecursively()
        }
    }

    @Test
    fun t3_realDeviceExplorerSandboxBinaryPlistAndUnifiedLogStream() {
        runCmd(listOf("/usr/bin/xcrun", "simctl", "terminate", simulator.udid, BUNDLE_ID), timeoutSec = 15L)

        // Start real Unified Log Streamer before launching app.
        val capturedLogs = CopyOnWriteArrayList<AppleLogEntry>()
        val gotAppOsLog = CountDownLatch(1)
        val streamer = AppleUnifiedLogStreamer(
            simulatorUdid = simulator.udid,
            initialPid = null,
            processName = "KiftShowcase",
            onEntry = { entry ->
                capturedLogs.add(entry)
                if (entry.origin == AppleLogOrigin.OSLOG && entry.subsystem == "com.bennyhuo.kift.showcase") {
                    gotAppOsLog.countDown()
                }
            }
        )
        streamer.start()
        Thread.sleep(800L)

        try {
            // Clear any leftover SpringBoard URL confirmation alert from prior runs before launching & capturing.
            runCmd(
                listOf("/usr/bin/xcrun", "simctl", "spawn", simulator.udid, "launchctl", "kickstart", "-k", "system/com.apple.SpringBoard"),
                timeoutSec = 10L
            )
            Thread.sleep(1_200L)
            val launchRes = runCmd(
                listOf("/usr/bin/xcrun", "simctl", "launch", simulator.udid, BUNDLE_ID),
                timeoutSec = 20L
            )
            assertEquals("simctl launch failed:\n${launchRes.tail()}", 0, launchRes.exitCode)

            assertTrue(
                "Timed out waiting for live OSLog from com.bennyhuo.kift.showcase (captured ${capturedLogs.size} logs)",
                gotAppOsLog.await(15, TimeUnit.SECONDS)
            )
            // Capture clean Simulator screenshot BEFORE triggering URL scheme modal confirmation.
            Thread.sleep(800L)
            val screenshotPath = artifactsDir.resolve("simulator-kift-showcase.png")
            val shot = AppleDeviceFileSystem.takeSimulatorScreenshot(simulator, screenshotPath)
            assertTrue("Simulator screenshot failed: ${shot.exceptionOrNull()}", shot.isSuccess)
            assertTrue("Screenshot PNG should be non-empty", Files.size(screenshotPath) > 5_000L)

            // Trigger deep link quick action too.
            val deepLinkRes = AppleDeviceFileSystem.openSimulatorUrl(simulator, "kiftshowcase://e2e/verified")
            assertTrue("openSimulatorUrl failed: ${deepLinkRes.exceptionOrNull()}", deepLinkRes.isSuccess)
            assertTrue(
                "Expected Lifecycle or Bridge category in OSLog",
                capturedLogs.any { it.subsystem == "com.bennyhuo.kift.showcase" && it.category in setOf("Lifecycle", "Bridge") }
            )

            // Verify NSLog deduplicator preserves structured OSLog while dropping duplicate blank-subsystem mirror.
            val dedup = AppleLogDeduplicator()
            val nsSample = AppleLogParser.parseStdioLine(
                "2026-12-26 23:50:00.100 KiftShowcase[1234:5678] [I] <ShowcaseViewModel.swift:71::emitStructuredLogs> KiftShowcase NSLog mirror line",
                isErrorStream = true,
                arrivalMs = 1_000L
            )
            assertFalse(dedup.shouldDrop(nsSample))
            val structuredSample = capturedLogs.first { it.subsystem == "com.bennyhuo.kift.showcase" }.copy(arrivalMs = 1_050L)
            assertFalse(dedup.shouldDrop(structuredSample))

            // Verify Apple Device Explorer sandbox enumeration, binary plist decoding, CRUD, and screenshot.
            val apps = AppleDeviceFileSystem.listInstalledApps(simulator).getOrThrow()
            val app = apps.firstOrNull { it.bundleId == BUNDLE_ID }
            assertNotNull("Expected $BUNDLE_ID in installed simulator apps", app)

            var docsEntries = emptyList<AppleDeviceFileSystem.DeviceFileEntry>()
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                docsEntries = AppleDeviceFileSystem.listDirectory(simulator, app!!, "Documents").getOrThrow()
                if (docsEntries.any { it.name == "showcase-config.plist" }) break
                Thread.sleep(300L)
            }
            val plistEntry = docsEntries.firstOrNull { it.name == "showcase-config.plist" }
            assertNotNull("Expected Documents/showcase-config.plist written by app on launch", plistEntry)

            val localPlist = AppleDeviceFileSystem.materializeToLocal(
                simulator,
                app!!,
                plistEntry!!,
                artifactsDir.resolve("plist-cache")
            ).getOrThrow()
            assertTrue("Expected binary plist header `bplist`", BinaryPlistDecoder.isBinaryPlist(localPlist))
            val xml = BinaryPlistDecoder.decodeToXml(localPlist).getOrThrow()
            assertTrue("Decoded plist missing appName: $xml", xml.contains("<string>KiftShowcase</string>"))
            assertTrue("Decoded plist missing buildNumber: $xml", xml.contains("<integer>202612</integer>"))
            assertTrue("Decoded plist missing zeroJitFormatter: $xml", xml.contains("<key>zeroJitFormatter</key>"))

            // Sandbox CRUD round-trip: mkdir -> upload -> list -> delete.
            val tmpUpload = Files.createTempFile("kift-e2e-upload-", ".txt")
            try {
                Files.writeString(tmpUpload, "kift-e2e-ok", StandardCharsets.UTF_8)
                assertTrue(AppleDeviceFileSystem.createDirectory(simulator, app, "Documents", "e2e_probe").isSuccess)
                assertTrue(AppleDeviceFileSystem.uploadFile(simulator, app, "Documents/e2e_probe", tmpUpload).isSuccess)
                val uploaded = AppleDeviceFileSystem.listDirectory(simulator, app, "Documents/e2e_probe").getOrThrow()
                assertEquals(1, uploaded.size)
                assertEquals(tmpUpload.fileName.toString(), uploaded.first().name)
                val dirEntry = AppleDeviceFileSystem.listDirectory(simulator, app, "Documents").getOrThrow()
                    .first { it.name == "e2e_probe" }
                assertTrue(AppleDeviceFileSystem.deleteEntry(simulator, app, dirEntry).isSuccess)
            } finally {
                Files.deleteIfExists(tmpUpload)
            }

            // Simulator screenshot was already captured cleanly right after launch above.
        } finally {
            streamer.stop()
            runCmd(listOf("/usr/bin/xcrun", "simctl", "terminate", simulator.udid, BUNDLE_ID), timeoutSec = 10L)
        }
    }

    @Test
    fun t4_realXcodeTestExecutionWithTestPlanAndSingleTestGutterSpecifier() {
        // 1. Run SmokeTests Test Plan through Kift's arg builder and XcodeTestOutputParser.
        val smokeArgs = XcodeTestRunProfileState.buildXcodeTestArgs(
            entry = workspaceEntry,
            scheme = SCHEME,
            configuration = "Debug",
            destinationUdid = simulator.udid,
            onlyTesting = emptyList(),
            skipTesting = emptyList(),
            extraArgs = emptyList(),
            testPlan = "SmokeTests"
        )
        val smokeRes = runCmd(
            listOf(xcodebuildPath) + smokeArgs,
            workDir = workspaceEntry.parent,
            env = mapOf("KIFT_SKIP_GRADLE_FRAMEWORK" to "1"),
            timeoutSec = 180L
        )
        assertEquals("xcodebuild SmokeTests failed:\n${smokeRes.tail()}", 0, smokeRes.exitCode)

        val smokeMessages = mutableListOf<String>()
        val smokeParser = XcodeTestOutputParser { smokeMessages.add(it) }
        (smokeRes.stdout + "\n" + smokeRes.stderr).lines().forEach(smokeParser::acceptLine)
        smokeParser.finish()
        assertEquals("Expected 4 passing tests in SmokeTests plan", 4, smokeParser.passedCount)
        assertEquals(0, smokeParser.failedCount)
        assertTrue(smokeMessages.joinToString("").contains("kift-xctest://ShowcaseEngineTests/testCreateDefaultSnapshot"))

        // Allow CoreSimulator containermanagerd to settle before invoking a second xcodebuild test pass.
        runCmd(listOf("/usr/bin/xcrun", "simctl", "terminate", simulator.udid, BUNDLE_ID), timeoutSec = 10L)
        Thread.sleep(2_000L)

        // 2. Run a single test method using the exact specifier emitted by XcodeTestSourceDetector gutter.
        val singleArgs = XcodeTestRunProfileState.buildXcodeTestArgs(
            entry = workspaceEntry,
            scheme = SCHEME,
            configuration = "Debug",
            destinationUdid = simulator.udid,
            onlyTesting = listOf("KiftShowcaseTests/ShowcaseEngineTests/testCreateDefaultSnapshot"),
            skipTesting = emptyList(),
            extraArgs = emptyList(),
            testPlan = ""
        ).dropLast(1) + "test-without-building"
        val singleRes = runCmd(
            listOf(xcodebuildPath) + singleArgs,
            workDir = workspaceEntry.parent,
            env = mapOf("KIFT_SKIP_GRADLE_FRAMEWORK" to "1"),
            timeoutSec = 120L
        )
        assertEquals("xcodebuild single test failed:\n${singleRes.tail()}", 0, singleRes.exitCode)
        val singleParser = XcodeTestOutputParser { }
        (singleRes.stdout + "\n" + singleRes.stderr).lines().forEach(singleParser::acceptLine)
        singleParser.finish()
        assertEquals(1, singleParser.passedCount)
        assertEquals(0, singleParser.failedCount)
    }

    // ---- Helpers ----

    private fun findLineOneBased(file: Path, marker: String): Int {
        val idx = Files.readAllLines(file).indexOfFirst { marker in it }
        assertTrue("Marker `$marker` not found in $file", idx >= 0)
        return idx + 1
    }

    private fun assertBreakpointRegistered(resp: JsonObject, label: String) {
        val bps = resp.getAsJsonArray("breakpoints")
        assertNotNull("$label: missing breakpoints array", bps)
        assertTrue("$label: empty breakpoints array", bps.size() > 0)
        val bp0 = bps.get(0).asJsonObject
        assertTrue("$label missing breakpoint id: $bp0", (bp0.get("id")?.asInt ?: 0) > 0)
    }

    private fun waitForBreakpointStop(queue: LinkedBlockingQueue<JsonObject>, timeoutSec: Long): JsonObject {
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100L)
            val ev = queue.poll(remaining, TimeUnit.MILLISECONDS)
                ?: throw AssertionError("Timed out waiting for DAP stopped(breakpoint) event")
            val reason = ev.get("reason")?.asString.orEmpty()
            if (reason == "breakpoint") return ev
        }
        throw AssertionError("Timed out waiting for DAP stopped(breakpoint) event")
    }

    private fun topFrame(client: DapClient, threadId: Int): JsonObject {
        val resp = client.sendRequest(
            "stackTrace",
            mapOf("threadId" to threadId, "startFrame" to 0, "levels" to 5)
        ).get(10, TimeUnit.SECONDS)
        val frames = resp.getAsJsonArray("stackFrames")
        assertTrue("Expected non-empty stackFrames", frames != null && frames.size() > 0)
        return frames.get(0).asJsonObject
    }

    private fun readLocals(client: DapClient, frameId: Int): Map<String, JsonObject> {
        val scopesResp = client.sendRequest("scopes", mapOf("frameId" to frameId)).get(10, TimeUnit.SECONDS)
        val scopes = scopesResp.getAsJsonArray("scopes") ?: JsonArray()
        val result = LinkedHashMap<String, JsonObject>()
        for (el in scopes) {
            val scope = el.asJsonObject
            if (scope.get("expensive")?.asBoolean == true) continue
            val ref = scope.get("variablesReference")?.asInt ?: 0
            if (ref <= 0) continue
            val varsResp = client.sendRequest("variables", mapOf("variablesReference" to ref)).get(10, TimeUnit.SECONDS)
            val arr = varsResp.getAsJsonArray("variables") ?: continue
            for (v in arr) {
                val obj = v.asJsonObject
                val name = obj.get("name")?.asString ?: continue
                result.putIfAbsent(name, obj)
            }
        }
        return result
    }

    private fun openLspFile(stdin: OutputStream, file: Path, langId: String) {
        val text = Files.readString(file)
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "")
        sendLsp(
            stdin,
            """{"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"${file.toUri()}","languageId":"$langId","version":1,"text":"$text"}}}"""
        )
    }

    private fun sendLsp(out: OutputStream, json: String) {
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        out.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun readLspResponse(stdin: OutputStream, input: InputStream, id: Int): JsonObject {
        while (true) {
            val msg = readLspMessage(input)
            if (msg.has("method") && msg.has("id")) {
                val reqId = msg.get("id")
                sendLsp(stdin, """{"jsonrpc":"2.0","id":$reqId,"result":null}""")
                continue
            }
            if (msg.has("id") && msg.get("id").isJsonPrimitive && msg.get("id").asInt == id) {
                return msg
            }
        }
    }

    private fun readLspMessage(input: InputStream): JsonObject {
        var contentLength = -1
        while (true) {
            val line = readHeaderLine(input)
            if (line.isEmpty()) break
            if (line.lowercase().startsWith("content-length:")) {
                contentLength = line.substringAfter(':').trim().toInt()
            }
        }
        val body = ByteArray(contentLength)
        var off = 0
        while (off < contentLength) {
            val n = input.read(body, off, contentLength - off)
            if (n < 0) throw IllegalStateException("Unexpected EOF from sourcekit-lsp")
            off += n
        }
        return JsonParser.parseString(String(body, StandardCharsets.UTF_8)).asJsonObject
    }

    private fun readHeaderLine(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IllegalStateException("Unexpected EOF reading LSP header")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString(StandardCharsets.UTF_8)
    }
}
