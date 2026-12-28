package com.bennyhuo.kift.lsp

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.google.gson.GsonBuilder
import com.intellij.openapi.diagnostic.Logger
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Generates `compile_commands.json` under `.idea/kift/compile-db/` for Xcode workspaces/projects
 * that do not already provide a `buildServer.json` or `compile_commands.json`.
 */
object CompileCommandsGenerator {
    private val LOG = Logger.getInstance(CompileCommandsGenerator::class.java)
    private val GSON = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val TOOL_CACHE = ConcurrentHashMap<String, String>()
    private val XCODE_SELECT_LINK = Path.of("/var/db/xcode_select_link")
    private val DEFAULT_DEVELOPER_DIR_CANDIDATES = listOf(
        Path.of("/Applications/Xcode.app/Contents/Developer"),
        Path.of("/Library/Developer/CommandLineTools")
    )
    @Volatile
    private var cachedDeveloperDirKey: String? = null
    private const val MISSING_MARKER = "<MISSING>"
    private val VERSION_REGEX = Regex("[0-9]+(\\.[0-9]+)*")

    enum class Mode(val label: String) {
        SWIFT_PM("SwiftPM"),
        BUILD_SERVER("Build Server"),
        EXISTING_COMPILE_DB("Compile DB"),
        GENERATED_COMPILE_DB("Xcode Compile DB")
    }

    data class Result(
        val mode: Mode,
        val compileDbDir: Path?,
        val relativeSearchPath: String?,
        val commandCount: Int
    )

    data class CompileCommand(
        val directory: String,
        val file: String,
        val arguments: List<String>
    )

    fun interface SdkResolver {
        fun resolve(platform: String): String?
    }

    private data class ProductDirScan(
        val frameworkDirs: Set<Path>,
        val swiftIncludeDirs: Set<Path>,
        val headerDirs: Set<Path>
    )

    fun prepare(projectBase: Path?, snapshot: AppleWorkspaceModel.WorkspaceSnapshot): Result {
        val wsRoot = snapshot.workspaceRoot
        if (snapshot.kind == AppleWorkspaceModel.Kind.SWIFT_PACKAGE) {
            return Result(Mode.SWIFT_PM, null, null, 0)
        }
        if (Files.isRegularFile(wsRoot.resolve("buildServer.json")) || hasBspDirectory(wsRoot)) {
            return Result(Mode.BUILD_SERVER, null, null, 0)
        }
        if (Files.isRegularFile(wsRoot.resolve("compile_commands.json")) ||
            Files.isRegularFile(wsRoot.resolve(".sourcekit-lsp/config.json"))
        ) {
            return Result(Mode.EXISTING_COMPILE_DB, null, null, 0)
        }

        val swiftc = findTool("swiftc")
        val clang = findTool("clang")
        val commands = buildCommands(snapshot, swiftc, clang) { platform -> findSdkPath(platform) }
        if (commands.isEmpty()) {
            return Result(Mode.GENERATED_COMPILE_DB, null, null, 0)
        }

        val dbParent = projectBase?.resolve(".idea/kift/compile-db")
            ?: wsRoot.resolve(".idea/kift/compile-db")
        val dbDir = dbParent.resolve(shortHash(snapshot.entry.toString()))
        val dbFile = dbDir.resolve("compile_commands.json")

        val json = GSON.toJson(commands)
        try {
            Files.createDirectories(dbDir)
            if (!Files.isRegularFile(dbFile) || json != Files.readString(dbFile, StandardCharsets.UTF_8)) {
                Files.writeString(dbFile, json, StandardCharsets.UTF_8)
            }
        } catch (e: IOException) {
            LOG.warn("Failed to write compile_commands.json at $dbFile", e)
            return Result(Mode.GENERATED_COMPILE_DB, null, null, 0)
        }

        val relPath = wsRoot.toAbsolutePath().normalize().relativize(dbDir.toAbsolutePath().normalize()).toString()
        return Result(Mode.GENERATED_COMPILE_DB, dbDir, relPath, commands.size)
    }

    fun buildCommands(
        snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        swiftcPath: String?,
        clangPath: String?,
        sdkResolver: SdkResolver
    ): List<CompileCommand> {
        val byFile = LinkedHashMap<Path, CompileCommand>()
        val hostArch = if (System.getProperty("os.arch", "").contains("aarch64")) "arm64" else "x86_64"
        val indexStorePath = snapshot.preferredIndexStorePath()
        val productScanCache = HashMap<Path, ProductDirScan>()

        // Emit non-test targets first so shared source files bind to the app/library target over unit-test targets.
        for (wantTestTargets in booleanArrayOf(false, true)) {
            for (project in snapshot.projects) {
                for (target in project.targets) {
                    if (target.testTarget != wantTestTargets) continue
                    var sdkPlatform = target.sdkPlatform.ifEmpty { "iphonesimulator" }
                    var sdkPath = sdkResolver.resolve(sdkPlatform)
                    if (sdkPath == null && sdkPlatform != "macosx") {
                        sdkPlatform = "macosx"
                        sdkPath = sdkResolver.resolve("macosx")
                    }
                    if (sdkPath == null) continue

                    val triple = targetTriple(hostArch, sdkPlatform, target.deploymentTarget)
                    val frameworkDirs = LinkedHashSet(target.frameworkSearchPaths)
                    val swiftIncludeDirs = LinkedHashSet(target.swiftIncludePaths)
                    val headerDirs = LinkedHashSet(target.headerSearchPaths)
                    headerDirs.add(target.projectDir)
                    val targetHeaderDirs = LinkedHashSet<Path>()
                    for (cFile in target.cLikeFiles) {
                        if (isHeaderFile(cFile)) {
                            cFile.parent?.let { targetHeaderDirs.add(it) }
                        }
                    }

                    for (productDir in matchingProductDirs(project.derivedProductDirs, sdkPlatform)) {
                        val scan = productScanCache.computeIfAbsent(productDir, ::scanProductDir)
                        frameworkDirs.addAll(scan.frameworkDirs)
                        swiftIncludeDirs.addAll(scan.swiftIncludeDirs)
                        headerDirs.addAll(scan.headerDirs)
                    }
                    frameworkDirs.addAll(snapshot.kmpFrameworkDirs)

                    if (swiftcPath != null && target.swiftFiles.isNotEmpty()) {
                        val moduleName = target.moduleName.ifEmpty { "AppModule" }
                        var importUnderlyingFramework = false
                        var importStaticModuleMap = false
                        if (target.bridgingHeader == null && "-import-underlying-module" !in target.swiftFlags) {
                            val hasBuiltFrameworkModule = hasFrameworkModule(frameworkDirs, moduleName)
                            if (hasBuiltFrameworkModule && (target.definesModule ||
                                    target.moduleMapFile != null ||
                                    target.cLikeFiles.isNotEmpty())
                            ) {
                                importUnderlyingFramework = true
                            } else if (isNonFrameworkModuleMap(target.moduleMapFile, moduleName)) {
                                importStaticModuleMap = true
                            }
                        }

                        val args = ArrayList<String>()
                        args.add(swiftcPath)
                        args.add("-module-name")
                        args.add(moduleName)
                        args.add("-sdk")
                        args.add(sdkPath)
                        args.add("-target")
                        args.add(triple)
                        val allSwiftIncludes = LinkedHashSet(headerDirs)
                        allSwiftIncludes.addAll(swiftIncludeDirs)
                        val moduleMapFile = target.moduleMapFile
                        if (importStaticModuleMap && moduleMapFile?.parent != null) {
                            allSwiftIncludes.add(moduleMapFile.parent)
                        }
                        for (includeDir in allSwiftIncludes) {
                            args.add("-I")
                            args.add(includeDir.toString())
                        }
                        for (fwDir in frameworkDirs) {
                            args.add("-F")
                            args.add(fwDir.toString())
                        }
                        args.addAll(target.swiftFlags)
                        if (target.bridgingHeader != null) {
                            args.add("-import-objc-header")
                            args.add(target.bridgingHeader.toString())
                            for (targetHeaderDir in targetHeaderDirs) {
                                args.add("-Xcc")
                                args.add("-iquote")
                                args.add("-Xcc")
                                args.add(targetHeaderDir.toString())
                            }
                        } else if (importUnderlyingFramework) {
                            args.add("-import-underlying-module")
                        } else if (importStaticModuleMap && moduleMapFile != null) {
                            args.add("-import-underlying-module")
                            val mapFlag = "-fmodule-map-file=$moduleMapFile"
                            if (mapFlag !in target.swiftFlags) {
                                args.add("-Xcc")
                                args.add(mapFlag)
                            }
                        }
                        if (indexStorePath != null) {
                            args.add("-index-store-path")
                            args.add(indexStorePath.toString())
                        }
                        for (swiftFile in target.swiftFiles) {
                            args.add(swiftFile.toString())
                        }
                        val immutableArgs = args.toList()
                        val dir = target.projectDir.toString()
                        for (swiftFile in target.swiftFiles) {
                            byFile.putIfAbsent(swiftFile, CompileCommand(dir, swiftFile.toString(), immutableArgs))
                        }
                    }

                    if (clangPath != null && target.cLikeFiles.isNotEmpty()) {
                        val dir = target.projectDir.toString()
                        for (cFile in target.cLikeFiles) {
                            val lang = clangLanguageFlag(cFile) ?: continue // headers do not need standalone TU entries
                            val args = ArrayList<String>()
                            args.add(clangPath)
                            args.add("-x")
                            args.add(lang)
                            args.add("-isysroot")
                            args.add(sdkPath)
                            args.add("-target")
                            args.add(triple)
                            if (lang.startsWith("objective-c")) {
                                args.add("-fobjc-arc")
                            }
                            args.add("-fmodules")
                            cFile.parent?.let { parent ->
                                args.add("-I")
                                args.add(parent.toString())
                            }
                            for (headerDir in headerDirs) {
                                args.add("-I")
                                args.add(headerDir.toString())
                            }
                            for (targetHeaderDir in targetHeaderDirs) {
                                args.add("-iquote")
                                args.add(targetHeaderDir.toString())
                            }
                            for (fwDir in frameworkDirs) {
                                args.add("-F")
                                args.add(fwDir.toString())
                            }
                            args.addAll(target.cFlags)
                            if (indexStorePath != null) {
                                args.add("-index-store-path")
                                args.add(indexStorePath.toString())
                            }
                            args.add("-c")
                            args.add(cFile.toString())
                            byFile.putIfAbsent(cFile, CompileCommand(dir, cFile.toString(), args.toList()))
                        }
                    }
                }
            }
        }
        return byFile.values.toList()
    }

    private fun hasFrameworkModule(frameworkDirs: Set<Path>, moduleName: String?): Boolean {
        if (moduleName.isNullOrEmpty()) return false
        val fwName = "$moduleName.framework"
        return frameworkDirs.any { fwDir ->
            Files.isRegularFile(fwDir.resolve(fwName).resolve("Modules/module.modulemap"))
        }
    }

    private fun isNonFrameworkModuleMap(moduleMapFile: Path?, moduleName: String?): Boolean {
        if (moduleMapFile == null || moduleName.isNullOrEmpty() || !Files.isRegularFile(moduleMapFile)) {
            return false
        }
        return try {
            val content = Files.readString(moduleMapFile, StandardCharsets.UTF_8)
            val quoted = Pattern.quote(moduleName)
            if (Pattern.compile("\\bframework\\s+module\\s+$quoted\\b").matcher(content).find()) {
                return false
            }
            Pattern.compile("\\bmodule\\s+$quoted\\b").matcher(content).find()
        } catch (_: IOException) {
            false
        }
    }

    internal fun matchingProductDirs(derivedProductDirs: List<Path>?, sdkPlatform: String): List<Path> {
        if (derivedProductDirs.isNullOrEmpty()) return emptyList()
        val exact = ArrayList<Path>()
        val others = ArrayList<Path>()
        val preferredExact = when (sdkPlatform) {
            "iphonesimulator" -> "Debug-iphonesimulator"
            "iphoneos" -> "Debug-iphoneos"
            else -> "Debug"
        }
        for (dir in derivedProductDirs) {
            val name = dir.fileName?.toString() ?: ""
            val lower = name.lowercase(Locale.ROOT)
            val matches = when (sdkPlatform) {
                "iphonesimulator" -> lower.endsWith("-iphonesimulator")
                "iphoneos" -> lower.endsWith("-iphoneos")
                else -> !lower.endsWith("-iphonesimulator") && !lower.endsWith("-iphoneos")
            }
            if (!matches) continue
            if (name.equals(preferredExact, ignoreCase = true)) exact.add(dir)
            else others.add(dir)
        }
        return ArrayList<Path>(exact.size + others.size).apply {
            addAll(exact)
            addAll(others)
        }
    }

    private fun scanProductDir(productDir: Path): ProductDirScan {
        val frameworkDirs = LinkedHashSet<Path>()
        val swiftIncludeDirs = LinkedHashSet<Path>()
        val headerDirs = LinkedHashSet<Path>()
        frameworkDirs.add(productDir)
        swiftIncludeDirs.add(productDir)
        if (!Files.isDirectory(productDir)) {
            return ProductDirScan(emptySet(), emptySet(), emptySet())
        }
        try {
            Files.list(productDir).use { topEntries ->
                for (entry in topEntries.sorted().toList()) {
                    if (!Files.isDirectory(entry)) continue
                    val name = entry.fileName.toString()
                    if (isSkippedProductSubdir(name)) continue
                    if (name == "XCFrameworkIntermediates") {
                        scanXcframeworkIntermediates(entry, frameworkDirs, swiftIncludeDirs, headerDirs)
                    } else {
                        inspectProductContainerDir(entry, frameworkDirs, swiftIncludeDirs, headerDirs)
                    }
                }
            }
        } catch (_: IOException) {
        }
        return ProductDirScan(
            frameworkDirs.toSet(),
            swiftIncludeDirs.toSet(),
            headerDirs.toSet()
        )
    }

    private fun scanXcframeworkIntermediates(
        root: Path,
        frameworkDirs: MutableSet<Path>,
        swiftIncludeDirs: MutableSet<Path>,
        headerDirs: MutableSet<Path>
    ) {
        val realRoot = root.toRealPath()
        Files.walkFileTree(realRoot, EnumSet.noneOf(FileVisitOption::class.java), 3, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (realRoot != dir) {
                    val name = dir.fileName?.toString() ?: ""
                    if (isSkippedProductSubdir(name)) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                }
                inspectProductContainerDir(dir, frameworkDirs, swiftIncludeDirs, headerDirs)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun inspectProductContainerDir(
        dir: Path,
        frameworkDirs: MutableSet<Path>,
        swiftIncludeDirs: MutableSet<Path>,
        headerDirs: MutableSet<Path>
    ) {
        try {
            Files.list(dir).use { children ->
                var hasFramework = false
                var hasSwiftModule = false
                var hasHeaders = false
                for (child in children.toList()) {
                    val name = child.fileName?.toString() ?: ""
                    when {
                        name.endsWith(".framework") && Files.isDirectory(child) -> hasFramework = true
                        name.endsWith(".swiftmodule") -> hasSwiftModule = true
                        name.endsWith(".h") && Files.isRegularFile(child) -> hasHeaders = true
                    }
                }
                if (hasFramework) frameworkDirs.add(dir)
                if (hasSwiftModule) swiftIncludeDirs.add(dir)
                if (hasHeaders) headerDirs.add(dir)
            }
        } catch (_: IOException) {
        }
    }

    private fun isSkippedProductSubdir(name: String): Boolean =
        name.endsWith(".app") ||
            name.endsWith(".xctest") ||
            name.endsWith(".swiftmodule") ||
            name.endsWith(".bundle") ||
            name.endsWith(".dSYM") ||
            name.endsWith(".appex") ||
            name.endsWith(".framework")

    fun targetTriple(arch: String, platform: String, deploymentTarget: String?): String {
        val version = if (deploymentTarget != null && VERSION_REGEX.matches(deploymentTarget)) deploymentTarget else ""
        return when (platform) {
            "macosx" -> "$arch-apple-macosx${version.ifEmpty { "14.0" }}"
            "iphoneos" -> "$arch-apple-ios${version.ifEmpty { "16.0" }}"
            else -> "$arch-apple-ios${version.ifEmpty { "16.0" }}-simulator"
        }
    }

    private fun isHeaderFile(file: Path): Boolean {
        val name = file.fileName?.toString()?.lowercase(Locale.ROOT) ?: return false
        return name.endsWith(".h") || name.endsWith(".hh") || name.endsWith(".hpp") || name.endsWith(".hxx")
    }

    private fun clangLanguageFlag(file: Path): String? {
        val name = file.fileName?.toString()?.lowercase(Locale.ROOT) ?: ""
        return when {
            name.endsWith(".m") -> "objective-c"
            name.endsWith(".mm") -> "objective-c++"
            name.endsWith(".c") -> "c"
            name.endsWith(".cpp") || name.endsWith(".cc") || name.endsWith(".cxx") -> "c++"
            else -> null
        }
    }

    private fun hasBspDirectory(wsRoot: Path): Boolean {
        val bsp = wsRoot.resolve(".bsp")
        if (!Files.isDirectory(bsp)) return false
        return try {
            Files.list(bsp).use { stream ->
                stream.anyMatch { p -> p.fileName.toString().endsWith(".json") }
            }
        } catch (_: IOException) {
            false
        }
    }

    fun activeDeveloperDir(): Path? =
        resolveActiveDeveloperDir(
            System.getenv("DEVELOPER_DIR"),
            XCODE_SELECT_LINK,
            DEFAULT_DEVELOPER_DIR_CANDIDATES
        )

    internal fun resolveActiveDeveloperDir(
        envDeveloperDir: String?,
        xcodeSelectLink: Path,
        defaultCandidates: List<Path>
    ): Path? {
        if (!envDeveloperDir.isNullOrBlank()) {
            return Path.of(envDeveloperDir.trim()).toAbsolutePath().normalize()
        }
        if (Files.isSymbolicLink(xcodeSelectLink)) {
            try {
                // Read xcode-select's symlink directly to avoid spawning a subprocess on every lookup.
                val target = Files.readSymbolicLink(xcodeSelectLink)
                val resolved = if (target.isAbsolute) {
                    target
                } else {
                    xcodeSelectLink.parent?.resolve(target) ?: target
                }
                return resolved.toAbsolutePath().normalize()
            } catch (_: IOException) {
                // Fall through to default candidates when the symlink cannot be read.
            }
        }
        return defaultCandidates.firstOrNull { Files.isDirectory(it) }?.toAbsolutePath()?.normalize()
    }

    internal fun resolveXcodeAppBundle(developerDir: Path?): Path? {
        if (developerDir == null) return null
        val normalized = developerDir.toAbsolutePath().normalize()
        if (normalized.fileName?.toString() != "Developer") return null
        val contentsDir = normalized.parent ?: return null
        if (contentsDir.fileName?.toString() != "Contents") return null
        val appDir = contentsDir.parent ?: return null
        return appDir.takeIf { it.fileName?.toString()?.endsWith(".app", ignoreCase = true) == true }
    }

    fun activeXcodeApp(developerDir: Path? = activeDeveloperDir()): Path? =
        resolveXcodeAppBundle(developerDir)?.takeIf { Files.isDirectory(it) }

    fun activeSimulatorApp(developerDir: Path? = activeDeveloperDir()): Path? =
        developerDir?.resolve("Applications/Simulator.app")?.normalize()?.takeIf { Files.isDirectory(it) }

    internal fun resolveCachedToolValue(
        cacheKey: String,
        developerDirKey: String,
        loader: () -> String
    ): String? {
        // Invalidate cached paths when the active Xcode changes so long-lived IDE sessions follow xcode-select.
        if (cachedDeveloperDirKey != developerDirKey) {
            synchronized(TOOL_CACHE) {
                if (cachedDeveloperDirKey != developerDirKey) {
                    if (cachedDeveloperDirKey != null) {
                        TOOL_CACHE.clear()
                    }
                    cachedDeveloperDirKey = developerDirKey
                }
            }
        }
        val namespacedKey = "$developerDirKey|$cacheKey"
        val cached = TOOL_CACHE.computeIfAbsent(namespacedKey) { loader().ifEmpty { MISSING_MARKER } }
        return if (cached == MISSING_MARKER) null else cached
    }

    internal fun clearToolCache() {
        synchronized(TOOL_CACHE) {
            TOOL_CACHE.clear()
            cachedDeveloperDirKey = null
        }
    }

    fun findTool(tool: String): String? {
        val developerDirKey = activeDeveloperDir()?.toString().orEmpty()
        return resolveCachedToolValue("tool:$tool", developerDirKey) { runXcrun("--find", tool) }
    }

    fun findSdkPath(platform: String): String? {
        val developerDirKey = activeDeveloperDir()?.toString().orEmpty()
        return resolveCachedToolValue("sdk:$platform", developerDirKey) {
            runXcrun("--sdk", platform, "--show-sdk-path")
        }
    }

    fun supportsSourceKitBypassWorkspaceTrust(lspPath: String): Boolean {
        val developerDirKey = activeDeveloperDir()?.toString().orEmpty()
        val result = resolveCachedToolValue("flag:sourcekit-lsp:bypass-workspace-trust:$lspPath", developerDirKey) {
            if (probeHelpContains(lspPath, "--bypass-workspace-trust")) "true" else "false"
        }
        return result == "true"
    }

    internal fun probeHelpContains(executable: String, expectedFlag: String): Boolean {
        var process: Process? = null
        return try {
            process = ProcessBuilder(executable, "--help").redirectErrorStream(true).start()
            if (!process.waitFor(4, TimeUnit.SECONDS)) return false
            val out = String(process.inputStream.readAllBytes(), StandardCharsets.UTF_8)
            out.contains(expectedFlag)
        } catch (_: IOException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            process?.destroy()
        }
    }

    private fun runXcrun(vararg args: String): String {
        val command = listOf("/usr/bin/xcrun", *args)
        var process: Process? = null
        return try {
            process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            if (!process.waitFor(4, TimeUnit.SECONDS) || process.exitValue() != 0) return MISSING_MARKER
            val out = String(process.inputStream.readAllBytes(), StandardCharsets.UTF_8).trim()
            out.ifEmpty { MISSING_MARKER }
        } catch (_: IOException) {
            MISSING_MARKER
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            MISSING_MARKER
        } finally {
            process?.destroy()
        }
    }

    private fun shortHash(text: String): String =
        try {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
            buildString(16) {
                for (i in 0 until 8) {
                    append(String.format("%02x", digest[i]))
                }
            }
        } catch (_: NoSuchAlgorithmException) {
            Integer.toHexString(text.hashCode())
        }
}
