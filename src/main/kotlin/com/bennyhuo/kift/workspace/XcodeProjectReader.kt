package com.bennyhuo.kift.workspace

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.openapi.progress.ProgressManager
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.regex.Matcher
import java.util.regex.Pattern
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * Reads `.xcworkspace` and `.xcodeproj` metadata using `/usr/bin/plutil` and XXE-safe XML parsing.
 */
class XcodeProjectReader private constructor(
    private val model: AppleWorkspaceModel,
    private val projectDir: Path,
    private val objects: JsonObject,
    private val derivedData: DerivedDataInfo?
) {
    data class DerivedDataInfo(
        val derivedDataDir: Path,
        val checkoutsDir: Path?,
        val indexStorePath: Path?,
        val productDirs: List<Path>
    )

    private data class BuildConfigurationLayer(
        val buildSettings: Map<String, JsonElement>,
        val xcconfigPath: Path?
    )

    private val paths = linkedMapOf<String, Path>()
    private val xcconfigCache = hashMapOf<Path, Map<String, String>>()

    private fun walkGroup(id: String, parent: Path, ancestors: MutableSet<String>) {
        ProgressManager.checkCanceled()
        if (id.isEmpty() || !ancestors.add(id)) return
        val obj = obj(id)
        val isa = text(obj, "isa")
        var rawRelative = text(obj, "path")
        if (rawRelative.isEmpty() && isa == "PBXFileReference") {
            rawRelative = text(obj, "name")
        }
        val relative = expandVariables(rawRelative, "", "")
        val resolved = when (text(obj, "sourceTree")) {
            "<group>", "" -> if ('$' in relative) null else parent.resolve(relative).normalize()
            "SOURCE_ROOT", "SRCROOT", "PROJECT_DIR" -> if ('$' in relative) null else projectDir.resolve(relative).normalize()
            "<absolute>" -> if ('$' in relative) null else Path.of(relative).normalize()
            "PODS_ROOT" -> if ('$' in relative) null else podsRoot().resolve(relative).normalize()
            else -> null
        }
        if (resolved != null) {
            paths.putIfAbsent(id, resolved)
            for (child in strings(obj, "children")) {
                walkGroup(child, resolved, ancestors)
            }
        }
        ancestors.remove(id)
    }

    private fun readProjectsAndPackages(root: JsonObject, localPackages: MutableSet<Path>) {
        for ((id, path) in paths) {
            if (text(obj(id), "isa") != "PBXFileReference") continue
            val fn = path.fileName?.toString()
            if (fn != null && AppleWorkspaceModel.isEntry(fn)) {
                model.addDependencyEntry(path)
            } else if (Files.isRegularFile(path.resolve("Package.swift"))) {
                localPackages.add(path)
                model.addLocalPackage(path)
            }
        }
        for (id in strings(root, "packageReferences")) {
            val ref = obj(id)
            val local = text(ref, "relativePath")
            val remote = text(ref, "repositoryURL")
            if (local.isNotEmpty()) {
                val pkgDir = projectDir.resolve(local).normalize()
                localPackages.add(pkgDir)
                model.addLocalPackage(pkgDir)
            } else if (remote.isNotEmpty()) {
                model.resolveRemoteCheckout(remote)
            }
        }
    }

    @Throws(IOException::class)
    private fun readTargets(root: JsonObject): List<AppleWorkspaceModel.TargetInfo> {
        val result = mutableListOf<AppleWorkspaceModel.TargetInfo>()
        val projectLayer = resolveDebugConfiguration(root)

        for (id in strings(root, "targets")) {
            val target = obj(id)
            val targetName = text(target, "name")
            if (targetName.isEmpty()) continue

            val targetLayer = resolveDebugConfiguration(target)
            val preliminarySdkRoot = preliminarySdkRoot(projectLayer, targetLayer)
            var sdkPlatform = when (preliminarySdkRoot) {
                "macosx" -> "macosx"
                "iphoneos" -> "iphonesimulator"
                else -> preliminarySdkRoot.ifEmpty { "iphonesimulator" }
            }

            val mergedSettings = mergeBuildSettings(projectLayer, targetLayer, sdkPlatform)

            val rawSdkRoot = expandVariables(settingText(mergedSettings, "SDKROOT"), targetName, targetName, mergedSettings, emptyMap())
                .lowercase(Locale.ROOT)
            if (rawSdkRoot.isNotEmpty() && '$' !in rawSdkRoot) {
                sdkPlatform = when (rawSdkRoot) {
                    "macosx" -> "macosx"
                    "iphoneos" -> "iphonesimulator"
                    else -> rawSdkRoot
                }
            }

            val platformVars = buildDerivedVars(sdkPlatform)
            val rawProductName = settingText(mergedSettings, "PRODUCT_NAME")
            var productName = if (rawProductName.isEmpty()) {
                targetName
            } else {
                expandVariables(rawProductName, targetName, targetName, mergedSettings, platformVars)
            }
            if (productName.isEmpty() || '$' in productName) {
                productName = targetName
            }

            val rawModule = settingText(mergedSettings, "PRODUCT_MODULE_NAME")
            val moduleName = if (rawModule.isEmpty()) {
                sanitizeModuleName(productName)
            } else {
                sanitizeModuleName(expandVariables(rawModule, targetName, productName, mergedSettings, platformVars))
            }

            var deploymentTarget = if (sdkPlatform == "macosx") {
                settingText(mergedSettings, "MACOSX_DEPLOYMENT_TARGET")
            } else {
                settingText(mergedSettings, "IPHONEOS_DEPLOYMENT_TARGET")
            }
            deploymentTarget = expandVariables(deploymentTarget, targetName, productName, mergedSettings, platformVars)

            val bridgingRaw = expandVariables(
                settingText(mergedSettings, "SWIFT_OBJC_BRIDGING_HEADER"),
                targetName, productName, mergedSettings, platformVars
            )
            var bridgingHeader: Path? = if (bridgingRaw.isNotEmpty() && '$' !in bridgingRaw) {
                projectDir.resolve(bridgingRaw).normalize()
            } else {
                null
            }
            if (bridgingHeader != null && !Files.isRegularFile(bridgingHeader)) {
                bridgingHeader = null
            }

            val definesModuleRaw = expandVariables(
                settingText(mergedSettings, "DEFINES_MODULE"),
                targetName, productName, mergedSettings, platformVars
            )
            val definesModule = definesModuleRaw.equals("YES", ignoreCase = true) ||
                definesModuleRaw.equals("TRUE", ignoreCase = true)

            val moduleMapRaw = expandVariables(
                settingText(mergedSettings, "MODULEMAP_FILE"),
                targetName, productName, mergedSettings, platformVars
            )
            var moduleMapFile: Path? = if (moduleMapRaw.isNotEmpty() && '$' !in moduleMapRaw) {
                projectDir.resolve(moduleMapRaw).normalize()
            } else {
                null
            }
            if (moduleMapFile != null && !Files.isRegularFile(moduleMapFile)) {
                moduleMapFile = null
            }

            val headerSearchPaths = linkedSetOf(projectDir)
            addSearchPaths(mergedSettings, "HEADER_SEARCH_PATHS", targetName, productName, platformVars, headerSearchPaths)
            addSearchPaths(mergedSettings, "USER_HEADER_SEARCH_PATHS", targetName, productName, platformVars, headerSearchPaths)

            val frameworkSearchPaths = linkedSetOf<Path>()
            addSearchPaths(mergedSettings, "FRAMEWORK_SEARCH_PATHS", targetName, productName, platformVars, frameworkSearchPaths)

            val swiftIncludePaths = linkedSetOf<Path>()
            addSearchPaths(mergedSettings, "SWIFT_INCLUDE_PATHS", targetName, productName, platformVars, swiftIncludePaths)

            val swiftFlags = extractSwiftFlags(mergedSettings, targetName, productName, platformVars)
            val cFlags = extractCFlags(mergedSettings, targetName, productName, platformVars)

            val productType = text(target, "productType")
            val testTarget = productType.startsWith("com.apple.product-type.bundle.unit-test") ||
                productType.startsWith("com.apple.product-type.bundle.ui-testing")

            val dependencies = linkedSetOf<String>()
            for (ref in strings(target, "dependencies")) {
                val dep = obj(ref)
                var depTargetName = text(obj(text(dep, "target")), "name")
                if (depTargetName.isEmpty()) depTargetName = text(obj(text(dep, "targetProxy")), "remoteInfo")
                if (depTargetName.isNotEmpty()) dependencies.add(sanitizeModuleName(depTargetName))
                val product = text(obj(text(dep, "productRef")), "productName")
                if (product.isNotEmpty()) dependencies.add(product)
            }
            for (ref in strings(target, "packageProductDependencies")) {
                val product = text(obj(ref), "productName")
                if (product.isNotEmpty()) dependencies.add(product)
            }

            val swiftFiles = linkedSetOf<Path>()
            val cLikeFiles = linkedSetOf<Path>()
            for (phaseId in strings(target, "buildPhases")) {
                val phase = obj(phaseId)
                val isa = text(phase, "isa")
                if (isa != "PBXSourcesBuildPhase" && isa != "PBXHeadersBuildPhase") continue
                for (buildFile in strings(phase, "files")) {
                    val fileId = text(obj(buildFile), "fileRef")
                    val path = paths[fileId] ?: continue
                    classifyFile(path, swiftFiles, cLikeFiles)
                }
            }
            for (groupId in strings(target, "fileSystemSynchronizedGroups")) {
                val groupPath = paths[groupId] ?: continue
                val excluded = hashSetOf<Path>()
                for (excId in strings(obj(groupId), "exceptions")) {
                    val exc = obj(excId)
                    if (id != text(exc, "target")) continue
                    for (rel in strings(exc, "membershipExceptions")) {
                        excluded.add(groupPath.resolve(rel).normalize())
                    }
                }
                for (file in AppleWorkspaceModel.collectSourceFiles(groupPath, excluded)) {
                    classifyFile(file, swiftFiles, cLikeFiles)
                }
            }

            result.add(
                AppleWorkspaceModel.TargetInfo(
                    id = id,
                    name = targetName,
                    moduleName = moduleName,
                    projectDir = projectDir,
                    sdkPlatform = sdkPlatform,
                    deploymentTarget = deploymentTarget,
                    swiftFiles = swiftFiles.toList(),
                    cLikeFiles = cLikeFiles.toList(),
                    headerSearchPaths = headerSearchPaths.toList(),
                    frameworkSearchPaths = frameworkSearchPaths.toList(),
                    bridgingHeader = bridgingHeader,
                    dependencies = dependencies.toSet(),
                    swiftIncludePaths = swiftIncludePaths.toList(),
                    swiftFlags = swiftFlags,
                    cFlags = cFlags,
                    testTarget = testTarget,
                    definesModule = definesModule,
                    moduleMapFile = moduleMapFile,
                    productType = productType
                )
            )
        }
        return result
    }

    private fun classifyFile(path: Path, swiftFiles: MutableSet<Path>, cLikeFiles: MutableSet<Path>) {
        if (!Files.isRegularFile(path)) return
        val name = path.fileName?.toString().orEmpty()
        val dot = name.lastIndexOf('.')
        if (dot < 0) return
        val ext = name.substring(dot + 1)
        if (AppleWorkspaceModel.isSwiftExtension(ext)) {
            swiftFiles.add(path.toAbsolutePath().normalize())
        } else if (AppleWorkspaceModel.isCLikeExtension(ext)) {
            cLikeFiles.add(path.toAbsolutePath().normalize())
        }
    }

    private fun addSearchPaths(
        settings: Map<String, String>,
        key: String,
        targetName: String,
        productName: String,
        extraVars: Map<String, String>,
        out: MutableSet<Path>
    ) {
        val raw = settingText(settings, key)
        if (raw.isEmpty()) return
        val expandedAll = expandVariables(raw, targetName, productName, settings, extraVars)
        for (item in tokenizeShellArgs(expandedAll)) {
            var cleaned = item.trim()
            if (cleaned.isEmpty() || cleaned == "$(inherited)" || cleaned == "\${inherited}") continue
            if (cleaned.endsWith("/**")) cleaned = cleaned.substring(0, cleaned.length - 3)
            if (cleaned.isEmpty() || '$' in cleaned) continue
            resolveDirPath(cleaned)?.let { out.add(it) }
        }
    }

    private fun extractSwiftFlags(
        settings: Map<String, String>,
        targetName: String,
        productName: String,
        extraVars: Map<String, String>
    ): List<String> {
        val flags = mutableListOf<String>()
        val conditions = expandVariables(
            settingText(settings, "SWIFT_ACTIVE_COMPILATION_CONDITIONS"),
            targetName, productName, settings, extraVars
        )
        for (token in tokenizeShellArgs(conditions)) {
            if (token.isNotEmpty() && !token.startsWith("-") && '$' !in token
                && token != "$(inherited)" && token != "\${inherited}"
            ) {
                flags.add("-D")
                flags.add(token)
            }
        }

        val otherSwiftFlags = expandVariables(
            settingText(settings, "OTHER_SWIFT_FLAGS"),
            targetName, productName, settings, extraVars
        )
        val tokens = tokenizeShellArgs(otherSwiftFlags)
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.isEmpty() || '$' in tok) {
                i++
                continue
            }
            when {
                tok == "-D" && i + 1 < tokens.size -> {
                    val sym = tokens[i + 1]
                    if (sym.isNotEmpty() && '$' !in sym) {
                        flags.add("-D")
                        flags.add(sym)
                        i++
                    }
                }
                tok.startsWith("-D") && tok.length > 2 -> flags.add(tok)
                tok == "-Xcc" && i + 1 < tokens.size -> {
                    val next = tokens[i + 1]
                    when {
                        next.startsWith("-fmodule-map-file=") -> {
                            resolveRegularFile(next.removePrefix("-fmodule-map-file="))?.let { mapFile ->
                                flags.add("-Xcc")
                                flags.add("-fmodule-map-file=$mapFile")
                            }
                            i++
                        }
                        next == "-fmodule-map-file" && i + 2 < tokens.size -> {
                            resolveRegularFile(tokens[i + 2])?.let { mapFile ->
                                flags.add("-Xcc")
                                flags.add("-fmodule-map-file=$mapFile")
                            }
                            i += 2
                        }
                        next == "-I" && i + 2 < tokens.size -> {
                            resolveDirPath(tokens[i + 2])?.let { dir ->
                                flags.add("-Xcc")
                                flags.add("-I")
                                flags.add(dir.toString())
                            }
                            i += 2
                        }
                        next.startsWith("-I") && next.length > 2 -> {
                            resolveDirPath(next.substring(2))?.let { dir ->
                                flags.add("-Xcc")
                                flags.add("-I$dir")
                            }
                            i++
                        }
                    }
                }
                tok == "-I" && i + 1 < tokens.size -> {
                    resolveDirPath(tokens[i + 1])?.let { dir ->
                        flags.add("-I")
                        flags.add(dir.toString())
                    }
                    i++
                }
                tok == "-F" && i + 1 < tokens.size -> {
                    resolveDirPath(tokens[i + 1])?.let { dir ->
                        flags.add("-F")
                        flags.add(dir.toString())
                    }
                    i++
                }
                tok == "-load-plugin-executable" && i + 1 < tokens.size -> {
                    val spec = tokens[i + 1]
                    if ('$' !in spec) {
                        val hash = spec.indexOf('#')
                        val exe = if (hash >= 0) spec.substring(0, hash) else spec
                        if (resolveRegularFile(exe) != null) {
                            flags.add("-load-plugin-executable")
                            flags.add(spec)
                        }
                    }
                    i++
                }
                (tok == "-enable-experimental-feature"
                    || tok == "-enable-upcoming-feature"
                    || tok == "-swift-version"
                    || tok == "-package-name") && i + 1 < tokens.size -> {
                    val value = tokens[i + 1]
                    if (value.isNotEmpty() && '$' !in value) {
                        flags.add(tok)
                        flags.add(value)
                    }
                    i++
                }
                tok.startsWith("-cxx-interoperability-mode=") || tok.startsWith("-strict-concurrency=") -> {
                    flags.add(tok)
                }
            }
            i++
        }
        return flags.toList()
    }

    private fun extractCFlags(
        settings: Map<String, String>,
        targetName: String,
        productName: String,
        extraVars: Map<String, String>
    ): List<String> {
        val flags = mutableListOf<String>()
        val otherCFlags = expandVariables(
            settingText(settings, "OTHER_CFLAGS"),
            targetName, productName, settings, extraVars
        )
        val tokens = tokenizeShellArgs(otherCFlags)
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.isEmpty() || '$' in tok) {
                i++
                continue
            }
            when {
                tok.startsWith("-fmodule-map-file=") -> {
                    resolveRegularFile(tok.removePrefix("-fmodule-map-file="))?.let { mapFile ->
                        flags.add("-fmodule-map-file=$mapFile")
                    }
                }
                tok == "-fmodule-map-file" && i + 1 < tokens.size -> {
                    resolveRegularFile(tokens[i + 1])?.let { mapFile ->
                        flags.add("-fmodule-map-file=$mapFile")
                    }
                    i++
                }
                tok == "-I" && i + 1 < tokens.size -> {
                    resolveDirPath(tokens[i + 1])?.let { dir ->
                        flags.add("-I")
                        flags.add(dir.toString())
                    }
                    i++
                }
                tok.startsWith("-I") && tok.length > 2 -> {
                    resolveDirPath(tok.substring(2))?.let { dir ->
                        flags.add("-I$dir")
                    }
                }
            }
            i++
        }
        return flags.toList()
    }

    private fun resolveDirPath(raw: String?): Path? {
        if (raw.isNullOrEmpty() || '$' in raw) return null
        return try {
            val path = Path.of(raw)
            val resolved = if (path.isAbsolute) path.normalize() else projectDir.resolve(path).normalize()
            if (Files.isDirectory(resolved)) resolved else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun resolveRegularFile(raw: String?): Path? {
        if (raw.isNullOrEmpty() || '$' in raw) return null
        return try {
            val path = Path.of(raw)
            val resolved = if (path.isAbsolute) path.normalize() else projectDir.resolve(path).normalize()
            if (Files.isRegularFile(resolved)) resolved else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun resolveDebugConfiguration(owner: JsonObject): BuildConfigurationLayer {
        val list = obj(text(owner, "buildConfigurationList"))
        val defaultName = text(list, "defaultConfigurationName")
        var chosen: JsonObject? = null
        for (id in strings(list, "buildConfigurations")) {
            val config = obj(id)
            val name = text(config, "name")
            if ("Debug".equals(name, ignoreCase = true)) {
                chosen = config
                break
            }
            if (chosen == null || defaultName == name) {
                chosen = config
            }
        }
        if (chosen == null) return BuildConfigurationLayer(emptyMap(), null)
        val settings = chosen.getAsJsonObject("buildSettings")
        val map = linkedMapOf<String, JsonElement>()
        settings?.entrySet()?.forEach { (k, v) -> map[k] = v }
        var xcconfig: Path? = null
        val baseConfigRef = text(chosen, "baseConfigurationReference")
        if (baseConfigRef.isNotEmpty()) {
            val candidate = paths[baseConfigRef]
            if (candidate != null && Files.isRegularFile(candidate)) {
                xcconfig = candidate
            }
        }
        return BuildConfigurationLayer(map, xcconfig)
    }

    private fun preliminarySdkRoot(projectLayer: BuildConfigurationLayer, targetLayer: BuildConfigurationLayer): String {
        for (settings in listOf(targetLayer.buildSettings, projectLayer.buildSettings)) {
            val el = settings["SDKROOT"]
            if (el != null && el.isJsonPrimitive) {
                val value = el.asString.trim().lowercase(Locale.ROOT)
                if (value.isNotEmpty() && '$' !in value) return value
            }
        }
        return ""
    }

    private fun mergeBuildSettings(
        projectLayer: BuildConfigurationLayer,
        targetLayer: BuildConfigurationLayer,
        sdkPlatform: String
    ): Map<String, String> {
        val merged = linkedMapOf<String, String>()
        // Lowest -> highest: project xcconfig -> project buildSettings -> target xcconfig -> target buildSettings
        applyXcconfigLayer(merged, loadXcconfig(projectLayer.xcconfigPath), sdkPlatform)
        applyPbxLayer(merged, projectLayer.buildSettings)
        applyXcconfigLayer(merged, loadXcconfig(targetLayer.xcconfigPath), sdkPlatform)
        applyPbxLayer(merged, targetLayer.buildSettings)
        return merged
    }

    private fun applyXcconfigLayer(merged: MutableMap<String, String>, xcconfig: Map<String, String>, sdkPlatform: String) {
        if (xcconfig.isEmpty()) return
        for ((key, value) in xcconfig) {
            if ('[' !in key) {
                mergeSettingValue(merged, key, value)
            }
        }
        for ((key, value) in xcconfig) {
            val bracket = key.indexOf('[')
            if (bracket > 0) {
                val baseKey = key.substring(0, bracket).trim()
                val condition = key.substring(bracket)
                if (matchesXcconfigCondition(condition, sdkPlatform)) {
                    mergeSettingValue(merged, baseKey, value)
                }
            }
        }
    }

    private fun applyPbxLayer(merged: MutableMap<String, String>, layer: Map<String, JsonElement>) {
        for ((key, element) in layer) {
            jsonSettingToString(element)?.let { value ->
                mergeSettingValue(merged, key, value)
            }
        }
    }

    private fun loadXcconfig(file: Path?): Map<String, String> {
        if (file == null || !Files.isRegularFile(file)) return emptyMap()
        val normalized = file.toAbsolutePath().normalize()
        xcconfigCache[normalized]?.let { return it }
        val parsed = linkedMapOf<String, String>()
        loadXcconfigRecursive(normalized, hashSetOf(), parsed)
        val immutable = parsed.toMap()
        xcconfigCache[normalized] = immutable
        return immutable
    }

    private fun loadXcconfigRecursive(file: Path?, visiting: MutableSet<Path>, out: MutableMap<String, String>) {
        if (file == null || !Files.isRegularFile(file)) return
        val normalized = file.toAbsolutePath().normalize()
        if (!visiting.add(normalized)) return
        try {
            val lines = Files.readAllLines(normalized, StandardCharsets.UTF_8)
            for (rawLine in lines) {
                val line = stripXcconfigComment(rawLine).trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#include")) {
                    val firstQuote = line.indexOf('"')
                    val lastQuote = line.lastIndexOf('"')
                    if (firstQuote >= 0 && lastQuote > firstQuote) {
                        val rel = line.substring(firstQuote + 1, lastQuote)
                        val included = normalized.parent.resolve(rel).normalize()
                        loadXcconfigRecursive(included, visiting, out)
                    }
                    continue
                }
                val eq = findXcconfigAssignmentIndex(line)
                if (eq <= 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                if (key.isNotEmpty()) {
                    if ('[' !in key && key in out) {
                        mergeSettingValue(out, key, value)
                    } else {
                        out[key] = value
                    }
                }
            }
        } catch (_: IOException) {
            // Best-effort xcconfig parsing.
        } finally {
            visiting.remove(normalized)
        }
    }

    private fun buildDerivedVars(sdkPlatform: String): Map<String, String> {
        val vars = linkedMapOf<String, String>()
        vars["CONFIGURATION"] = "Debug"
        vars["PLATFORM_NAME"] = sdkPlatform
        vars["EFFECTIVE_PLATFORM_NAME"] = when (sdkPlatform) {
            "iphonesimulator" -> "-iphonesimulator"
            "iphoneos" -> "-iphoneos"
            else -> ""
        }
        val configBuildDir = matchingConfigBuildDir(derivedData, sdkPlatform)
        if (configBuildDir != null) {
            configBuildDir.parent?.let { buildDir ->
                vars["BUILD_DIR"] = buildDir.toString()
                vars["PODS_BUILD_DIR"] = buildDir.toString()
            }
            vars["CONFIGURATION_BUILD_DIR"] = configBuildDir.toString()
            vars["PODS_CONFIGURATION_BUILD_DIR"] = configBuildDir.toString()
            vars["PODS_XCFRAMEWORKS_BUILD_DIR"] = configBuildDir.resolve("XCFrameworkIntermediates").toString()
        }
        return vars
    }

    internal fun expandVariables(
        input: String?,
        targetName: String,
        productName: String,
        settings: Map<String, String> = emptyMap(),
        extraVars: Map<String, String> = emptyMap()
    ): String {
        if (input.isNullOrEmpty() || '$' !in input) return input.orEmpty()
        var current = input
        for (pass in 0 until 6) {
            val matcher = BUILD_VAR.matcher(current)
            val out = StringBuilder()
            var changed = false
            while (matcher.find()) {
                val expr = matcher.group(1) ?: matcher.group(2)
                var varName = expr
                var modifier: String? = null
                val colon = expr.indexOf(':')
                if (colon > 0) {
                    varName = expr.substring(0, colon)
                    modifier = expr.substring(colon + 1)
                }
                var replacement = when (varName) {
                    "SRCROOT", "SOURCE_ROOT", "PROJECT_DIR" -> projectDir.toString()
                    "PODS_ROOT" -> settingTextOrDefault(settings, "PODS_ROOT", podsRoot().toString())
                    "TARGET_NAME" -> targetName
                    "PRODUCT_NAME" -> productName
                    else -> {
                        val fromExtra = extraVars[varName]
                        if (!fromExtra.isNullOrEmpty()) {
                            fromExtra
                        } else {
                            val fromSettings = settings[varName]
                            if (!fromSettings.isNullOrEmpty()) fromSettings else null
                        }
                    }
                }
                if (replacement != null && modifier != null) {
                    if (modifier == "c99extidentifier" || modifier == "rfc1034identifier") {
                        replacement = sanitizeModuleName(replacement)
                    } else if (modifier == "lower") {
                        replacement = replacement.lowercase(Locale.ROOT)
                    }
                }
                if (replacement != null) {
                    changed = true
                    matcher.appendReplacement(out, Matcher.quoteReplacement(replacement))
                } else {
                    matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)))
                }
            }
            matcher.appendTail(out)
            val next = out.toString()
            if (!changed || next == current) return next
            current = next
        }
        return current
    }

    private fun podsRoot(): Path {
        val direct = projectDir.resolve("Pods")
        if (Files.isDirectory(direct)) return direct
        projectDir.parent?.let { parent ->
            val sibling = parent.resolve("Pods")
            if (Files.isDirectory(sibling)) return sibling
        }
        return direct
    }

    private fun obj(id: String?): JsonObject {
        if (id.isNullOrEmpty()) return JsonObject()
        val value = objects.get(id)
        return if (value != null && value.isJsonObject) value.asJsonObject else JsonObject()
    }

    companion object {
        private const val COMMAND_TIMEOUT_SECONDS = 10L
        private val BUILD_VAR = Pattern.compile("\\$(?:\\{([^}]+)}|\\(([^)]+)\\))")

        @Throws(IOException::class)
        internal fun workspace(model: AppleWorkspaceModel, bundle: Path) {
            val contents = bundle.resolve("contents.xcworkspacedata")
            if (!Files.isRegularFile(contents)) {
                throw IOException("Missing contents.xcworkspacedata in $bundle")
            }
            discoverDerivedData(model.derivedDataRoot, bundle)?.let { model.assignWorkspaceDerivedData(it) }

            val root: Element = try {
                Files.newInputStream(contents).use { input ->
                    val factory = DocumentBuilderFactory.newInstance()
                    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
                    factory.newDocumentBuilder().parse(input).documentElement
                }
            } catch (e: ParserConfigurationException) {
                throw IOException("Invalid Xcode workspace: $contents", e)
            } catch (e: SAXException) {
                throw IOException("Invalid Xcode workspace: $contents", e)
            }

            val container = bundle.parent
            if (container.fileName?.toString()?.endsWith(".xcodeproj") == true) {
                model.addDependencyEntry(container)
            }
            walkWorkspace(model, root, container, container)
        }

        private fun walkWorkspace(model: AppleWorkspaceModel, parent: Element, container: Path, group: Path) {
            var child = parent.firstChild
            while (child != null) {
                ProgressManager.checkCanceled()
                if (child is Element) {
                    val location = child.getAttribute("location")
                    val path = resolveWorkspaceLocation(location, container, group)
                    if (path != null) {
                        if (child.tagName == "Group") {
                            walkWorkspace(model, child, container, path)
                        } else if (child.tagName == "FileRef" && path.fileName != null) {
                            val fileName = path.fileName.toString()
                            if (AppleWorkspaceModel.isEntry(fileName)) {
                                model.addDependencyEntry(path)
                            } else if (Files.isDirectory(path) && Files.isRegularFile(path.resolve("Package.swift"))) {
                                model.addLocalPackage(path)
                            }
                        }
                    }
                }
                child = child.nextSibling
            }
        }

        private fun resolveWorkspaceLocation(location: String?, container: Path, group: Path): Path? {
            if (location.isNullOrEmpty()) return group
            val colon = location.indexOf(':')
            if (colon < 0) return group
            val kind = location.substring(0, colon)
            val value = location.substring(colon + 1)
            return when (kind) {
                "group" -> group.resolve(value).normalize()
                "container" -> container.resolve(value).normalize()
                "absolute" -> Path.of(value).normalize()
                else -> null
            }
        }

        @Throws(IOException::class)
        internal fun project(model: AppleWorkspaceModel, bundle: Path) {
            val parsed = propertyList(bundle.resolve("project.pbxproj"))
            val objects = parsed.getAsJsonObject("objects")
            val rootId = text(parsed, "rootObject")
            if (objects == null || !objects.has(rootId)) {
                throw IOException("Missing Xcode project objects: $bundle")
            }
            val root = objects.getAsJsonObject(rootId)
            val projectDir = bundle.parent.resolve(text(root, "projectDirPath")).normalize()
            val derived = discoverDerivedData(model.derivedDataRoot, bundle) ?: model.workspaceDerivedData
            val reader = XcodeProjectReader(model, projectDir, objects, derived)
            reader.walkGroup(text(root, "mainGroup"), projectDir, hashSetOf())

            val localPackages = linkedSetOf<Path>()
            reader.readProjectsAndPackages(root, localPackages)

            val targets = reader.readTargets(root)
            val remoteCheckouts = linkedSetOf<Path>()
            derived?.checkoutsDir?.let { remoteCheckouts.add(it) }
            val projectName = bundle.fileName.toString().replaceFirst(Regex("\\.xcodeproj$"), "")
            model.addProject(
                AppleWorkspaceModel.ProjectInfo(
                    name = projectName,
                    entry = bundle,
                    rootDir = projectDir,
                    targets = targets,
                    localPackageDirs = localPackages.toSet(),
                    remoteCheckoutDirs = remoteCheckouts.toSet(),
                    derivedDataDir = derived?.derivedDataDir,
                    indexStorePath = derived?.indexStorePath,
                    derivedProductDirs = derived?.productDirs ?: emptyList()
                )
            )
        }

        internal fun discoverDerivedData(derivedDataRoot: Path?, entry: Path): DerivedDataInfo? {
            if (derivedDataRoot == null || !Files.isDirectory(derivedDataRoot)) return null
            val baseName = entry.fileName.toString().replaceFirst(Regex("\\.(xcodeproj|xcworkspace)$"), "")
            val realEntry = try {
                entry.toRealPath()
            } catch (_: IOException) {
                return null
            }
            try {
                Files.list(derivedDataRoot).use { caches ->
                    val matching = caches.filter { it.fileName.toString().startsWith("$baseName-") }.sorted().toList()
                    for (cache in matching) {
                        ProgressManager.checkCanceled()
                        val info = cache.resolve("info.plist")
                        if (!Files.isRegularFile(info)) continue
                        try {
                            val owner = plutil(info, "-extract", "WorkspacePath", "raw").trim()
                            if (owner.isEmpty()) continue
                            val ownerPath = Path.of(owner)
                            if (!Files.exists(ownerPath) || realEntry != ownerPath.toRealPath()) continue

                            val checkouts = cache.resolve("SourcePackages/checkouts")
                            var indexStore = cache.resolve("Index.noindex/DataStore")
                            if (!Files.isDirectory(indexStore)) {
                                indexStore = cache.resolve("Index/DataStore")
                            }
                            val productDirs = mutableListOf<Path>()
                            val buildProducts = cache.resolve("Build/Products")
                            if (Files.isDirectory(buildProducts)) {
                                Files.list(buildProducts).use { products ->
                                    products.filter(Files::isDirectory).sorted().forEach(productDirs::add)
                                }
                            }
                            return DerivedDataInfo(
                                derivedDataDir = cache,
                                checkoutsDir = if (Files.isDirectory(checkouts)) checkouts else null,
                                indexStorePath = if (Files.isDirectory(indexStore)) indexStore else null,
                                productDirs = productDirs.toList()
                            )
                        } catch (_: IOException) {
                            // Ignore stale or invalid DerivedData entries.
                        } catch (_: IllegalArgumentException) {
                            // Ignore stale or invalid DerivedData entries.
                        }
                    }
                }
            } catch (_: IOException) {
                // DerivedData is optional.
            }
            return null
        }

        private fun matchesXcconfigCondition(condition: String, sdkPlatform: String): Boolean {
            val lower = condition.lowercase(Locale.ROOT)
            val sdkIdx = lower.indexOf("sdk=")
            if (sdkIdx < 0) return false
            val end = lower.indexOf(']', sdkIdx)
            var sdkPattern = if (end > sdkIdx) lower.substring(sdkIdx + 4, end).trim() else lower.substring(sdkIdx + 4)
            if (sdkPattern.endsWith("*")) sdkPattern = sdkPattern.substring(0, sdkPattern.length - 1)
            if (sdkPattern.isEmpty()) return false
            return sdkPlatform.startsWith(sdkPattern) ||
                (sdkPlatform == "iphonesimulator" && sdkPattern == "iphone") ||
                (sdkPlatform == "iphoneos" && sdkPattern == "iphone")
        }

        private fun mergeSettingValue(target: MutableMap<String, String>, key: String, nextValue: String?) {
            if (nextValue == null) return
            val previous = target[key].orEmpty()
            val resolved = nextValue
                .replace("$(inherited)", previous)
                .replace("\${inherited}", previous)
                .trim()
            target[key] = resolved
        }

        private fun jsonSettingToString(element: JsonElement?): String? {
            if (element == null || element.isJsonNull) return null
            if (element.isJsonPrimitive) return element.asString
            if (element.isJsonArray) {
                val parts = mutableListOf<String>()
                for (item in element.asJsonArray) {
                    if (!item.isJsonPrimitive) continue
                    val raw = item.asString
                    if (raw.isEmpty()) continue
                    val hasWhitespace = raw.any { Character.isWhitespace(it) }
                    if (hasWhitespace && !raw.startsWith("\"") && !raw.endsWith("\"")) {
                        parts.add("\"$raw\"")
                    } else {
                        parts.add(raw)
                    }
                }
                return parts.joinToString(" ")
            }
            return null
        }

        private fun findXcconfigAssignmentIndex(line: String): Int {
            var bracketDepth = 0
            for (i in line.indices) {
                when (line[i]) {
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    '=' -> if (bracketDepth == 0) return i
                }
            }
            return -1
        }

        private fun stripXcconfigComment(line: String): String {
            var inQuotes = false
            for (i in line.indices) {
                val c = line[i]
                if (c == '"' && (i == 0 || line[i - 1] != '\\')) {
                    inQuotes = !inQuotes
                } else if (!inQuotes && c == '/' && i + 1 < line.length && line[i + 1] == '/') {
                    if (i == 0 || line[i - 1] != ':') {
                        return line.substring(0, i)
                    }
                }
            }
            return line
        }

        private fun matchingConfigBuildDir(derived: DerivedDataInfo?, sdkPlatform: String): Path? {
            if (derived == null || derived.productDirs.isEmpty()) return null
            val exact = when (sdkPlatform) {
                "iphonesimulator" -> "Debug-iphonesimulator"
                "iphoneos" -> "Debug-iphoneos"
                else -> "Debug"
            }
            for (dir in derived.productDirs) {
                val name = dir.fileName?.toString().orEmpty()
                if (name.equals(exact, ignoreCase = true)) return dir
            }
            val suffix = when (sdkPlatform) {
                "iphonesimulator" -> "-iphonesimulator"
                "iphoneos" -> "-iphoneos"
                else -> ""
            }
            for (dir in derived.productDirs) {
                val name = dir.fileName?.toString().orEmpty().lowercase(Locale.ROOT)
                if (suffix.isEmpty()) {
                    if ("-iphone" !in name) return dir
                } else if (name.endsWith(suffix)) {
                    return dir
                }
            }
            return null
        }

        private fun settingText(settings: Map<String, String>, key: String): String = settings[key].orEmpty()

        private fun settingTextOrDefault(settings: Map<String, String>, key: String, fallback: String): String {
            val value = settings[key]
            return if (value.isNullOrEmpty() || '$' in value) fallback else value
        }

        internal fun tokenizeShellArgs(input: String?): List<String> {
            if (input.isNullOrEmpty()) return emptyList()
            val tokens = mutableListOf<String>()
            val current = StringBuilder()
            var inDouble = false
            var inSingle = false
            var hasToken = false
            var i = 0
            while (i < input.length) {
                val c = input[i]
                when {
                    c == '\\' && !inSingle && i + 1 < input.length -> {
                        current.append(input[++i])
                        hasToken = true
                    }
                    c == '"' && !inSingle -> {
                        inDouble = !inDouble
                        hasToken = true
                    }
                    c == '\'' && !inDouble -> {
                        inSingle = !inSingle
                        hasToken = true
                    }
                    Character.isWhitespace(c) && !inDouble && !inSingle -> {
                        if (hasToken) {
                            tokens.add(current.toString())
                            current.setLength(0)
                            hasToken = false
                        }
                    }
                    else -> {
                        current.append(c)
                        hasToken = true
                    }
                }
                i++
            }
            if (hasToken) {
                tokens.add(current.toString())
            }
            return tokens
        }

        private fun sanitizeModuleName(raw: String?): String {
            if (raw.isNullOrEmpty()) return ""
            return buildString(raw.length) {
                for (c in raw) {
                    append(if (Character.isLetterOrDigit(c) || c == '_') c else '_')
                }
            }
        }

        @Throws(IOException::class)
        private fun propertyList(path: Path): JsonObject {
            if (!Files.isRegularFile(path)) throw IOException("Missing $path")
            return try {
                JsonParser.parseString(plutil(path, "-convert", "json")).asJsonObject
            } catch (e: JsonParseException) {
                throw IOException("Invalid Xcode project: $path", e)
            } catch (e: IllegalStateException) {
                throw IOException("Invalid Xcode project: $path", e)
            }
        }

        @Throws(IOException::class)
        private fun plutil(path: Path, vararg arguments: String): String {
            val command = buildList {
                add("/usr/bin/plutil")
                addAll(arguments)
                add("-o")
                add("-")
                add("--")
                add(path.toString())
            }
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            return try {
                process.inputStream.use { output ->
                    val value = String(output.readAllBytes(), StandardCharsets.UTF_8)
                    if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        throw IOException("Timed out running plutil on $path")
                    }
                    if (process.exitValue() != 0) throw IOException(value.trim())
                    value
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Xcode project import interrupted", e)
            } finally {
                process.destroy()
            }
        }

        private fun text(obj: JsonObject, key: String): String {
            val value = obj.get(key)
            return if (value != null && value.isJsonPrimitive) value.asString else ""
        }

        private fun strings(obj: JsonObject, key: String): List<String> {
            val value = obj.get(key)
            if (value == null || !value.isJsonArray) return emptyList()
            return value.asJsonArray.mapNotNull { el -> if (el.isJsonPrimitive) el.asString else null }
        }
    }
}
