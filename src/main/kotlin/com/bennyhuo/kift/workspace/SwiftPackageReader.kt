package com.bennyhuo.kift.workspace

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Reads SwiftPM `Package.swift` manifests via `xcrun swift package dump-package`,
 * with a lightweight lexical fallback when `swift` is unavailable.
 */
object SwiftPackageReader {
    private const val DUMP_TIMEOUT_SECONDS = 10L
    private val TARGET_KINDS = setOf("regular", "executable", "test", "macro", "systemLibrary", "plugin")
    private val SOURCE_DIRECTORIES = listOf("Sources", "Source", "src", "srcs")
    private val FALLBACK_TARGET = Pattern.compile(
        "\\.(?:target|executableTarget|testTarget|macro|systemLibrary)\\s*\\([^)]*?name\\s*:\\s*\"([^\"]+)\"",
        Pattern.DOTALL
    )
    private val FALLBACK_PATH_DEP = Pattern.compile("\\.package\\s*\\([^)]*?path\\s*:\\s*\"([^\"]+)\"")
    private val FALLBACK_URL_DEP = Pattern.compile("\\.package\\s*\\([^)]*?url\\s*:\\s*\"([^\"]+)\"")
    private val FALLBACK_IOS_PLATFORM = Pattern.compile(
        "\\.iOS\\s*\\(\\s*(?:\\.v([0-9]+(?:_[0-9]+)?)|\"([0-9]+(?:\\.[0-9]+)*)\")"
    )
    private val FALLBACK_MACOS_PLATFORM = Pattern.compile("\\.macOS\\s*\\(")

    internal data class ParsedManifest(
        val name: String,
        val sdkPlatform: String,
        val deploymentTarget: String,
        val targets: List<TargetSpec>,
        val dependencies: List<DependencySpec>,
        val fromDump: Boolean
    )

    internal data class TargetSpec(
        val name: String,
        val type: String,
        val path: String?,
        val sources: List<String>?,
        val exclude: List<String>,
        val dependencies: Set<String>
    )

    internal data class DependencySpec(val path: String?, val url: String?)

    @Throws(IOException::class)
    internal fun read(model: AppleWorkspaceModel, entry: Path) {
        val folder = entry.parent
        val manifest = readManifest(folder, entry, model)
        val targets = mutableListOf<AppleWorkspaceModel.TargetInfo>()
        val localPackages = linkedSetOf<Path>()

        for (target in manifest.targets) {
            if (target.type == "binary") {
                model.warn("SwiftPM binary target without source in $entry: ${target.name}")
                continue
            }
            if (target.type !in TARGET_KINDS) continue
            val root = sourceRoot(folder, target, manifest.targets)
            if (root == null || !Files.isDirectory(root)) {
                model.warn("SwiftPM target source directory unavailable: ${target.name} in $entry")
                continue
            }
            val excludes = target.exclude.map { root.resolve(it).normalize() }.toSet()
            val files = mutableListOf<Path>()
            if (target.sources == null) {
                files.addAll(AppleWorkspaceModel.collectSourceFiles(root, excludes))
            } else {
                for (rel in target.sources) {
                    files.addAll(AppleWorkspaceModel.collectSourceFiles(root.resolve(rel).normalize(), excludes))
                }
            }
            val swiftFiles = mutableListOf<Path>()
            val cLikeFiles = mutableListOf<Path>()
            for (file in files) {
                val name = file.fileName.toString()
                val dot = name.lastIndexOf('.')
                if (dot < 0) continue
                val ext = name.substring(dot + 1)
                if (AppleWorkspaceModel.isSwiftExtension(ext)) swiftFiles.add(file)
                else if (AppleWorkspaceModel.isCLikeExtension(ext)) cLikeFiles.add(file)
            }
            val moduleName = target.name.replace('-', '_')
            targets.add(
                AppleWorkspaceModel.TargetInfo(
                    id = "$entry#${target.name}",
                    name = target.name,
                    moduleName = moduleName,
                    projectDir = folder,
                    sdkPlatform = manifest.sdkPlatform,
                    deploymentTarget = manifest.deploymentTarget,
                    swiftFiles = swiftFiles.toList(),
                    cLikeFiles = cLikeFiles.toList(),
                    headerSearchPaths = listOf(root),
                    frameworkSearchPaths = emptyList(),
                    bridgingHeader = null,
                    dependencies = target.dependencies
                )
            )
        }

        for (dep in manifest.dependencies) {
            if (dep.path != null) {
                val depDir = folder.resolve(dep.path).normalize()
                localPackages.add(depDir)
                model.addLocalPackage(depDir)
            } else if (dep.url != null) {
                model.resolveRemoteCheckout(dep.url)
            }
        }

        model.addProject(
            AppleWorkspaceModel.ProjectInfo(
                name = manifest.name.ifEmpty { folder.fileName.toString() },
                entry = entry,
                rootDir = folder,
                targets = targets.toList(),
                localPackageDirs = localPackages.toSet(),
                remoteCheckoutDirs = emptySet(),
                derivedDataDir = null,
                indexStorePath = null,
                derivedProductDirs = emptyList()
            )
        )
    }

    @Throws(IOException::class)
    internal fun readManifest(folder: Path, entry: Path, model: AppleWorkspaceModel?): ParsedManifest {
        return try {
            parseDumpJson(dumpPackage(folder))
        } catch (e: IOException) {
            model?.warn("Used fallback Package.swift parser for $entry: ${e.message}")
            parseFallback(Files.readString(entry))
        } catch (e: IllegalStateException) {
            model?.warn("Used fallback Package.swift parser for $entry: ${e.message}")
            parseFallback(Files.readString(entry))
        } catch (e: JsonParseException) {
            model?.warn("Used fallback Package.swift parser for $entry: ${e.message}")
            parseFallback(Files.readString(entry))
        }
    }

    internal fun parseDumpJson(json: String): ParsedManifest {
        val root = JsonParser.parseString(json).asJsonObject
        val name = string(root, "name")
        val targets = mutableListOf<TargetSpec>()
        root.getAsJsonArray("targets")?.forEach { element ->
            if (!element.isJsonObject) return@forEach
            val obj = element.asJsonObject
            val deps = linkedSetOf<String>()
            obj.getAsJsonArray("dependencies")?.forEach { depEl ->
                if (!depEl.isJsonObject) return@forEach
                val depObj = depEl.asJsonObject
                extractNamedDep(depObj, "target", deps)
                extractNamedDep(depObj, "product", deps)
                extractNamedDep(depObj, "byName", deps)
            }
            targets.add(
                TargetSpec(
                    name = string(obj, "name"),
                    type = string(obj, "type"),
                    path = optionalString(obj, "path"),
                    sources = optionalStringList(obj, "sources"),
                    exclude = stringList(obj, "exclude"),
                    dependencies = deps
                )
            )
        }

        val dependencies = mutableListOf<DependencySpec>()
        root.getAsJsonArray("dependencies")?.forEach { element ->
            if (!element.isJsonObject) return@forEach
            val obj = element.asJsonObject
            obj.getAsJsonArray("fileSystem")?.forEach { fs ->
                if (fs.isJsonObject) {
                    optionalString(fs.asJsonObject, "path")?.let { depPath ->
                        dependencies.add(DependencySpec(depPath, null))
                    }
                }
            }
            obj.getAsJsonArray("sourceControl")?.forEach { sc ->
                if (!sc.isJsonObject) return@forEach
                val loc = sc.asJsonObject.getAsJsonObject("location") ?: return@forEach
                loc.getAsJsonArray("remote")?.forEach { r ->
                    if (r.isJsonObject) {
                        optionalString(r.asJsonObject, "urlString")?.let { url ->
                            dependencies.add(DependencySpec(null, url))
                        }
                    }
                }
            }
        }

        var sdkPlatform = "macosx"
        var deploymentTarget = ""
        root.getAsJsonArray("platforms")?.let { platformsArray ->
            var iosVersion: String? = null
            var macosVersion: String? = null
            for (element in platformsArray) {
                if (!element.isJsonObject) continue
                val plat = element.asJsonObject
                val platName = string(plat, "platformName").lowercase(Locale.ROOT)
                val version = string(plat, "version")
                if (platName == "ios") iosVersion = version
                else if (platName == "macos") macosVersion = version
            }
            if (iosVersion != null && macosVersion == null) {
                sdkPlatform = "iphonesimulator"
                deploymentTarget = iosVersion
            } else if (macosVersion != null) {
                deploymentTarget = macosVersion
            }
        }
        return ParsedManifest(name, sdkPlatform, deploymentTarget, targets, dependencies, fromDump = true)
    }

    internal fun parseFallback(source: String): ParsedManifest {
        val targets = mutableListOf<TargetSpec>()
        val targetMatcher = FALLBACK_TARGET.matcher(source)
        while (targetMatcher.find()) {
            val block = targetMatcher.group(0)
            val kind = when {
                block.contains(".testTarget") -> "test"
                block.contains(".executableTarget") -> "executable"
                block.contains(".systemLibrary") -> "systemLibrary"
                else -> "regular"
            }
            targets.add(TargetSpec(targetMatcher.group(1), kind, null, null, emptyList(), emptySet()))
        }
        val deps = mutableListOf<DependencySpec>()
        val pathMatcher = FALLBACK_PATH_DEP.matcher(source)
        while (pathMatcher.find()) deps.add(DependencySpec(pathMatcher.group(1), null))
        val urlMatcher = FALLBACK_URL_DEP.matcher(source)
        while (urlMatcher.find()) deps.add(DependencySpec(null, urlMatcher.group(1)))

        var sdkPlatform = "macosx"
        var deploymentTarget = ""
        val iosMatcher = FALLBACK_IOS_PLATFORM.matcher(source)
        if (iosMatcher.find() && !FALLBACK_MACOS_PLATFORM.matcher(source).find()) {
            sdkPlatform = "iphonesimulator"
            val v = iosMatcher.group(1)?.replace('_', '.') ?: iosMatcher.group(2)
            if (v != null) deploymentTarget = v
        }
        return ParsedManifest("", sdkPlatform, deploymentTarget, targets, deps, fromDump = false)
    }

    private fun extractNamedDep(depObj: JsonObject, key: String, out: MutableSet<String>) {
        val array = depObj.getAsJsonArray(key)
        if (array != null && !array.isEmpty && array[0].isJsonPrimitive) {
            out.add(array[0].asString)
        }
    }

    private fun sourceRoot(folder: Path, target: TargetSpec, allTargets: List<TargetSpec>): Path? {
        if (target.path != null) return folder.resolve(target.path).normalize()
        val conventions = when (target.type) {
            "test" -> listOf("Tests")
            "plugin" -> listOf("Plugins")
            "systemLibrary" -> listOf("Sources", "")
            else -> SOURCE_DIRECTORIES
        }
        for (parent in conventions) {
            val base = folder.resolve(parent)
            val named = base.resolve(target.name)
            if (Files.isDirectory(named)) return named
            if (target.type == "systemLibrary" && Files.isRegularFile(base.resolve("module.modulemap"))) return base
        }
        val matchingCount = allTargets.count { other -> other.path == null && sameConvention(target.type, other.type) }
        if (matchingCount == 1 && target.type != "systemLibrary") {
            for (parent in conventions) {
                val base = folder.resolve(parent)
                if (Files.isDirectory(base)) return base
            }
        }
        return null
    }

    private fun sameConvention(a: String, b: String): Boolean {
        val aSpecial = a == "test" || a == "plugin" || a == "systemLibrary"
        val bSpecial = b == "test" || b == "plugin" || b == "systemLibrary"
        return if (aSpecial) a == b else !bSpecial
    }

    @Throws(IOException::class)
    private fun dumpPackage(folder: Path): String {
        val process = ProcessBuilder("/usr/bin/xcrun", "swift", "package", "dump-package")
            .directory(folder.toFile())
            .redirectErrorStream(false)
            .start()
        try {
            val stdoutBytes = process.inputStream.readAllBytes()
            val stderrBytes = process.errorStream.readAllBytes()
            if (!process.waitFor(DUMP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException("Timed out running swift package dump-package")
            }
            if (process.exitValue() != 0) {
                val err = String(stderrBytes, StandardCharsets.UTF_8).trim()
                throw IOException(err.ifEmpty { "exit code ${process.exitValue()}" })
            }
            return String(stdoutBytes, StandardCharsets.UTF_8)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while running swift package dump-package", e)
        } finally {
            process.destroy()
        }
    }

    private fun string(obj: JsonObject, key: String): String {
        val el = obj.get(key)
        return if (el != null && el.isJsonPrimitive) el.asString else ""
    }

    private fun optionalString(obj: JsonObject, key: String): String? {
        val el = obj.get(key)
        return if (el != null && el.isJsonPrimitive) el.asString else null
    }

    private fun stringList(obj: JsonObject, key: String): List<String> =
        optionalStringList(obj, key) ?: emptyList()

    private fun optionalStringList(obj: JsonObject, key: String): List<String>? {
        val el = obj.get(key)
        if (el == null || !el.isJsonArray) return null
        return el.asJsonArray.mapNotNull { item -> if (item.isJsonPrimitive) item.asString else null }
    }
}
