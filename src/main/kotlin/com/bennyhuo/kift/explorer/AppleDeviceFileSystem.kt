package com.bennyhuo.kift.explorer

import com.bennyhuo.kift.run.AppleDeviceService
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Unified backend for browsing and manipulating iOS app sandboxes across both
 * iOS Simulators (`xcrun simctl` + direct filesystem) and connected iOS 17+ physical devices
 * (`xcrun devicectl device info apps/files` + `device copy`).
 */
object AppleDeviceFileSystem {
    data class InstalledApp(
        val bundleId: String,
        val displayName: String,
        val version: String,
        val isSystemApp: Boolean,
        val dataContainerPath: Path?,
        val bundlePath: Path?
    ) {
        val label: String
            get() = if (displayName.isNotBlank() && !displayName.equals(bundleId, ignoreCase = true)) {
                "$displayName ($bundleId)"
            } else {
                bundleId
            }
    }

    data class DeviceFileEntry(
        val name: String,
        val relativePath: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val modifiedEpochMs: Long,
        val localPath: Path?
    )

    fun listInstalledApps(device: AppleDeviceService.AppleDevice): Result<List<InstalledApp>> =
        if (device.isPhysical) listPhysicalDeviceApps(device) else listSimulatorApps(device)

    fun listDirectory(
        device: AppleDeviceService.AppleDevice,
        app: InstalledApp,
        relativePath: String
    ): Result<List<DeviceFileEntry>> {
        if (!device.isPhysical) {
            val container = app.dataContainerPath
                ?: return Result.failure(IOException("App data container path is unavailable for ${app.bundleId}."))
            val targetDir = if (relativePath.isBlank()) container else container.resolve(relativePath).normalize()
            if (!targetDir.startsWith(container) || !Files.isDirectory(targetDir)) {
                return Result.success(emptyList())
            }
            return try {
                val entries = mutableListOf<DeviceFileEntry>()
                Files.list(targetDir).use { stream ->
                    for (child in stream) {
                        val name = child.fileName?.toString() ?: continue
                        val isDir = Files.isDirectory(child)
                        val size = if (isDir) 0L else runCatching { Files.size(child) }.getOrDefault(0L)
                        val mtime = runCatching { Files.getLastModifiedTime(child).toMillis() }.getOrDefault(0L)
                        val rel = if (relativePath.isBlank()) name else "$relativePath/$name"
                        entries.add(DeviceFileEntry(name, rel, isDir, size, mtime, child))
                    }
                }
                Result.success(sortEntries(entries))
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
        return listPhysicalDeviceDirectory(device, app.bundleId, relativePath)
    }

    /**
     * Resolves a file to a local path on macOS so it can be opened in the IDE editor or saved.
     * Simulator files are returned in place; physical device files are copied via `devicectl`
     * into a temporary cache directory.
     */
    fun materializeToLocal(
        device: AppleDeviceService.AppleDevice,
        app: InstalledApp,
        entry: DeviceFileEntry,
        cacheRoot: Path
    ): Result<Path> {
        if (!device.isPhysical && entry.localPath != null && Files.isRegularFile(entry.localPath)) {
            return Result.success(entry.localPath)
        }
        return try {
            val safeSubdir = cacheRoot
                .resolve(device.udid.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                .resolve(app.bundleId.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            val dest = safeSubdir.resolve(entry.relativePath).normalize()
            Files.createDirectories(dest.parent)
            val res = runCommand(
                listOf(
                    "/usr/bin/xcrun", "devicectl", "device", "copy", "from",
                    "--device", device.devicectlIdentifier,
                    "--domain-type", "appDataContainer",
                    "--domain-identifier", app.bundleId,
                    "--source", entry.relativePath,
                    "--destination", dest.toString()
                ),
                timeoutSeconds = 30L
            )
            if (res.exitCode != 0 || !Files.isRegularFile(dest)) {
                Result.failure(IOException(res.output.ifBlank { "Failed to copy ${entry.relativePath} from device." }))
            } else {
                Result.success(dest)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun uploadFile(
        device: AppleDeviceService.AppleDevice,
        app: InstalledApp,
        targetDirRelativePath: String,
        sourceFile: Path
    ): Result<Unit> {
        if (!Files.isRegularFile(sourceFile)) {
            return Result.failure(IOException("Source file does not exist: $sourceFile"))
        }
        val fileName = sourceFile.fileName?.toString()
            ?: return Result.failure(IOException("Invalid source filename."))
        if (!device.isPhysical) {
            val container = app.dataContainerPath
                ?: return Result.failure(IOException("Unavailable simulator data container."))
            val destDir = if (targetDirRelativePath.isBlank()) container else container.resolve(targetDirRelativePath).normalize()
            if (!destDir.startsWith(container)) {
                return Result.failure(IOException("Target path escapes app container."))
            }
            return try {
                Files.createDirectories(destDir)
                Files.copy(sourceFile, destDir.resolve(fileName), StandardCopyOption.REPLACE_EXISTING)
                Result.success(Unit)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
        val destRel = if (targetDirRelativePath.isBlank()) fileName else "$targetDirRelativePath/$fileName"
        val res = runCommand(
            listOf(
                "/usr/bin/xcrun", "devicectl", "device", "copy", "to",
                "--device", device.devicectlIdentifier,
                "--domain-type", "appDataContainer",
                "--domain-identifier", app.bundleId,
                "--source", sourceFile.toString(),
                "--destination", destRel
            ),
            timeoutSeconds = 30L
        )
        return if (res.exitCode == 0) Result.success(Unit)
        else Result.failure(IOException(res.output.ifBlank { "devicectl upload failed." }))
    }

    fun createDirectory(
        device: AppleDeviceService.AppleDevice,
        app: InstalledApp,
        parentRelativePath: String,
        folderName: String
    ): Result<Unit> {
        if (device.isPhysical) {
            return Result.failure(UnsupportedOperationException("Creating empty directories is supported on iOS Simulators."))
        }
        val container = app.dataContainerPath
            ?: return Result.failure(IOException("Unavailable simulator data container."))
        val baseDir = if (parentRelativePath.isBlank()) container else container.resolve(parentRelativePath).normalize()
        val newDir = baseDir.resolve(folderName).normalize()
        if (!newDir.startsWith(container)) {
            return Result.failure(IOException("Invalid folder name."))
        }
        return try {
            Files.createDirectories(newDir)
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun deleteEntry(
        device: AppleDeviceService.AppleDevice,
        app: InstalledApp,
        entry: DeviceFileEntry
    ): Result<Unit> {
        if (!device.isPhysical) {
            val container = app.dataContainerPath
                ?: return Result.failure(IOException("Unavailable simulator data container."))
            val target = entry.localPath ?: container.resolve(entry.relativePath).normalize()
            if (!target.startsWith(container) || target == container) {
                return Result.failure(IOException("Refusing to delete outside app container."))
            }
            return try {
                if (Files.isDirectory(target)) {
                    Files.walk(target).use { walk ->
                        walk.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                    }
                } else {
                    Files.deleteIfExists(target)
                }
                Result.success(Unit)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
        val res = runCommand(
            listOf(
                "/usr/bin/xcrun", "devicectl", "device", "file", "remove",
                "--device", device.devicectlIdentifier,
                "--domain-type", "appDataContainer",
                "--domain-identifier", app.bundleId,
                entry.relativePath
            ),
            timeoutSeconds = 20L
        )
        return if (res.exitCode == 0) Result.success(Unit)
        else Result.failure(IOException(res.output.ifBlank { "Failed to remove ${entry.relativePath}." }))
    }

    fun takeSimulatorScreenshot(device: AppleDeviceService.AppleDevice, destPng: Path): Result<Path> {
        if (device.isPhysical) {
            return Result.failure(UnsupportedOperationException("Screenshots via simctl require a booted iOS Simulator."))
        }
        Files.createDirectories(destPng.parent)
        val res = runCommand(
            listOf("/usr/bin/xcrun", "simctl", "io", device.udid, "screenshot", destPng.toString()),
            timeoutSeconds = 15L
        )
        return if (res.exitCode == 0 && Files.isRegularFile(destPng)) Result.success(destPng)
        else Result.failure(IOException(res.output.ifBlank { "simctl screenshot failed." }))
    }

    fun openSimulatorUrl(device: AppleDeviceService.AppleDevice, url: String): Result<Unit> {
        if (device.isPhysical) {
            return Result.failure(UnsupportedOperationException("Opening URLs via simctl requires a booted iOS Simulator."))
        }
        val res = runCommand(
            listOf("/usr/bin/xcrun", "simctl", "openurl", device.udid, url),
            timeoutSeconds = 10L
        )
        return if (res.exitCode == 0) Result.success(Unit)
        else Result.failure(IOException(res.output.ifBlank { "simctl openurl failed." }))
    }

    fun setSimulatorAppearance(device: AppleDeviceService.AppleDevice, dark: Boolean): Result<Unit> {
        if (device.isPhysical) {
            return Result.failure(UnsupportedOperationException("Toggling appearance requires a booted iOS Simulator."))
        }
        val mode = if (dark) "dark" else "light"
        val res = runCommand(
            listOf("/usr/bin/xcrun", "simctl", "ui", device.udid, "appearance", mode),
            timeoutSeconds = 10L
        )
        return if (res.exitCode == 0) Result.success(Unit)
        else Result.failure(IOException(res.output.ifBlank { "simctl appearance toggle failed." }))
    }

    fun terminateApp(device: AppleDeviceService.AppleDevice, bundleId: String): Result<Unit> {
        if (device.isPhysical) {
            return Result.failure(UnsupportedOperationException("Terminate is currently supported on iOS Simulators."))
        }
        val res = runCommand(
            listOf("/usr/bin/xcrun", "simctl", "terminate", device.udid, bundleId),
            timeoutSeconds = 10L
        )
        return if (res.exitCode == 0) Result.success(Unit)
        else Result.failure(IOException(res.output.ifBlank { "simctl terminate failed." }))
    }

    fun revealInFinder(path: Path) {
        val args = if (Files.isDirectory(path)) {
            listOf("/usr/bin/open", path.toString())
        } else {
            listOf("/usr/bin/open", "-R", path.toString())
        }
        runCatching { ProcessBuilder(args).start() }
    }

    private fun listSimulatorApps(device: AppleDeviceService.AppleDevice): Result<List<InstalledApp>> {
        val listRes = runCommand(listOf("/usr/bin/xcrun", "simctl", "listapps", device.udid), timeoutSeconds = 15L)
        if (listRes.exitCode != 0) {
            return Result.failure(IOException(listRes.output.ifBlank { "simctl listapps failed (is simulator booted?)" }))
        }
        // `simctl listapps` emits an OpenStep ASCII plist; pipe through `plutil -convert json` for reliable parsing.
        val jsonText = convertPlistTextToJson(listRes.output)
            ?: return Result.failure(IOException("Failed to convert simctl listapps plist to JSON."))
        return Result.success(parseSimctlAppsJson(jsonText))
    }

    private fun listPhysicalDeviceApps(device: AppleDeviceService.AppleDevice): Result<List<InstalledApp>> {
        var tmp: Path? = null
        return try {
            tmp = Files.createTempFile("kift-devicectl-apps-", ".json")
            val res = runCommand(
                listOf(
                    "/usr/bin/xcrun", "devicectl", "device", "info", "apps",
                    "--device", device.devicectlIdentifier,
                    "--json-output", tmp.toString()
                ),
                timeoutSeconds = 20L
            )
            if (res.exitCode != 0 || !Files.isRegularFile(tmp)) {
                return Result.failure(IOException(res.output.ifBlank { "devicectl info apps failed." }))
            }
            val json = Files.readString(tmp, StandardCharsets.UTF_8)
            Result.success(parseDevicectlAppsJson(json))
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            tmp?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun listPhysicalDeviceDirectory(
        device: AppleDeviceService.AppleDevice,
        bundleId: String,
        relativePath: String
    ): Result<List<DeviceFileEntry>> {
        var tmp: Path? = null
        return try {
            tmp = Files.createTempFile("kift-devicectl-files-", ".json")
            val cmd = buildList {
                addAll(
                    listOf(
                        "/usr/bin/xcrun", "devicectl", "device", "info", "files",
                        "--device", device.devicectlIdentifier,
                        "--domain-type", "appDataContainer",
                        "--domain-identifier", bundleId
                    )
                )
                if (relativePath.isNotBlank()) {
                    add("--subdirectory")
                    add(relativePath)
                }
                add("--json-output")
                add(tmp.toString())
            }
            val res = runCommand(cmd, timeoutSeconds = 20L)
            if (res.exitCode != 0 || !Files.isRegularFile(tmp)) {
                return Result.failure(IOException(res.output.ifBlank { "devicectl info files failed." }))
            }
            val json = Files.readString(tmp, StandardCharsets.UTF_8)
            Result.success(parseDevicectlFilesJson(json, relativePath))
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            tmp?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    internal fun parseSimctlAppsJson(jsonText: String): List<InstalledApp> {
        val root = JsonParser.parseString(jsonText).asJsonObject
        val apps = mutableListOf<InstalledApp>()
        for ((key, value) in root.entrySet()) {
            val obj = value.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val bundleId = obj.str("CFBundleIdentifier")?.takeIf { it.isNotBlank() } ?: key
            val displayName = obj.str("CFBundleDisplayName")
                ?: obj.str("CFBundleName")
                ?: bundleId
            val version = obj.str("CFBundleShortVersionString") ?: obj.str("CFBundleVersion").orEmpty()
            val appType = obj.str("ApplicationType").orEmpty()
            val isSystem = appType.equals("System", ignoreCase = true) ||
                bundleId.startsWith("com.apple.", ignoreCase = true)
            val dataPath = parseFileUrlPath(obj.str("DataContainer"))
            val bundlePath = parseFileUrlPath(obj.str("Path"))
            apps.add(InstalledApp(bundleId, displayName, version, isSystem, dataPath, bundlePath))
        }
        return apps.sortedWith(
            compareBy<InstalledApp> { it.isSystemApp }
                .thenBy { it.displayName.lowercase(Locale.ROOT) }
                .thenBy { it.bundleId.lowercase(Locale.ROOT) }
        )
    }

    internal fun parseDevicectlAppsJson(jsonText: String): List<InstalledApp> {
        val root = JsonParser.parseString(jsonText).asJsonObject
        val appsArr = root.getAsJsonObject("result")?.getAsJsonArray("apps") ?: return emptyList()
        val apps = mutableListOf<InstalledApp>()
        for (el in appsArr) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val bundleId = obj.str("bundleIdentifier")?.takeIf { it.isNotBlank() } ?: continue
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: bundleId
            val version = obj.str("version").orEmpty()
            val builtIn = obj.bool("builtIn", false) || obj.bool("internal", false) ||
                bundleId.startsWith("com.apple.", ignoreCase = true)
            apps.add(InstalledApp(bundleId, name, version, builtIn, dataContainerPath = null, bundlePath = null))
        }
        return apps.sortedWith(
            compareBy<InstalledApp> { it.isSystemApp }
                .thenBy { it.displayName.lowercase(Locale.ROOT) }
                .thenBy { it.bundleId.lowercase(Locale.ROOT) }
        )
    }

    internal fun parseDevicectlFilesJson(jsonText: String, parentRelPath: String): List<DeviceFileEntry> {
        val root = JsonParser.parseString(jsonText).asJsonObject
        val filesArr = root.getAsJsonObject("result")?.getAsJsonArray("files") ?: return emptyList()
        val entries = mutableListOf<DeviceFileEntry>()
        for (el in filesArr) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: continue
            val resources = obj.getAsJsonObject("resources")
            val isDir = obj.bool("isDirectory", false) ||
                (resources?.bool("isDirectory", false) == true)
            val size = resources?.long("fileSize", 0L) ?: obj.long("fileSize", 0L)
            val mtimeStr = resources?.str("lastModDate") ?: obj.str("lastModDate")
            val mtime = mtimeStr?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
            val rel = if (parentRelPath.isBlank()) name else "$parentRelPath/$name"
            entries.add(DeviceFileEntry(name, rel, isDir, size, mtime, localPath = null))
        }
        return sortEntries(entries)
    }

    internal fun parseFileUrlPath(raw: String?): Path? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return try {
            if (trimmed.startsWith("file://")) {
                Path.of(URI(trimmed)).normalize()
            } else {
                Path.of(trimmed).normalize()
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.ROOT, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.ROOT, "%.1f MB", mb)
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0)
    }

    private fun sortEntries(entries: List<DeviceFileEntry>): List<DeviceFileEntry> =
        entries.sortedWith(
            compareBy<DeviceFileEntry> { !it.isDirectory }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )

    private fun convertPlistTextToJson(plistText: String): String? = try {
        val proc = ProcessBuilder("/usr/bin/plutil", "-convert", "json", "-o", "-", "-")
            .redirectErrorStream(false)
            .start()
        proc.outputStream.use { it.write(plistText.toByteArray(StandardCharsets.UTF_8)) }
        val json = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        if (proc.waitFor(10L, TimeUnit.SECONDS) && proc.exitValue() == 0) json else null
    } catch (_: Throwable) {
        null
    }

    private data class CmdResult(val exitCode: Int, val output: String)

    private fun runCommand(cmd: List<String>, timeoutSeconds: Long): CmdResult {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return CmdResult(124, "Timed out running ${cmd.joinToString(" ")}")
        }
        return CmdResult(proc.exitValue(), out.trim())
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString

    private fun JsonObject.bool(key: String, default: Boolean): Boolean =
        get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asBoolean ?: default

    private fun JsonObject.long(key: String, default: Long): Long =
        get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asLong ?: default
}
