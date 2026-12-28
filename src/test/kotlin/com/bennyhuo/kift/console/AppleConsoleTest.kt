package com.bennyhuo.kift.console

import com.bennyhuo.kift.run.XcodeAppRunProfileState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleConsoleTest {

    @Test
    fun parsesUserSampleNsLogLinesIncludingEmbeddedLevelAndSourceTags() {
        val line1 = "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] LookinServer - Searching port to listen..."
        val entry1 = AppleLogParser.parseStdioLine(line1, isErrorStream = true, arrivalMs = 1_000L)
        assertEquals(AppleLogOrigin.NSLOG, entry1.origin)
        assertEquals("2026-12-24 11:44:49.513", entry1.timestampFull)
        assertEquals("11:44:49.513", entry1.timestampShort)
        assertEquals("KiftShowcaseApp", entry1.processName)
        assertEquals(75254, entry1.pid)
        assertEquals("25969290", entry1.tid)
        // NSLog writes to stderr; plain NSLog must NOT be promoted to ERROR.
        assertEquals(AppleLogLevel.DEFAULT, entry1.level)
        assertNull(entry1.source)
        assertEquals("LookinServer - Searching port to listen...", entry1.message)

        val line3 = "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] [I] <MMKV_OSX.cpp:116::setIsInBackground> g_isInBackground:0"
        val entry3 = AppleLogParser.parseStdioLine(line3, isErrorStream = true, arrivalMs = 1_000L)
        assertEquals(AppleLogLevel.INFO, entry3.level)
        val source3 = entry3.source
        assertNotNull(source3)
        assertEquals("MMKV_OSX.cpp", source3!!.fileName)
        assertEquals(116, source3.line)
        assertEquals("setIsInBackground", source3.symbol)
        assertEquals("g_isInBackground:0", entry3.message)

        val line4 = "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] [I] <libMMKV.mm:266::+[MMKV didBecomeActive]> isInBackground:0"
        val entry4 = AppleLogParser.parseStdioLine(line4, isErrorStream = true, arrivalMs = 1_000L)
        assertEquals(AppleLogLevel.INFO, entry4.level)
        val source4 = entry4.source
        assertNotNull(source4)
        assertEquals("libMMKV.mm", source4!!.fileName)
        assertEquals(266, source4.line)
        assertEquals("+[MMKV didBecomeActive]", source4.symbol)
        assertEquals("isInBackground:0", entry4.message)
    }

    @Test
    fun parsesStderrNonNsLogFatalMarkersAnsiCodesAndBracketSources() {
        val fatalNsLog = AppleLogParser.parseStdioLine(
            "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] *** Terminating app due to uncaught exception",
            isErrorStream = true
        )
        assertEquals(AppleLogLevel.FAULT, fatalNsLog.level)

        val rawStderr = AppleLogParser.parseStdioLine(
            "\u001B[31m[ContentView.swift:42] unexpected nil\u001B[0m\r\n",
            isErrorStream = true
        )
        assertEquals(AppleLogOrigin.STDERR, rawStderr.origin)
        assertEquals(AppleLogLevel.ERROR, rawStderr.level)
        assertEquals("ContentView.swift", rawStderr.source?.fileName)
        assertEquals(42, rawStderr.source?.line)
        assertEquals("unexpected nil", rawStderr.message)

        val stderrWarn = AppleLogParser.parseStdioLine("warning: missing dSYM", isErrorStream = true)
        assertEquals(AppleLogLevel.WARNING, stderrWarn.level)
    }

    @Test
    fun parsesUnifiedLogNdjsonAndClassifiesAppleSystemNoise() {
        // Non-JSON banner and activity events must be ignored.
        assertNull(AppleLogParser.parseUnifiedLogJson("Filtering the log data using \"type == 1024\""))
        assertNull(AppleLogParser.parseUnifiedLogJson("""{"eventType":"activityCreateEvent","eventMessage":"ignored"}"""))

        val appleSystemJson = """
            {
              "timestamp": "2026-12-24 12:14:35.004984+0800",
              "processID": 75254,
              "threadID": 25969290,
              "messageType": "Default",
              "subsystem": "com.apple.xpc",
              "category": "connection",
              "processImagePath": "/tmp/KiftShowcaseApp.app/KiftShowcaseApp",
              "senderImagePath": "/usr/lib/system/libxpc.dylib",
              "eventMessage": "activating connection",
              "eventType": "logEvent"
            }
        """.trimIndent()
        val sysEntry = AppleLogParser.parseUnifiedLogJson(appleSystemJson)
        assertNotNull(sysEntry)
        assertEquals(AppleLogOrigin.OSLOG, sysEntry!!.origin)
        assertEquals("2026-12-24 12:14:35.004", sysEntry.timestampFull)
        assertEquals("12:14:35.004", sysEntry.timestampShort)
        assertEquals("KiftShowcaseApp", sysEntry.processName)
        assertEquals("libxpc.dylib", sysEntry.library)
        assertEquals("com.apple.xpc", sysEntry.subsystem)
        assertEquals("connection", sysEntry.category)
        assertEquals(AppleLogLevel.DEFAULT, sysEntry.level)
        assertTrue(sysEntry.isAppleSystemLog)

        // Apple system ERROR/FAULT must NEVER be hidden as system noise.
        val appleErrorJson = appleSystemJson.replace("\"Default\"", "\"Error\"")
        val sysErrEntry = AppleLogParser.parseUnifiedLogJson(appleErrorJson)!!
        assertEquals(AppleLogLevel.ERROR, sysErrEntry.level)
        assertFalse(sysErrEntry.isAppleSystemLog)

        // App os.Logger subsystem is NOT system noise.
        val appLoggerJson = appleSystemJson
            .replace("com.apple.xpc", "com.bennyhuo.kift.showcase")
            .replace("connection", "Render")
            .replace("\"Default\"", "\"Info\"")
        val appEntry = AppleLogParser.parseUnifiedLogJson(appLoggerJson)!!
        assertEquals(AppleLogLevel.INFO, appEntry.level)
        assertEquals("com.bennyhuo.kift.showcase", appEntry.subsystem)
        assertEquals("Render", appEntry.category)
        assertFalse(appEntry.isAppleSystemLog)
    }

    @Test
    fun deduplicatesNsLogAcrossStderrAndBlankSubsystemOsLogOnly() {
        val dedup = AppleLogDeduplicator(windowMs = 2_500L)
        val ns = AppleLogParser.parseStdioLine(
            "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] LookinServer - Searching port to listen...",
            isErrorStream = true,
            arrivalMs = 1_000L
        )
        val osMirror = AppleLogParser.parseUnifiedLogJson(
            """{"eventType":"logEvent","messageType":"Default","subsystem":"","category":"","eventMessage":"LookinServer - Searching port to listen..."}""",
            arrivalMs = 1_150L
        )!!
        assertFalse(dedup.shouldDrop(ns))
        assertTrue(dedup.shouldDrop(osMirror))

        // Reverse arrival order (OSLog arrives slightly before stderr NSLog).
        val osFirst = AppleLogParser.parseUnifiedLogJson(
            """{"eventType":"logEvent","messageType":"Default","subsystem":"","category":"","eventMessage":"Reverse order msg"}""",
            arrivalMs = 2_000L
        )!!
        val nsSecond = AppleLogParser.parseStdioLine(
            "2026-12-24 11:44:50.513 KiftShowcaseApp[75254:25969290] Reverse order msg",
            isErrorStream = true,
            arrivalMs = 2_200L
        )
        assertFalse(dedup.shouldDrop(osFirst))
        assertTrue(dedup.shouldDrop(nsSecond))

        // Outside the dedup window, identical log lines are kept.
        val laterNs = ns.copy(arrivalMs = 10_000L)
        assertFalse(dedup.shouldDrop(laterNs))

        // Genuine os.Logger message with non-empty subsystem is NEVER suppressed.
        val structured = AppleLogParser.parseUnifiedLogJson(
            """{"eventType":"logEvent","messageType":"Info","subsystem":"com.bennyhuo.kift.showcase","category":"Render","eventMessage":"Reverse order msg"}""",
            arrivalMs = 2_250L
        )!!
        assertFalse(dedup.shouldDrop(structured))
    }

    @Test
    fun filtersByLevelInclusionExclusionFieldPrefixesAndAppleSystemToggle() {
        val settingsHideSys = AppleConsoleSettings(hideAppleSystemLogs = true)
        val settingsShowSys = AppleConsoleSettings(hideAppleSystemLogs = false)

        val mmkv = AppleLogParser.parseStdioLine(
            "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] [I] <MMKV_OSX.cpp:116::setIsInBackground> g_isInBackground:0",
            isErrorStream = true
        )
        val lookin = AppleLogParser.parseStdioLine(
            "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] LookinServer - Connected successfully on 127.0.0.1:47175",
            isErrorStream = true
        )
        val renderErr = AppleLogParser.parseUnifiedLogJson(
            """{"eventType":"logEvent","messageType":"Error","subsystem":"com.bennyhuo.kift.showcase","category":"Render","senderImagePath":"/Frameworks/KiftShowcase","eventMessage":"Frame dropped"}"""
        )!!
        val appleSys = AppleLogParser.parseUnifiedLogJson(
            """{"eventType":"logEvent","messageType":"Info","subsystem":"com.apple.UIKit","category":"View","eventMessage":"layout pass"}"""
        )!!
        val systemLine = AppleLogParser.parseStdioLine("Launching com.demo.app...", isErrorStream = false, isSystem = true)

        // Hide Apple system logs toggle.
        assertFalse(AppleLogFilter().matches(appleSys, settingsHideSys))
        assertTrue(AppleLogFilter().matches(appleSys, settingsShowSys))

        // Negative exclusion `-MMKV -LookinServer`.
        val excludeFilter = AppleLogFilter(query = "-MMKV -LookinServer")
        assertFalse(excludeFilter.matches(mmkv, settingsHideSys))
        assertFalse(excludeFilter.matches(lookin, settingsHideSys))
        assertTrue(excludeFilter.matches(renderErr, settingsHideSys))

        // Field-prefixed queries.
        assertTrue(AppleLogFilter(query = "subsystem:kift.showcase category:render").matches(renderErr, settingsHideSys))
        assertFalse(AppleLogFilter(query = "subsystem:kift.showcase -category:render").matches(renderErr, settingsHideSys))
        assertTrue(AppleLogFilter(query = "source:MMKV_OSX.cpp").matches(mmkv, settingsHideSys))
        assertTrue(AppleLogFilter(query = "library:KiftShowcase").matches(renderErr, settingsHideSys))
        assertTrue(AppleLogFilter(query = "\"Connected successfully\"").matches(lookin, settingsHideSys))

        // Minimum level filter still passes IDE SYSTEM lifecycle lines.
        val errFilter = AppleLogFilter(minLevel = AppleLogLevel.ERROR)
        assertFalse(errFilter.matches(mmkv, settingsHideSys))
        assertTrue(errFilter.matches(renderErr, settingsHideSys))
        assertTrue(errFilter.matches(systemLine, settingsHideSys))
    }

    @Test
    fun formatsEntriesAccordingToMetadataSettingsAndEmitsSourceLinks() {
        val mmkv = AppleLogParser.parseStdioLine(
            "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] [I] <MMKV_OSX.cpp:116::setIsInBackground> g_isInBackground:0",
            isErrorStream = true
        )

        // Default Xcode-aligned compact mode.
        val defaultText = AppleLogFormatter.formatPlainText(mmkv, AppleConsoleSettings())
        assertEquals("11:44:49.513 [I] MMKV_OSX.cpp:116 g_isInBackground:0\n", defaultText)

        // Minimal message-only mode.
        val minimal = AppleConsoleSettings(
            timestampMode = AppleTimestampMode.HIDDEN,
            showProcess = false,
            showPidTid = false,
            showLevel = false,
            showSource = false
        )
        assertEquals("g_isInBackground:0\n", AppleLogFormatter.formatPlainText(mmkv, minimal))

        // Full metadata mode.
        val full = AppleConsoleSettings(
            timestampMode = AppleTimestampMode.FULL,
            showProcess = true,
            showPidTid = true,
            showLevel = true,
            showSource = true,
            showSourceSymbol = true
        )
        assertEquals(
            "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] [I] MMKV_OSX.cpp:116::setIsInBackground g_isInBackground:0\n",
            AppleLogFormatter.formatPlainText(mmkv, full)
        )

        // Clickable source link segment is emitted for both structured source and inline file:line mentions.
        val segments = AppleLogFormatter.format(mmkv, AppleConsoleSettings())
        val linkSeg = segments.firstOrNull { it.sourceLink != null }
        assertNotNull(linkSeg)
        val linkSrc = linkSeg!!.sourceLink!!
        assertEquals("MMKV_OSX.cpp", linkSrc.fileName)
        assertEquals(116, linkSrc.line)

        val inline = AppleLogParser.parseStdioLine("Assertion failed at ContentView.swift:88 in body", isErrorStream = false)
        val inlineLinks = AppleLogFormatter.format(inline, minimal).mapNotNull { it.sourceLink }
        assertEquals(1, inlineLinks.size)
        assertEquals("ContentView.swift", inlineLinks.first().fileName)
        assertEquals(88, inlineLinks.first().line)
    }

    @Test
    fun buildsUnifiedLogStreamArgsAndExtractsLaunchedPid() {
        val byPid = AppleUnifiedLogStreamer.buildLogStreamArgs("SIM-UDID", pid = 75254, processName = "KiftShowcaseApp")
        assertNotNull(byPid)
        assertEquals("processID == 75254", byPid!!.last())

        val byName = AppleUnifiedLogStreamer.buildLogStreamArgs("SIM-UDID", pid = null, processName = "KiftShowcaseApp")
        assertNotNull(byName)
        assertEquals("process == \"KiftShowcaseApp\"", byName!!.last())

        assertNull(AppleUnifiedLogStreamer.buildLogStreamArgs("", pid = 1, processName = "App"))
        assertNull(AppleUnifiedLogStreamer.buildLogStreamArgs("SIM-UDID", pid = null, processName = null))

        assertEquals(75254, XcodeAppRunProfileState.extractLaunchedPid("com.bennyhuo.kift.showcase: 75254\n", "com.bennyhuo.kift.showcase"))
        assertEquals(
            75254,
            XcodeAppRunProfileState.extractLaunchedPid(
                "2026-12-24 11:44:49.513 KiftShowcaseApp[75254:25969290] LookinServer",
                "com.bennyhuo.kift.showcase"
            )
        )
    }
}
