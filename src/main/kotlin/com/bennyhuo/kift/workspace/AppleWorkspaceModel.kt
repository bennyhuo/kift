package com.bennyhuo.kift.workspace

import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet
import java.util.Locale

/**
 * Immutable data model and loader for Apple workspaces (Xcode workspaces, Xcode projects, and SwiftPM packages).
 */
class AppleWorkspaceModel private constructor(derivedDataRoot: Path?) {
    enum class Kind {
        XCWORKSPACE,
        XCODEPROJ,
        SWIFT_PACKAGE
    }

    enum class ProductKind {
        APPLICATION,
        APP_EXTENSION,
        UNIT_TEST,
        UI_TEST,
        FRAMEWORK,
        LIBRARY,
        COMMAND_LINE_TOOL,
        BUNDLE,
        OTHER;

        companion object {
            fun fromProductType(productType: String?, testTarget: Boolean = false): ProductKind {
                val normalized = productType?.trim().orEmpty().lowercase(Locale.ROOT)
                return when {
                    normalized.startsWith("com.apple.product-type.application") -> APPLICATION
                    normalized.startsWith("com.apple.product-type.app-extension") ||
                        normalized == "com.apple.product-type.extensionkit-extension" -> APP_EXTENSION
                    normalized.startsWith("com.apple.product-type.bundle.ui-testing") -> UI_TEST
                    normalized.startsWith("com.apple.product-type.bundle.unit-test") || testTarget -> UNIT_TEST
                    normalized.startsWith("com.apple.product-type.framework") -> FRAMEWORK
                    normalized.startsWith("com.apple.product-type.library") -> LIBRARY
                    normalized == "com.apple.product-type.tool" -> COMMAND_LINE_TOOL
                    normalized.startsWith("com.apple.product-type.bundle") -> BUNDLE
                    else -> OTHER
                }
            }

            fun fromBuildableName(buildableName: String?): ProductKind {
                val name = buildableName?.trim().orEmpty()
                if (name.isEmpty()) return OTHER
                val lower = name.lowercase(Locale.ROOT)
                return when {
                    lower.endsWith(".app") -> APPLICATION
                    lower.endsWith(".appex") -> APP_EXTENSION
                    lower.endsWith(".xctest") -> UNIT_TEST
                    lower.endsWith(".framework") -> FRAMEWORK
                    lower.endsWith(".a") || lower.endsWith(".dylib") -> LIBRARY
                    lower.endsWith(".bundle") -> BUNDLE
                    '.' !in name -> COMMAND_LINE_TOOL
                    else -> OTHER
                }
            }

            fun fromStoredName(raw: String?): ProductKind? {
                val trimmed = raw?.trim().orEmpty()
                if (trimmed.isEmpty()) return null
                return entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
            }
        }
    }

    data class TargetInfo(
        val id: String,
        val name: String,
        val moduleName: String,
        val projectDir: Path,
        val sdkPlatform: String,
        val deploymentTarget: String,
        val swiftFiles: List<Path>,
        val cLikeFiles: List<Path>,
        val headerSearchPaths: List<Path>,
        val frameworkSearchPaths: List<Path>,
        val bridgingHeader: Path?,
        val dependencies: Set<String>,
        val swiftIncludePaths: List<Path> = emptyList(),
        val swiftFlags: List<String> = emptyList(),
        val cFlags: List<String> = emptyList(),
        val testTarget: Boolean = false,
        val definesModule: Boolean = false,
        val moduleMapFile: Path? = null,
        val productType: String = ""
    ) {
        val productKind: ProductKind
            get() = ProductKind.fromProductType(productType, testTarget)

        fun totalSourceCount(): Int = swiftFiles.size + cLikeFiles.size
    }

    data class ProjectInfo(
        val name: String,
        val entry: Path,
        val rootDir: Path?,
        val targets: List<TargetInfo>,
        val localPackageDirs: Set<Path>,
        val remoteCheckoutDirs: Set<Path>,
        val derivedDataDir: Path?,
        val indexStorePath: Path?,
        val derivedProductDirs: List<Path>
    )

    data class WorkspaceSnapshot(
        val entry: Path,
        val workspaceRoot: Path,
        val displayName: String,
        val kind: Kind,
        val projects: List<ProjectInfo>,
        val mountRoots: Set<Path>,
        val checkoutRoots: Set<Path>,
        val kmpFrameworkDirs: Set<Path>,
        val warnings: List<String>,
        val externalSourceRoots: Set<Path> = emptySet()
    ) {

        fun ownsFile(file: Path?): Boolean = ownershipDepth(file) >= 0

        /**
         * Returns the path depth of the most specific root containing [file],
         * or `-1` if [file] is not under any mount or checkout root.
         */
        fun ownershipDepth(file: Path?): Int {
            if (file == null) return -1
            val normalized = file.toAbsolutePath().normalize()
            var best = -1
            for (root in mountRoots) {
                if (normalized.startsWith(root)) {
                    best = maxOf(best, root.nameCount)
                }
            }
            for (checkout in checkoutRoots) {
                if (normalized.startsWith(checkout)) {
                    best = maxOf(best, checkout.nameCount)
                }
            }
            return best
        }

        fun containsTargetSourceFile(file: Path?): Boolean {
            if (file == null) return false
            val normalized = file.toAbsolutePath().normalize()
            return projects.any { project ->
                project.targets.any { target ->
                    normalized in target.swiftFiles || normalized in target.cLikeFiles
                }
            }
        }

        /**
         * Returns the path depth of the deepest external development pod/source root containing [file],
         * or `-1` if [file] is not under any external source root.
         */
        fun externalSourceDepth(file: Path?): Int {
            if (file == null) return -1
            val normalized = file.toAbsolutePath().normalize()
            var best = -1
            for (root in externalSourceRoots) {
                if (normalized.startsWith(root)) {
                    best = maxOf(best, root.nameCount)
                }
            }
            return best
        }

        fun preferredIndexStorePath(): Path? = projects.firstNotNullOfOrNull { it.indexStorePath }

        fun preferredSdkPlatform(): String {
            for (project in projects) {
                for (target in project.targets) {
                    val platform = target.sdkPlatform
                    if (platform == "iphonesimulator" || platform == "iphoneos") {
                        return "iphonesimulator"
                    }
                }
            }
            return "macosx"
        }

        fun preferredDeploymentTarget(sdkPlatform: String): String {
            for (project in projects) {
                for (target in project.targets) {
                    if (target.sdkPlatform == sdkPlatform && target.deploymentTarget.isNotEmpty()) {
                        return target.deploymentTarget
                    }
                }
            }
            return ""
        }
    }

    internal val derivedDataRoot: Path = derivedDataRoot
        ?: Path.of(System.getProperty("user.home"), "Library/Developer/Xcode/DerivedData")
    private val projects = mutableListOf<ProjectInfo>()
    private val mountRoots = linkedSetOf<Path>()
    private val checkoutRoots = linkedSetOf<Path>()
    private val checkoutSearchDirs = linkedSetOf<Path>()
    private val pendingDerivedEntries = linkedSetOf<Path>()
    private val warnings = linkedSetOf<String>()
    private val visitedEntries = hashSetOf<Path>()
    internal var workspaceDerivedData: XcodeProjectReader.DerivedDataInfo? = null
        private set

    internal fun assignWorkspaceDerivedData(info: XcodeProjectReader.DerivedDataInfo) {
        this.workspaceDerivedData = info
        info.checkoutsDir?.let { checkouts ->
            checkoutSearchDirs.add(checkouts)
            checkoutRoots.add(checkouts)
        }
    }

    internal fun readEntry(entry: Path) {
        ProgressManager.checkCanceled()
        val real = entry.toRealPath()
        val name = real.fileName.toString()
        if (!isEntry(name) || !visitedEntries.add(real)) return

        val dir = real.parent
        checkoutSearchDirs.add(dir.resolve(".build/checkouts"))
        checkoutSearchDirs.add(dir.resolve("SourcePackages/checkouts"))
        checkoutSearchDirs.add(dir.resolve("DerivedData/SourcePackages/checkouts"))
        if (name != "Package.swift") {
            pendingDerivedEntries.add(real)
        }

        when {
            name == "Package.swift" -> SwiftPackageReader.read(this, real)
            name.endsWith(".xcworkspace") -> XcodeProjectReader.workspace(this, real)
            else -> XcodeProjectReader.project(this, real)
        }
    }

    internal fun addProject(project: ProjectInfo) {
        projects.add(project)
        project.rootDir?.let { mountRoots.add(it) }
        mountRoots.addAll(project.localPackageDirs)
        checkoutRoots.addAll(project.remoteCheckoutDirs)
    }

    internal fun addDependencyEntry(entry: Path) {
        try {
            readEntry(entry)
        } catch (e: IOException) {
            warn("$entry: ${e.message ?: "Cannot read dependency"}")
        } catch (e: IllegalArgumentException) {
            warn("$entry: ${e.message ?: "Cannot read dependency"}")
        }
    }

    internal fun addLocalPackage(directory: Path) {
        val manifest = directory.resolve("Package.swift")
        if (Files.isRegularFile(manifest)) {
            mountRoots.add(directory.toAbsolutePath().normalize())
            addDependencyEntry(manifest)
        }
    }

    internal fun resolveRemoteCheckout(repositoryUrl: String) {
        var identity = repositoryUrl.replace(Regex("[/]+$"), "").replaceFirst(Regex("(?i)\\.git$"), "")
        val slash = maxOf(identity.lastIndexOf('/'), identity.lastIndexOf(':'))
        if (slash >= 0) identity = identity.substring(slash + 1)
        if (identity.isEmpty()) return

        var local = findCheckout(identity)
        if (local == null && pendingDerivedEntries.isNotEmpty()) {
            for (xcodeEntry in pendingDerivedEntries) {
                val info = XcodeProjectReader.discoverDerivedData(derivedDataRoot, xcodeEntry)
                info?.checkoutsDir?.let { checkoutSearchDirs.add(it) }
            }
            pendingDerivedEntries.clear()
            local = findCheckout(identity)
        }
        if (local == null) {
            warn("Local Swift package checkout unavailable: $identity")
        } else {
            checkoutRoots.add(local)
            val manifest = local.resolve("Package.swift")
            if (Files.isRegularFile(manifest)) {
                addDependencyEntry(manifest)
            }
        }
    }

    private fun findCheckout(identity: String): Path? {
        for (searchDir in checkoutSearchDirs) {
            if (!Files.isDirectory(searchDir)) continue
            try {
                Files.list(searchDir).use { children ->
                    val match = children
                        .filter { it.fileName.toString().equals(identity, ignoreCase = true) }
                        .filter { Files.isRegularFile(it.resolve("Package.swift")) }
                        .findFirst()
                        .orElse(null)
                    if (match != null) return match.toRealPath()
                }
            } catch (_: IOException) {
                warn("Cannot read Swift package checkouts at $searchDir")
            }
        }
        return null
    }

    internal fun warn(message: String?) {
        if (!message.isNullOrBlank()) {
            warnings.add(message)
        }
    }

    companion object {
        private val SWIFT_EXTENSIONS = setOf("swift")
        private val C_LIKE_EXTENSIONS = setOf("m", "mm", "h", "hh", "hpp", "hxx", "c", "cc", "cpp", "cxx")
        private val EXTRA_SOURCE_EXTENSIONS = setOf("modulemap")

        fun isEntry(name: String?): Boolean =
            name != null && (name.endsWith(".xcworkspace") || name.endsWith(".xcodeproj") || name == "Package.swift")

        fun isSwiftExtension(extension: String?): Boolean =
            extension != null && extension.lowercase(Locale.ROOT) in SWIFT_EXTENSIONS

        fun isSwiftInterfaceExtension(extension: String?): Boolean =
            "swiftinterface".equals(extension, ignoreCase = true)

        fun isCLikeExtension(extension: String?): Boolean =
            extension != null && extension.lowercase(Locale.ROOT) in C_LIKE_EXTENSIONS

        fun isSourceExtension(extension: String?): Boolean {
            if (extension == null) return false
            val lower = extension.lowercase(Locale.ROOT)
            return lower in SWIFT_EXTENSIONS || lower in C_LIKE_EXTENSIONS || lower in EXTRA_SOURCE_EXTENSIONS
        }

        fun isSource(path: Path?): Boolean {
            val name = path?.fileName?.toString() ?: return false
            val dot = name.lastIndexOf('.')
            return dot >= 0 && isSourceExtension(name.substring(dot + 1))
        }

        @Throws(IOException::class)
        fun read(entry: Path, kmpProjectBase: Path? = null, derivedDataRoot: Path? = null): WorkspaceSnapshot {
            val realEntry = entry.toRealPath()
            val fileName = realEntry.fileName.toString()
            if (!isEntry(fileName)) {
                throw IOException("Choose an .xcworkspace, .xcodeproj, or Package.swift file.")
            }
            val kind = kindOf(fileName)
            val workspaceRoot = realEntry.parent
            val displayName = if (kind == Kind.SWIFT_PACKAGE) {
                workspaceRoot.fileName.toString()
            } else {
                fileName.replaceFirst(Regex("\\.(xcworkspace|xcodeproj)$"), "")
            }

            val builder = AppleWorkspaceModel(derivedDataRoot)
            builder.mountRoots.add(workspaceRoot)
            builder.readEntry(realEntry)

            val frameworkDirs = linkedSetOf<Path>()
            for (project in builder.projects) {
                frameworkDirs.addAll(project.derivedProductDirs)
            }
            if (kmpProjectBase != null && Files.isDirectory(kmpProjectBase)) {
                discoverKmpFrameworks(kmpProjectBase, frameworkDirs)
            }
            if (workspaceRoot != kmpProjectBase) {
                discoverKmpFrameworks(workspaceRoot, frameworkDirs)
            }

            val collapsedMountRoots = collapseRoots(builder.mountRoots)
            val collapsedCheckoutRoots = collapseRoots(builder.checkoutRoots)
            val normalizedKmpBase = kmpProjectBase?.toAbsolutePath()?.normalize()
            val externalSourceRoots = collectExternalSourceRoots(
                builder.projects,
                collapsedMountRoots,
                collapsedCheckoutRoots,
                workspaceRoot,
                normalizedKmpBase
            )

            return WorkspaceSnapshot(
                entry = realEntry,
                workspaceRoot = workspaceRoot,
                displayName = displayName,
                kind = kind,
                projects = builder.projects.toList(),
                mountRoots = collapsedMountRoots,
                checkoutRoots = collapsedCheckoutRoots,
                kmpFrameworkDirs = frameworkDirs.toSet(),
                warnings = builder.warnings.toList(),
                externalSourceRoots = externalSourceRoots
            )
        }

        private fun collectExternalSourceRoots(
            projects: List<ProjectInfo>,
            mountRoots: Set<Path>,
            checkoutRoots: Set<Path>,
            workspaceRoot: Path,
            kmpBase: Path?
        ): Set<Path> {
            val candidates = linkedSetOf<Path>()
            for (project in projects) {
                for (target in project.targets) {
                    for (file in target.swiftFiles) {
                        resolveExternalSourceRoot(file, mountRoots, checkoutRoots, workspaceRoot, kmpBase)?.let {
                            candidates.add(it)
                        }
                    }
                    for (file in target.cLikeFiles) {
                        resolveExternalSourceRoot(file, mountRoots, checkoutRoots, workspaceRoot, kmpBase)?.let {
                            candidates.add(it)
                        }
                    }
                }
            }
            return collapseRoots(candidates)
        }

        private fun resolveExternalSourceRoot(
            file: Path?,
            mountRoots: Set<Path>,
            checkoutRoots: Set<Path>,
            workspaceRoot: Path,
            kmpBase: Path?
        ): Path? {
            if (file == null) return null
            val normalized = file.toAbsolutePath().normalize()
            if (mountRoots.any { normalized.startsWith(it) }) return null
            if (checkoutRoots.any { normalized.startsWith(it) }) return null
            if (kmpBase != null && normalized.startsWith(kmpBase)) return null

            val immediate = normalized.parent
            if (immediate == null || !Files.isDirectory(immediate)) return null
            var best: Path = immediate
            var cur: Path? = immediate
            var depth = 0
            while (cur != null && depth < 6 && cur.nameCount > 2) {
                if (workspaceRoot.startsWith(cur) || (kmpBase != null && kmpBase.startsWith(cur))) {
                    break
                }
                best = cur
                if (hasPackageOrPodspec(cur) || Files.exists(cur.resolve(".git"))) {
                    return cur
                }
                depth++
                cur = cur.parent
            }
            return best
        }

        private fun hasPackageOrPodspec(dir: Path): Boolean {
            if (Files.isRegularFile(dir.resolve("Package.swift"))) return true
            return try {
                Files.list(dir).use { children ->
                    children.anyMatch { p ->
                        val fn = p.fileName?.toString()
                        fn != null && fn.endsWith(".podspec") && Files.isRegularFile(p)
                    }
                }
            } catch (_: IOException) {
                false
            }
        }

        private fun kindOf(fileName: String): Kind = when {
            fileName.endsWith(".xcworkspace") -> Kind.XCWORKSPACE
            fileName.endsWith(".xcodeproj") -> Kind.XCODEPROJ
            else -> Kind.SWIFT_PACKAGE
        }

        @Throws(IOException::class)
        internal fun collectSourceFiles(root: Path, excludes: Set<Path>): List<Path> {
            ProgressManager.checkCanceled()
            val normalized = root.toAbsolutePath().normalize()
            if (excludes.any { normalized.startsWith(it) }) return emptyList()
            if (!Files.exists(normalized)) return emptyList()
            if (Files.isRegularFile(normalized)) {
                return if (isSource(normalized)) listOf(normalized) else emptyList()
            }
            val actual = normalized.toRealPath()
            val collected = mutableListOf<Path>()
            Files.walkFileTree(actual, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    ProgressManager.checkCanceled()
                    if (actual != dir) {
                        val name = dir.fileName.toString()
                        if (name.startsWith(".") || name == "build" || name == "DerivedData"
                            || name.endsWith(".xcodeproj") || name.endsWith(".xcworkspace")
                            || name.endsWith(".xcframework") || name.endsWith(".framework")
                            || normalized.resolve(actual.relativize(dir)) in excludes
                        ) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    ProgressManager.checkCanceled()
                    if (normalized.resolve(actual.relativize(file)) !in excludes && isSource(file)) {
                        collected.add(file)
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            return collected
        }

        private fun collapseRoots(roots: Set<Path>): Set<Path> {
            val sorted = roots.map { it.toAbsolutePath().normalize() }.sortedBy { it.nameCount }
            val result = linkedSetOf<Path>()
            for (candidate in sorted) {
                if (result.none { candidate.startsWith(it) }) {
                    result.add(candidate)
                }
            }
            return result
        }

        private fun discoverKmpFrameworks(root: Path?, frameworkDirs: MutableSet<Path>) {
            if (root == null || !Files.isDirectory(root)) return
            try {
                Files.walkFileTree(
                    root.toRealPath(),
                    EnumSet.noneOf(java.nio.file.FileVisitOption::class.java),
                    6,
                    object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                            ProgressManager.checkCanceled()
                            val name = dir.fileName?.toString().orEmpty()
                            if (name == ".git" || name == ".gradle" || name == "SourcePackages") {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            if (name.endsWith(".framework")) {
                                dir.parent?.let { frameworkDirs.add(it) }
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            return FileVisitResult.CONTINUE
                        }
                    }
                )
            } catch (_: IOException) {
                // Best-effort framework discovery for KMP build outputs.
            }
        }
    }
}
