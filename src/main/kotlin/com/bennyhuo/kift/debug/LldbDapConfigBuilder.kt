package com.bennyhuo.kift.debug

import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import com.bennyhuo.kift.run.AppleDeviceService
import com.intellij.openapi.application.PathManager
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale
import kotlin.streams.asSequence

/**
 * Pure configuration helpers for launching Xcode's `lldb-dap` server, discovering Kotlin/Native
 * `konan_lldb.py` formatters and `.dSYM` bundles, and constructing Simulator / CoreDevice attach
 * request payloads.
 */
object LldbDapConfigBuilder {
    private val VERSION_SEGMENT_REGEX = Regex("\\d+")
    private val FALLBACK_LLDB_DAP = Path.of("/Applications/Xcode.app/Contents/Developer/usr/bin/lldb-dap")
    internal const val BUNDLED_KOTLIN_LLDB_RESOURCE = "/lldb/kmp_kotlin_lldb.py"

    /**
     * Extracts the plugin's bundled zero-JIT `kmp_kotlin_lldb.py` formatter into [cacheDir] using
     * a content-hashed filename so updated plugin builds automatically invalidate stale copies.
     */
    fun extractBundledKotlinLldbScript(cacheDir: Path): Path? {
        val bytes = LldbDapConfigBuilder::class.java
            .getResourceAsStream(BUNDLED_KOTLIN_LLDB_RESOURCE)
            ?.use { it.readBytes() }
            ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val shortHash = digest.take(6).joinToString("") { "%02x".format(it) }
        val target = cacheDir.resolve("kmp_kotlin_lldb_$shortHash.py").toAbsolutePath().normalize()
        if (Files.isRegularFile(target)) return target
        return try {
            Files.createDirectories(cacheDir)
            Files.write(target, bytes)
            target
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Resolves the Kotlin/Native LLDB formatter script, preferring the bundled fast cached
     * formatter and falling back to a locally installed `~/.konan/.../tools/konan_lldb.py`.
     * Returns `(scriptPath, isBundled)`.
     */
    fun resolveKotlinLldbScript(
        cacheDir: Path? = null,
        konanHome: Path = Path.of(System.getProperty("user.home"), ".konan")
    ): Pair<Path?, Boolean> {
        val resolvedCacheDir = cacheDir ?: defaultFormatterCacheDir()
        if (resolvedCacheDir != null) {
            extractBundledKotlinLldbScript(resolvedCacheDir)?.let { return it to true }
        }
        return discoverKonanLldbScript(konanHome) to false
    }

    private fun defaultFormatterCacheDir(): Path? = try {
        Path.of(PathManager.getSystemPath(), "kift", "lldb")
    } catch (_: Throwable) {
        null
    }

    /**
     * Locates Xcode's official `lldb-dap` binary via `xcrun --find lldb-dap`, with a standard
     * Xcode.app fallback path when `xcrun` lookup fails.
     */
    fun findLldbDapTool(): Path? {
        CompileCommandsGenerator.findTool("lldb-dap")?.let { path ->
            val candidate = Path.of(path)
            if (Files.isExecutable(candidate)) return candidate
        }
        // Check the active developer dir before falling back to the default /Applications/Xcode.app path.
        CompileCommandsGenerator.activeDeveloperDir()
            ?.resolve("usr/bin/lldb-dap")
            ?.takeIf { Files.isExecutable(it) }
            ?.let { return it }
        return FALLBACK_LLDB_DAP.takeIf { Files.isExecutable(it) }
    }

    /**
     * Finds the newest locally cached `tools/konan_lldb.py` script under [konanHome] so Kotlin/Native
     * strings, collections, and object graphs format properly in LLDB without JetBrains' private
     * `lldb_formatters` bundle.
     */
    fun discoverKonanLldbScript(
        konanHome: Path = Path.of(System.getProperty("user.home"), ".konan")
    ): Path? {
        if (!Files.isDirectory(konanHome)) return null
        val hostArch = System.getProperty("os.arch").lowercase(Locale.ROOT)
        val preferArm64 = hostArch.contains("aarch64") || hostArch.contains("arm64")

        val candidates = try {
            Files.list(konanHome).use { stream ->
                stream.asSequence()
                    .filter { Files.isDirectory(it) }
                    .filter { it.fileName?.toString()?.startsWith("kotlin-native-prebuilt-") == true }
                    .mapNotNull { dir ->
                        val script = dir.resolve("tools/konan_lldb.py")
                        if (Files.isRegularFile(script)) dir to script else null
                    }
                    .toList()
            }
        } catch (_: IOException) {
            return null
        }

        if (candidates.isEmpty()) return null
        return candidates
            .sortedWith { (dirA, _), (dirB, _) ->
                val nameA = dirA.fileName?.toString().orEmpty()
                val nameB = dirB.fileName?.toString().orEmpty()
                val versionCmp = compareVersionTokensDesc(nameA, nameB)
                if (versionCmp != 0) return@sortedWith versionCmp

                val archScoreA = archPreferenceScore(nameA, preferArm64)
                val archScoreB = archPreferenceScore(nameB, preferArm64)
                if (archScoreA != archScoreB) return@sortedWith archScoreB.compareTo(archScoreA)

                nameB.compareTo(nameA)
            }
            .first()
            .second
            .toAbsolutePath()
            .normalize()
    }

    /**
     * Collects `(dwarfBinary, moduleBinary?)` pairs from `.dSYM` bundles adjacent to or inside [appPath].
     */
    fun discoverDsymSymbolPairs(appPath: Path): List<Pair<Path, Path?>> {
        val pairs = LinkedHashMap<Path, Path?>()
        val appDirName = appPath.fileName?.toString().orEmpty()
        val exeName = appDirName.removeSuffix(".app")
        val parentDir = appPath.parent

        // 1. App-level dSYM next to Foo.app (Foo.app.dSYM or Foo.dSYM).
        if (parentDir != null && exeName.isNotEmpty()) {
            val moduleExe = appPath.resolve(exeName).takeIf { Files.isRegularFile(it) }
            for (dsymName in listOf("$appDirName.dSYM", "$exeName.dSYM")) {
                collectDsymBinaries(parentDir.resolve(dsymName), moduleExe, pairs)
            }
        }

        // 2. Embedded framework dSYMs inside Foo.app/Frameworks/.
        val embeddedFrameworksDir = appPath.resolve("Frameworks")
        collectFrameworkDsyms(embeddedFrameworksDir, pairs)

        // 3. Sibling framework dSYMs in Xcode's Products/<Config>-iphone*/ directory.
        if (parentDir != null && parentDir != embeddedFrameworksDir) {
            collectFrameworkDsyms(parentDir, pairs)
        }

        return pairs.entries.map { it.key to it.value }
    }

    /**
     * Escapes and wraps [path] in double quotes for safe consumption in LLDB command lines.
     */
    fun formatLldbQuotedPath(path: Path): String {
        val raw = path.toString()
        val escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    /**
     * Builds `initCommands` executed before attaching to the target process.
     */
    fun buildInitCommands(konanLldbScript: Path?): List<String> = buildList {
        // Ensure breakpoints inside inlined Kotlin/Swift/C++ code stay active.
        add("settings set target.inline-breakpoint-strategy always")
        // Avoid probing missing CI `.pcm` paths baked into prebuilt XCFrameworks.
        add("settings set target.auto-import-clang-modules false")
        // Load DWARF debug info lazily for modules touched by breakpoints or frames.
        add("settings set symbols.load-on-demand true")
        // Skip slow Spotlight `DebugSymbols` lookups; local `.dSYM`s are added explicitly.
        add("settings set symbols.enable-external-lookup false")
        if (konanLldbScript != null) {
            add("command script import ${formatLldbQuotedPath(konanLldbScript)}")
        }
    }

    /**
     * Builds `postRunCommands` that register discovered `.dSYM` DWARF binaries with the attached target.
     */
    fun buildPostRunCommands(dsymPairs: List<Pair<Path, Path?>>): List<String> =
        dsymPairs.map { (dwarfFile, _) ->
            "target symbols add ${formatLldbQuotedPath(dwarfFile)}"
        }

    /**
     * Constructs the DAP `attach` request arguments for either an iOS Simulator process (direct PID
     * attach) or an iOS 17+ physical CoreDevice process (`device select` + `device process attach`).
     */
    fun buildAttachArguments(
        device: AppleDeviceService.AppleDevice,
        pid: Int,
        executablePath: String?,
        konanLldbScript: Path?,
        dsymPairs: List<Pair<Path, Path?>>
    ): Map<String, Any> = buildMap {
        put("stopOnEntry", false)
        put("initCommands", buildInitCommands(konanLldbScript))
        val postRun = buildPostRunCommands(dsymPairs)
        if (postRun.isNotEmpty()) {
            put("postRunCommands", postRun)
        }
        if (device.isPhysical) {
            // Do not pass host `program` alongside `attachCommands`, so LLDB lets CoreDevice create
            // the `remote-ios` target cleanly and local `.dSYM`s are added via `postRunCommands`.
            put(
                "attachCommands",
                listOf(
                    "device select ${device.devicectlIdentifier}",
                    "device process attach --pid $pid"
                )
            )
        } else {
            put("pid", pid)
            if (!executablePath.isNullOrBlank()) {
                put("program", executablePath)
            }
        }
    }

    private fun collectFrameworkDsyms(containerDir: Path, out: MutableMap<Path, Path?>) {
        if (!Files.isDirectory(containerDir)) return
        val entries = try {
            Files.list(containerDir).use { stream ->
                stream.asSequence().sortedBy { it.fileName?.toString().orEmpty() }.toList()
            }
        } catch (_: IOException) {
            return
        }
        for (entry in entries) {
            val name = entry.fileName?.toString().orEmpty()
            if (!name.endsWith(".framework.dSYM") || !Files.isDirectory(entry)) continue
            val fwBaseName = name.removeSuffix(".framework.dSYM")
            val moduleBinary = containerDir.resolve("$fwBaseName.framework/$fwBaseName")
                .takeIf { Files.isRegularFile(it) }
            collectDsymBinaries(entry, moduleBinary, out)
        }
    }

    private fun collectDsymBinaries(
        dsymBundle: Path,
        moduleBinary: Path?,
        out: MutableMap<Path, Path?>
    ) {
        val dwarfDir = dsymBundle.resolve("Contents/Resources/DWARF")
        if (!Files.isDirectory(dwarfDir)) return
        val dwarfFiles = try {
            Files.list(dwarfDir).use { stream ->
                stream.asSequence().filter { Files.isRegularFile(it) }.sortedBy { it.fileName?.toString().orEmpty() }.toList()
            }
        } catch (_: IOException) {
            return
        }
        for (dwarfFile in dwarfFiles) {
            val normalized = dwarfFile.toAbsolutePath().normalize()
            out.putIfAbsent(normalized, moduleBinary?.toAbsolutePath()?.normalize())
        }
    }

    private fun compareVersionTokensDesc(nameA: String, nameB: String): Int {
        val numsA = extractVersionNumbers(nameA)
        val numsB = extractVersionNumbers(nameB)
        val maxLen = maxOf(numsA.size, numsB.size)
        for (i in 0 until maxLen) {
            val a = numsA.getOrElse(i) { 0 }
            val b = numsB.getOrElse(i) { 0 }
            if (a != b) return b.compareTo(a)
        }
        return 0
    }

    private fun extractVersionNumbers(dirName: String): List<Int> {
        // Strip the platform/arch prefix before comparing version numbers (e.g., macos-aarch64-2.1.21-...).
        val versionPart = dirName.substringAfter("macos-aarch64-")
            .substringAfter("macos-x86_64-")
            .substringAfter("kotlin-native-prebuilt-")
        // Prefer release builds over pre-release builds when numeric version segments match.
        val numbers = VERSION_SEGMENT_REGEX.findAll(versionPart)
            .mapNotNull { it.value.toIntOrNull() }
            .toList()
        val isPreRelease = versionPart.contains("-eap", ignoreCase = true) ||
            versionPart.contains("-rc", ignoreCase = true) ||
            versionPart.contains("-beta", ignoreCase = true) ||
            versionPart.contains("-alpha", ignoreCase = true) ||
            versionPart.contains("boostrap", ignoreCase = true) ||
            versionPart.contains("bootstrap", ignoreCase = true)
        return if (isPreRelease) {
            numbers.take(3) + listOf(0) + numbers.drop(3)
        } else {
            numbers.take(3) + listOf(1) + numbers.drop(3)
        }
    }

    private fun archPreferenceScore(dirName: String, preferArm64: Boolean): Int = when {
        preferArm64 && dirName.contains("aarch64") -> 2
        !preferArm64 && dirName.contains("x86_64") -> 2
        else -> 1
    }
}
