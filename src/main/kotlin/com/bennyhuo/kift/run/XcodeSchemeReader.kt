package com.bennyhuo.kift.run

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Discovers runnable and testable Xcode schemes (`.xcscheme`) for workspaces and projects,
 * including modern Xcode Test Plans (`<TestPlanReference>`) and `xcschememanagement.plist` visibility.
 */
object XcodeSchemeReader {
    data class SchemeInfo(
        val name: String,
        val buildConfiguration: String,
        val buildableName: String,
        val blueprintName: String,
        val schemeFile: Path?,
        val productKind: AppleWorkspaceModel.ProductKind = AppleWorkspaceModel.ProductKind.APPLICATION,
        val testPlans: List<String> = emptyList(),
        val defaultTestPlan: String? = null,
        val fromPods: Boolean = false
    )

    private val SECONDARY_SUFFIX_TOKENS = listOf(
        "test", "tests", "uitest", "uitests", "consistency", "benchmark", "instruments"
    )

    fun discoverRunnableSchemes(
        snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        includeHiddenPods: Boolean = false
    ): List<SchemeInfo> {
        val entryIsPods = isPodsProject(snapshot.entry)
        val primaryBundles = LinkedHashSet<Path>()
        val podsBundles = LinkedHashSet<Path>()
        primaryBundles.add(snapshot.entry)
        for (proj in snapshot.projects) {
            if (!entryIsPods && isPodsProject(proj.entry)) {
                podsBundles.add(proj.entry)
            } else {
                primaryBundles.add(proj.entry)
            }
        }

        val discovered = collectSchemes(primaryBundles, podsBundles, testableOnly = false, includeHiddenPods = includeHiddenPods)
        if (discovered.isNotEmpty()) {
            val targetsByName = buildMap<String, AppleWorkspaceModel.TargetInfo> {
                for (proj in snapshot.projects) {
                    if (!entryIsPods && isPodsProject(proj.entry)) continue
                    for (target in proj.targets) {
                        putIfAbsent(target.name.lowercase(Locale.ROOT), target)
                    }
                }
            }
            val enriched = discovered.map { info ->
                val matched = targetsByName[info.blueprintName.lowercase(Locale.ROOT)]
                    ?: targetsByName[info.name.lowercase(Locale.ROOT)]
                if (matched != null) info.copy(productKind = matched.productKind) else info
            }
            return sortSchemes(snapshot.displayName, enriched)
        }

        // Synthetic fallback when no shared/user `.xcscheme` files exist yet.
        val fallback = mutableListOf<SchemeInfo>()
        for (proj in snapshot.projects) {
            if (!entryIsPods && isPodsProject(proj.entry)) continue
            for (target in proj.targets) {
                if (target.testTarget || target.swiftFiles.isEmpty() && target.cLikeFiles.isEmpty()) continue
                fallback.add(
                    SchemeInfo(
                        name = target.name,
                        buildConfiguration = "Debug",
                        buildableName = "${target.name}.app",
                        blueprintName = target.name,
                        schemeFile = null,
                        productKind = target.productKind
                    )
                )
            }
        }
        return sortSchemes(snapshot.displayName, fallback.distinctBy { it.name })
    }

    /**
     * Lightweight scheme discovery directly from an `.xcworkspace` or `.xcodeproj` path on disk,
     * used by the Run Configuration editor when selecting arbitrary external workspaces.
     */
    fun discoverRunnableSchemes(entry: Path, includeHiddenPods: Boolean = false): List<SchemeInfo> {
        val normalized = entry.toAbsolutePath().normalize()
        if (!Files.exists(normalized)) return emptyList()
        val (primaryBundles, podsBundles) = collectEntryBundles(normalized)
        val displayName = normalized.fileName?.toString().orEmpty()
            .replaceFirst(Regex("\\.(xcworkspace|xcodeproj)$"), "")
        return sortSchemes(
            displayName,
            collectSchemes(primaryBundles, podsBundles, testableOnly = false, includeHiddenPods = includeHiddenPods)
        )
    }

    /**
     * Discovers Xcode schemes that contain at least one enabled `<TestableReference>` or
     * `<TestPlanReference>` in `<TestAction>`, falling back to unit/UI test targets in [snapshot].
     */
    fun discoverTestableSchemes(
        snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        includeHiddenPods: Boolean = false
    ): List<SchemeInfo> {
        val entryIsPods = isPodsProject(snapshot.entry)
        val primaryBundles = LinkedHashSet<Path>()
        val podsBundles = LinkedHashSet<Path>()
        primaryBundles.add(snapshot.entry)
        for (proj in snapshot.projects) {
            if (!entryIsPods && isPodsProject(proj.entry)) {
                podsBundles.add(proj.entry)
            } else {
                primaryBundles.add(proj.entry)
            }
        }

        val discovered = collectSchemes(primaryBundles, podsBundles, testableOnly = true, includeHiddenPods = includeHiddenPods)
        if (discovered.isNotEmpty()) {
            return sortSchemes(snapshot.displayName, discovered)
        }

        val fallback = mutableListOf<SchemeInfo>()
        for (proj in snapshot.projects) {
            if (!entryIsPods && isPodsProject(proj.entry)) continue
            for (target in proj.targets) {
                if (!target.testTarget) continue
                fallback.add(
                    SchemeInfo(
                        name = target.name,
                        buildConfiguration = "Debug",
                        buildableName = "${target.name}.xctest",
                        blueprintName = target.name,
                        schemeFile = null,
                        productKind = AppleWorkspaceModel.ProductKind.UNIT_TEST
                    )
                )
            }
        }
        return sortSchemes(snapshot.displayName, fallback.distinctBy { it.name })
    }

    fun discoverTestableSchemes(entry: Path, includeHiddenPods: Boolean = false): List<SchemeInfo> {
        val normalized = entry.toAbsolutePath().normalize()
        if (!Files.exists(normalized)) return emptyList()
        val (primaryBundles, podsBundles) = collectEntryBundles(normalized)
        val displayName = normalized.fileName?.toString().orEmpty()
            .replaceFirst(Regex("\\.(xcworkspace|xcodeproj)$"), "")
        return sortSchemes(
            displayName,
            collectSchemes(primaryBundles, podsBundles, testableOnly = true, includeHiddenPods = includeHiddenPods)
        )
    }

    /**
     * Selects visible runnable app schemes for auto-syncing into `Xcode App (Kift)` Run Configurations.
     * Preserves all non-hidden project schemes in priority order without truncating secondary app variants.
     */
    fun selectAutoSyncSchemes(
        snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        schemes: List<SchemeInfo>
    ): List<SchemeInfo> {
        if (schemes.isEmpty()) return emptyList()
        return sortSchemes(snapshot.displayName, schemes).distinctBy { it.name.lowercase(Locale.ROOT) }
    }

    /**
     * Selects visible testable schemes for auto-syncing into `Xcode Test (Kift)` Run Configurations.
     */
    fun selectAutoSyncTestSchemes(
        snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        schemes: List<SchemeInfo>
    ): List<SchemeInfo> {
        if (schemes.isEmpty()) return emptyList()
        return sortSchemes(snapshot.displayName, schemes).distinctBy { it.name.lowercase(Locale.ROOT) }
    }

    private fun isPodsProject(path: Path): Boolean =
        path.fileName?.toString().equals("Pods.xcodeproj", ignoreCase = true)

    private fun isSecondarySchemeName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return SECONDARY_SUFFIX_TOKENS.any { token -> lower.contains(token) }
    }

    private fun sortSchemes(preferredName: String, schemes: List<SchemeInfo>): List<SchemeInfo> =
        schemes.sortedWith(
            compareBy<SchemeInfo> { it.fromPods }
                .thenBy { !it.name.equals(preferredName, ignoreCase = true) }
                .thenBy { it.productKind != AppleWorkspaceModel.ProductKind.APPLICATION }
                .thenBy { isSecondarySchemeName(it.name) }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )

    private fun collectEntryBundles(normalized: Path): Pair<LinkedHashSet<Path>, LinkedHashSet<Path>> {
        val primaryBundles = LinkedHashSet<Path>()
        val podsBundles = LinkedHashSet<Path>()
        primaryBundles.add(normalized)
        val fileName = normalized.fileName?.toString().orEmpty()
        if (fileName.endsWith(".xcworkspace", ignoreCase = true)) {
            for (proj in parseWorkspaceProjectEntries(normalized, includePods = true)) {
                if (isPodsProject(proj)) {
                    podsBundles.add(proj)
                } else {
                    primaryBundles.add(proj)
                }
            }
        }
        return primaryBundles to podsBundles
    }

    private fun collectSchemes(
        primaryBundles: Collection<Path>,
        podsBundles: Collection<Path>,
        testableOnly: Boolean,
        includeHiddenPods: Boolean
    ): List<SchemeInfo> {
        val byName = LinkedHashMap<String, SchemeInfo>()
        // Primary workspace/project schemes: include all shared & user schemes unless explicitly hidden.
        collectFromBundles(
            bundles = primaryBundles,
            out = byName,
            testableOnly = testableOnly,
            fromPods = false,
            defaultVisible = true,
            includeHidden = false
        )
        // Pods.xcodeproj schemes: hidden by default in CocoaPods xcschememanagement.plist;
        // auto-sync includes only schemes explicitly marked isShown=true, while editor dropdowns
        // can opt into all runnable/testable Pods schemes (e.g. CocoaPods test_specs).
        if (podsBundles.isNotEmpty()) {
            collectFromBundles(
                bundles = podsBundles,
                out = byName,
                testableOnly = testableOnly,
                fromPods = true,
                defaultVisible = false,
                includeHidden = includeHiddenPods
            )
        }
        return byName.values.toList()
    }

    private fun collectFromBundles(
        bundles: Collection<Path>,
        out: MutableMap<String, SchemeInfo>,
        testableOnly: Boolean,
        fromPods: Boolean,
        defaultVisible: Boolean,
        includeHidden: Boolean
    ) {
        val visibilityByBundle = bundles.associateWith { readSchemeVisibility(it) }
        for (bundle in bundles) {
            val visibility = visibilityByBundle[bundle].orEmpty()
            val sharedDir = bundle.resolve("xcshareddata/xcschemes")
            collectSchemesInDir(sharedDir, out, testableOnly, fromPods, visibility, defaultVisible, includeHidden)
        }
        for (bundle in bundles) {
            val visibility = visibilityByBundle[bundle].orEmpty()
            val userDataDir = bundle.resolve("xcuserdata")
            if (Files.isDirectory(userDataDir)) {
                try {
                    Files.list(userDataDir).use { users ->
                        for (userDir in users.sorted().toList()) {
                            if (userDir.fileName?.toString()?.endsWith(".xcuserdatad") == true) {
                                collectSchemesInDir(
                                    userDir.resolve("xcschemes"),
                                    out,
                                    testableOnly,
                                    fromPods,
                                    visibility,
                                    defaultVisible,
                                    includeHidden
                                )
                            }
                        }
                    }
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun collectSchemesInDir(
        dir: Path,
        out: MutableMap<String, SchemeInfo>,
        testableOnly: Boolean,
        fromPods: Boolean,
        visibility: Map<String, Boolean>,
        defaultVisible: Boolean,
        includeHidden: Boolean
    ) {
        if (!Files.isDirectory(dir)) return
        try {
            Files.list(dir).use { entries ->
                for (file in entries.sorted().toList()) {
                    val fileName = file.fileName?.toString().orEmpty()
                    if (!fileName.endsWith(".xcscheme", ignoreCase = true) || !Files.isRegularFile(file)) continue
                    val schemeName = fileName.removeSuffix(".xcscheme")
                    val shown = visibility[schemeName.lowercase(Locale.ROOT)] ?: defaultVisible
                    if (!includeHidden && !shown) continue
                    val parsed = if (testableOnly) {
                        parseTestableSchemeFile(file, fromPods)
                    } else {
                        parseSchemeFile(file, fromPods)
                    }
                    if (parsed != null) {
                        out.putIfAbsent(parsed.name, parsed)
                    }
                }
            }
        } catch (_: IOException) {
        }
    }

    /**
     * Parses `xcuserdata/<user>.xcuserdatad/xcschemes/xcschememanagement.plist` to determine which
     * schemes Xcode displays (`isShown = true`) vs hides (`isShown = false`).
     */
    internal fun readSchemeVisibility(bundle: Path): Map<String, Boolean> {
        val userDataDir = bundle.resolve("xcuserdata")
        if (!Files.isDirectory(userDataDir)) return emptyMap()
        val result = linkedMapOf<String, Boolean>()
        try {
            Files.list(userDataDir).use { users ->
                for (userDir in users.sorted().toList()) {
                    if (userDir.fileName?.toString()?.endsWith(".xcuserdatad") != true) continue
                    val plist = userDir.resolve("xcschemes/xcschememanagement.plist")
                    if (!Files.isRegularFile(plist)) continue
                    parseSchemeManagementPlist(plist, result)
                }
            }
        } catch (_: IOException) {
        }
        return result
    }

    private fun parseSchemeManagementPlist(plistFile: Path, out: MutableMap<String, Boolean>) {
        try {
            val doc = newPlistXmlBuilder().parse(plistFile.toFile())
            val rootDict = firstChildElement(doc.documentElement, "dict") ?: return
            val userStateDict = findPlistDictValue(rootDict, "SchemeUserState") ?: return
            var child = userStateDict.firstChild
            var currentKey: String? = null
            while (child != null) {
                if (child.nodeType == Node.ELEMENT_NODE) {
                    val el = child as Element
                    when (el.tagName) {
                        "key" -> currentKey = el.textContent?.trim()
                        "dict" -> {
                            val rawKey = currentKey
                            currentKey = null
                            if (!rawKey.isNullOrEmpty()) {
                                val normalizedName = normalizeSchemeManagementKey(rawKey)
                                val isShown = findPlistBooleanValue(el, "isShown")
                                if (normalizedName.isNotEmpty() && isShown != null) {
                                    // If any user explicitly marks a scheme shown, prefer true.
                                    val prev = out[normalizedName]
                                    if (prev == null || isShown) {
                                        out[normalizedName] = isShown
                                    }
                                }
                            }
                        }
                        else -> currentKey = null
                    }
                }
                child = child.nextSibling
            }
        } catch (_: Exception) {
            // Ignore malformed or binary plists safely.
        }
    }

    private fun normalizeSchemeManagementKey(rawKey: String): String {
        val withoutScope = rawKey.substringBefore("#^#")
        val withoutExt = if (withoutScope.endsWith(".xcscheme", ignoreCase = true)) {
            withoutScope.dropLast(".xcscheme".length)
        } else {
            withoutScope
        }
        return withoutExt.lowercase(Locale.ROOT)
    }

    private fun firstChildElement(parent: Element?, tagName: String): Element? {
        var child = parent?.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE && (child as Element).tagName == tagName) {
                return child
            }
            child = child.nextSibling
        }
        return null
    }

    private fun findPlistDictValue(dict: Element, key: String): Element? {
        var child = dict.firstChild
        var matched = false
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) {
                val el = child as Element
                if (el.tagName == "key") {
                    matched = el.textContent?.trim() == key
                } else if (matched) {
                    return if (el.tagName == "dict") el else null
                }
            }
            child = child.nextSibling
        }
        return null
    }

    private fun findPlistBooleanValue(dict: Element, key: String): Boolean? {
        var child = dict.firstChild
        var matched = false
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) {
                val el = child as Element
                if (el.tagName == "key") {
                    matched = el.textContent?.trim() == key
                } else if (matched) {
                    return when (el.tagName) {
                        "true" -> true
                        "false" -> false
                        else -> null
                    }
                }
            }
            child = child.nextSibling
        }
        return null
    }

    internal fun parseTestableSchemeFile(schemeFile: Path, fromPods: Boolean = false): SchemeInfo? {
        val schemeName = schemeFile.fileName?.toString()?.removeSuffix(".xcscheme") ?: return null
        return try {
            val doc = newXmlBuilder().parse(schemeFile.toFile())
            val tests = doc.getElementsByTagName("TestAction")
            if (tests.length == 0) return null
            val testAction = tests.item(0) as? Element ?: return null
            val buildConfig = testAction.getAttribute("buildConfiguration").ifBlank { "Debug" }

            // 1. Modern Xcode Test Plans (`<TestPlans><TestPlanReference .../></TestPlans>`).
            val testPlans = LinkedHashSet<String>()
            var defaultTestPlan: String? = null
            val planRefs = testAction.getElementsByTagName("TestPlanReference")
            for (i in 0 until planRefs.length) {
                val planEl = planRefs.item(i) as? Element ?: continue
                val planName = extractTestPlanName(planEl.getAttribute("reference")) ?: continue
                testPlans.add(planName)
                if (planEl.getAttribute("default").equals("YES", ignoreCase = true)) {
                    defaultTestPlan = planName
                }
            }
            if (defaultTestPlan == null && testPlans.isNotEmpty()) {
                defaultTestPlan = testPlans.first()
            }

            // 2. Classic `<Testables><TestableReference skipped="NO">` targets.
            var buildableName: String? = null
            var blueprintName: String? = null
            val testableRefs = testAction.getElementsByTagName("TestableReference")
            for (i in 0 until testableRefs.length) {
                val testable = testableRefs.item(i) as? Element ?: continue
                if (testable.getAttribute("skipped").equals("YES", ignoreCase = true)) continue
                val refs = testable.getElementsByTagName("BuildableReference")
                for (j in 0 until refs.length) {
                    val ref = refs.item(j) as? Element ?: continue
                    buildableName = ref.getAttribute("BuildableName").orEmpty()
                    blueprintName = ref.getAttribute("BlueprintName").ifBlank { schemeName }
                    break
                }
                if (blueprintName != null) break
            }

            if (blueprintName == null && testPlans.isEmpty()) {
                return null
            }

            val resolvedBlueprint = blueprintName ?: defaultTestPlan ?: schemeName
            val resolvedBuildable = buildableName?.takeIf { it.isNotBlank() }
                ?: if (testPlans.isNotEmpty()) "$resolvedBlueprint.xctestplan" else "$resolvedBlueprint.xctest"
            SchemeInfo(
                name = schemeName,
                buildConfiguration = buildConfig,
                buildableName = resolvedBuildable,
                blueprintName = resolvedBlueprint,
                schemeFile = schemeFile,
                productKind = AppleWorkspaceModel.ProductKind.UNIT_TEST,
                testPlans = testPlans.toList(),
                defaultTestPlan = defaultTestPlan,
                fromPods = fromPods
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun extractTestPlanName(reference: String?): String? {
        if (reference.isNullOrBlank()) return null
        val afterPrefix = reference.substringAfter(':', reference)
        val fileName = afterPrefix.substringAfterLast('/')
        if (fileName.isBlank()) return null
        return if (fileName.endsWith(".xctestplan", ignoreCase = true)) {
            fileName.dropLast(".xctestplan".length).ifBlank { null }
        } else {
            fileName
        }
    }

    internal fun parseSchemeFile(schemeFile: Path, fromPods: Boolean = false): SchemeInfo? {
        val schemeName = schemeFile.fileName?.toString()?.removeSuffix(".xcscheme") ?: return null
        return try {
            val doc = newXmlBuilder().parse(schemeFile.toFile())
            val launches = doc.getElementsByTagName("LaunchAction")
            if (launches.length == 0) return null
            val launch = launches.item(0) as? Element ?: return null
            val buildConfig = launch.getAttribute("buildConfiguration").ifBlank { "Debug" }

            val runnables = launch.getElementsByTagName("BuildableProductRunnable")
            for (i in 0 until runnables.length) {
                val runnable = runnables.item(i) as? Element ?: continue
                val refs = runnable.getElementsByTagName("BuildableReference")
                for (j in 0 until refs.length) {
                    val ref = refs.item(j) as? Element ?: continue
                    val buildableName = ref.getAttribute("BuildableName").orEmpty()
                    val productKind = AppleWorkspaceModel.ProductKind.fromBuildableName(buildableName)
                    if (productKind == AppleWorkspaceModel.ProductKind.APPLICATION ||
                        productKind == AppleWorkspaceModel.ProductKind.APP_EXTENSION ||
                        productKind == AppleWorkspaceModel.ProductKind.COMMAND_LINE_TOOL
                    ) {
                        val blueprintName = ref.getAttribute("BlueprintName").ifBlank { schemeName }
                        return SchemeInfo(
                            name = schemeName,
                            buildConfiguration = buildConfig,
                            buildableName = buildableName,
                            blueprintName = blueprintName,
                            schemeFile = schemeFile,
                            productKind = productKind,
                            fromPods = fromPods
                        )
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseWorkspaceProjectEntries(workspaceDir: Path, includePods: Boolean): List<Path> {
        val contentsFile = workspaceDir.resolve("contents.xcworkspacedata")
        if (!Files.isRegularFile(contentsFile)) return emptyList()
        val results = mutableListOf<Path>()
        val workspaceParent = workspaceDir.parent ?: workspaceDir
        try {
            val doc = newXmlBuilder().parse(contentsFile.toFile())
            val refs = doc.getElementsByTagName("FileRef")
            for (i in 0 until refs.length) {
                val el = refs.item(i) as? Element ?: continue
                val location = el.getAttribute("location").orEmpty()
                val colon = location.indexOf(':')
                if (colon <= 0) continue
                val scheme = location.substring(0, colon)
                val rel = location.substring(colon + 1)
                if (!rel.endsWith(".xcodeproj", ignoreCase = true)) continue
                if (!includePods &&
                    (rel.equals("Pods/Pods.xcodeproj", ignoreCase = true) || rel.endsWith("/Pods.xcodeproj", ignoreCase = true))
                ) {
                    continue
                }
                val resolved = when (scheme) {
                    "group", "container" -> workspaceParent.resolve(rel).normalize()
                    "absolute" -> Path.of(rel).normalize()
                    else -> continue
                }
                if (Files.isDirectory(resolved)) {
                    results.add(resolved)
                }
            }
        } catch (_: Exception) {
        }
        return results
    }

    private fun newXmlBuilder() = DocumentBuilderFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        isXIncludeAware = false
        isExpandEntityReferences = false
    }.newDocumentBuilder()

    /**
     * Apple XML plists carry a standard `<!DOCTYPE plist ...>` declaration; disable external DTD
     * and entity resolution rather than rejecting DOCTYPE outright.
     */
    private fun newPlistXmlBuilder() = DocumentBuilderFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        isXIncludeAware = false
        isExpandEntityReferences = false
    }.newDocumentBuilder()
}
