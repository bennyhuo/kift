package com.bennyhuo.kift.explorer

import com.bennyhuo.kift.run.AppleDeviceService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class AppleDeviceExplorerTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun detectsAndDecodesBinaryPropertyListsWithPlutil() {
        val root = temp.root.toPath().toRealPath()
        val xmlPlist = root.resolve("Prefs.plist")
        Files.writeString(
            xmlPlist,
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
              <key>KiftTheme</key>
              <string>Dark</string>
              <key>LaunchCount</key>
              <integer>42</integer>
            </dict>
            </plist>
            """.trimIndent()
        )
        assertFalse(BinaryPlistDecoder.isBinaryPlist(xmlPlist))
        Assume.assumeTrue("macOS /usr/bin/plutil is required", Files.isExecutable(Path.of("/usr/bin/plutil")))

        val binaryPlist = root.resolve("PrefsBinary.plist")
        val conv = ProcessBuilder("/usr/bin/plutil", "-convert", "binary1", "-o", binaryPlist.toString(), xmlPlist.toString())
            .start()
        assertTrue(conv.waitFor(5, TimeUnit.SECONDS))
        assertEquals(0, conv.exitValue())

        assertTrue(BinaryPlistDecoder.isBinaryPlist(binaryPlist))
        val decoded = BinaryPlistDecoder.decodeToXml(binaryPlist).getOrThrow()
        assertTrue(decoded.contains("<key>KiftTheme</key>"))
        assertTrue(decoded.contains("<string>Dark</string>"))
        assertTrue(decoded.contains("<integer>42</integer>"))
    }

    @Test
    fun parsesSimctlAndDevicectlAppAndFileJsonPayloads() {
        val simJson = """
            {
              "com.apple.mobilesafari": {
                "ApplicationType": "System",
                "CFBundleDisplayName": "Safari",
                "CFBundleIdentifier": "com.apple.mobilesafari",
                "CFBundleShortVersionString": "18.0",
                "DataContainer": "file:///tmp/sim/SafariData/"
              },
              "com.bennyhuo.demo": {
                "ApplicationType": "User",
                "CFBundleDisplayName": "DemoApp",
                "CFBundleIdentifier": "com.bennyhuo.demo",
                "CFBundleShortVersionString": "1.2.3",
                "DataContainer": "file:///tmp/sim/DemoData/",
                "Path": "file:///tmp/sim/DemoApp.app"
              }
            }
        """.trimIndent()
        val simApps = AppleDeviceFileSystem.parseSimctlAppsJson(simJson)
        assertEquals(2, simApps.size)
        // User apps sort before system apps.
        assertEquals("com.bennyhuo.demo", simApps[0].bundleId)
        assertFalse(simApps[0].isSystemApp)
        assertEquals(Path.of("/tmp/sim/DemoData"), simApps[0].dataContainerPath)
        assertTrue(simApps[1].isSystemApp)

        val devJson = """
            {
              "result": {
                "apps": [
                  { "bundleIdentifier": "com.apple.camera", "name": "Camera", "version": "1.0", "builtIn": true },
                  { "bundleIdentifier": "com.bennyhuo.demo", "name": "DemoApp", "version": "2.0", "builtIn": false }
                ]
              }
            }
        """.trimIndent()
        val devApps = AppleDeviceFileSystem.parseDevicectlAppsJson(devJson)
        assertEquals(listOf("com.bennyhuo.demo", "com.apple.camera"), devApps.map { it.bundleId })

        val filesJson = """
            {
              "result": {
                "files": [
                  { "name": "prefs.plist", "resources": { "isDirectory": false, "fileSize": 2048, "lastModDate": "2026-12-24T10:00:00Z" } },
                  { "name": "Documents", "resources": { "isDirectory": true, "fileSize": 0 } }
                ]
              }
            }
        """.trimIndent()
        val entries = AppleDeviceFileSystem.parseDevicectlFilesJson(filesJson, "Library")
        assertEquals(2, entries.size)
        assertTrue(entries[0].isDirectory)
        assertEquals("Library/Documents", entries[0].relativePath)
        assertEquals("Library/prefs.plist", entries[1].relativePath)
        assertEquals(2048L, entries[1].sizeBytes)
        assertEquals("2.0 KB", AppleDeviceFileSystem.formatFileSize(2048L))
    }

    @Test
    fun listsUploadsCreatesAndDeletesInsideSimulatorContainer() {
        val container = Files.createDirectories(temp.root.toPath().toRealPath().resolve("Container"))
        Files.createDirectories(container.resolve("Documents"))
        val existingFile = Files.writeString(container.resolve("Documents/notes.txt"), "hello", StandardCharsets.UTF_8)

        val sim = AppleDeviceService.AppleDevice(
            kind = AppleDeviceService.Kind.SIMULATOR,
            udid = "SIM-1",
            coreDeviceId = "",
            name = "iPhone 18 Pro",
            platform = "iOS",
            osVersion = "26.0",
            state = "Booted"
        )
        val app = AppleDeviceFileSystem.InstalledApp(
            bundleId = "com.bennyhuo.demo",
            displayName = "Demo",
            version = "1.0",
            isSystemApp = false,
            dataContainerPath = container,
            bundlePath = null
        )

        val topEntries = AppleDeviceFileSystem.listDirectory(sim, app, "").getOrThrow()
        assertEquals(listOf("Documents"), topEntries.map { it.name })

        // Create folder & upload file.
        AppleDeviceFileSystem.createDirectory(sim, app, "Documents", "Cache").getOrThrow()
        val localSrc = Files.writeString(temp.root.toPath().resolve("upload.json"), "{\"ok\":true}")
        AppleDeviceFileSystem.uploadFile(sim, app, "Documents/Cache", localSrc).getOrThrow()

        val cacheEntries = AppleDeviceFileSystem.listDirectory(sim, app, "Documents/Cache").getOrThrow()
        assertEquals(listOf("upload.json"), cacheEntries.map { it.name })

        // Delete uploaded file and confirm original file untouched.
        AppleDeviceFileSystem.deleteEntry(sim, app, cacheEntries.first()).getOrThrow()
        assertTrue(AppleDeviceFileSystem.listDirectory(sim, app, "Documents/Cache").getOrThrow().isEmpty())
        assertTrue(Files.isRegularFile(existingFile))
    }
}
