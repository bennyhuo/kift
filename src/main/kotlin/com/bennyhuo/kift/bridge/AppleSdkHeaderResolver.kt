package com.bennyhuo.kift.bridge

import com.bennyhuo.kift.lsp.CompileCommandsGenerator
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * On-demand, zero-startup-cost resolver that locates Objective-C `@interface` / `@protocol`
 * declarations inside the local Xcode SDK headers for `platform.*` and cinterop symbols.
 */
object AppleSdkHeaderResolver {
    data class HeaderLocation(val path: Path, val offset: Int)

    private val CACHE = ConcurrentHashMap<String, Optional<HeaderLocation>>()

    fun resolve(packageFqName: String?, symbolName: String?, protocol: Boolean): HeaderLocation? {
        if (symbolName.isNullOrEmpty()) return null
        val sdkPath = activeSdkPath() ?: return null
        val key = "$sdkPath|${packageFqName.orEmpty()}|$symbolName|$protocol"
        return CACHE.computeIfAbsent(key) {
            Optional.ofNullable(resolveInSdk(Path.of(sdkPath), packageFqName, symbolName, protocol))
        }.orElse(null)
    }

    internal fun resolveInSdk(
        sdkRoot: Path?,
        packageFqName: String?,
        symbolName: String?,
        protocol: Boolean
    ): HeaderLocation? {
        if (sdkRoot == null || !Files.isDirectory(sdkRoot) || symbolName.isNullOrEmpty()) {
            return null
        }
        val frameworkHint = frameworkHint(packageFqName)
        val candidateDirs = candidateHeaderDirs(sdkRoot, frameworkHint)
        val targetKind = if (protocol) SourceScanner.ObjCKind.PROTOCOL else SourceScanner.ObjCKind.CLASS

        // 1. Fast path: `<Headers>/<SymbolName>.h`
        for (dir in candidateDirs) {
            val direct = dir.resolve("$symbolName.h")
            if (Files.isRegularFile(direct)) {
                findInHeader(direct, symbolName, targetKind)?.let { return it }
            }
        }

        // 2. Shallow scan within candidate header directories with substring pre-filter
        for (dir in candidateDirs) {
            if (!Files.isDirectory(dir)) continue
            try {
                val headers = Files.walk(dir, 3).use { stream ->
                    stream
                        .filter(Files::isRegularFile)
                        .filter { it.fileName.toString().endsWith(".h") }
                        .sorted()
                        .toList()
                }
                for (header in headers) {
                    findInHeader(header, symbolName, targetKind)?.let { return it }
                }
            } catch (_: IOException) {
                // Continue searching other header directories.
            }
        }
        return null
    }

    private fun findInHeader(header: Path, symbolName: String, kind: SourceScanner.ObjCKind): HeaderLocation? {
        return try {
            val content = Files.readString(header, StandardCharsets.UTF_8)
            if (symbolName !in content) return null
            SourceScanner.extractObjCDeclarations(content)
                .firstOrNull { it.kind == kind && it.name == symbolName }
                ?.let { HeaderLocation(header, it.offset) }
        } catch (_: IOException) {
            null
        }
    }

    private fun frameworkHint(packageFqName: String?): String? {
        if (packageFqName == null || !packageFqName.startsWith("platform.")) return null
        val rest = packageFqName.removePrefix("platform.")
        val dot = rest.indexOf('.')
        val segment = if (dot >= 0) rest.substring(0, dot) else rest
        if (segment.isEmpty()) return null
        return if (segment == "darwin" || segment == "objc") "ObjectiveC" else segment
    }

    private fun candidateHeaderDirs(sdkRoot: Path, frameworkHint: String?): List<Path> {
        val dirs = linkedSetOf<Path>()
        val frameworks = sdkRoot.resolve("System/Library/Frameworks")
        val objcInclude = sdkRoot.resolve("usr/include/objc")
        val foundationHeaders = frameworks.resolve("Foundation.framework/Headers")

        when (frameworkHint) {
            "ObjectiveC" -> {
                dirs.add(objcInclude)
                dirs.add(foundationHeaders)
            }
            null -> {
                dirs.add(frameworks.resolve("UIKit.framework/Headers"))
                dirs.add(foundationHeaders)
                dirs.add(frameworks.resolve("QuartzCore.framework/Headers"))
                dirs.add(objcInclude)
            }
            else -> {
                dirs.add(frameworks.resolve("$frameworkHint.framework/Headers"))
                dirs.add(objcInclude)
                dirs.add(foundationHeaders)
            }
        }
        return dirs.toList()
    }

    private fun activeSdkPath(): String? {
        for (platform in listOf("iphonesimulator", "iphoneos", "macosx")) {
            val sdk = CompileCommandsGenerator.findSdkPath(platform)
            if (sdk != null) return sdk
        }
        return null
    }
}
