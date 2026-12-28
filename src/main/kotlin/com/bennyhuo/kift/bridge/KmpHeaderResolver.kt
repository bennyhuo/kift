package com.bennyhuo.kift.bridge

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * Recognizes Kotlin/Native-generated Objective-C umbrella headers (`*.framework/Headers/<Base>.h`)
 * by path structure and runtime class fingerprints, and parses individual declaration lines into
 * structured Kotlin navigation targets.
 */
object KmpHeaderResolver {
    private const val FINGERPRINT_SCAN_BYTES = 65536
    private val KMP_MARKERS = listOf(
        "KotlinBase", "KotlinNumber", "KotlinInt", "KotlinLong",
        "KotlinBoolean", "KotlinMutableSet", "KotlinMutableDictionary"
    )

    private val SWIFT_NAME_ATTR = Pattern.compile(
        "(?:__attribute__\\s*\\(\\s*\\(\\s*swift_name\\s*\\(\\s*\"([^\"]+)\"\\s*\\)\\s*\\)\\s*\\)|NS_SWIFT_NAME\\s*\\(\\s*([^)]+)\\s*\\))"
    )
    private val BASE_INTERFACE_PREFIX = Pattern.compile(
        "swift_name\\s*\\(\\s*\"KotlinBase\"\\s*\\).*?@interface\\s+([A-Za-z_][A-Za-z0-9_]*)Base\\b",
        Pattern.DOTALL
    )
    private val NUMBER_INTERFACE_PREFIX = Pattern.compile(
        "swift_name\\s*\\(\\s*\"KotlinNumber\"\\s*\\).*?@interface\\s+([A-Za-z_][A-Za-z0-9_]*)Number\\b",
        Pattern.DOTALL
    )
    private val INTERFACE_OR_PROTOCOL = Pattern.compile("^@(interface|protocol)\\s+([A-Za-z_][A-Za-z0-9_]*)")
    private val PROPERTY_NAME = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s*(?:__attribute__|;|$)")
    private val OBJC_METHOD_START = Pattern.compile("^[+-]\\s*\\([^)]*\\)\\s*([A-Za-z_][A-Za-z0-9_]*)")

    data class HeaderInfo(val isKmpHeader: Boolean, val frameworkName: String, val classPrefix: String)

    enum class TargetKind {
        FILE_FACADE,
        TYPE,
        PROTOCOL,
        OBJECT_SINGLETON,
        COMPANION_SINGLETON,
        METHOD,
        PROPERTY
    }

    data class HeaderTarget(
        val kind: TargetKind,
        val ownerObjCName: String,
        val ownerSwiftName: String?,
        val ownerKotlinName: String,
        val memberName: String?,
        val swiftLabels: List<String>,
        val isClassMethod: Boolean,
        val ownerIsProtocol: Boolean,
        val ownerIsFacade: Boolean,
        val objcMemberName: String? = null
    )

    private data class CachedHeader(val mtime: FileTime, val info: HeaderInfo)
    private data class OwnerContext(
        val objcName: String,
        val swiftName: String?,
        val kotlinName: String,
        val isProtocol: Boolean,
        val isFacade: Boolean
    )

    private val CACHE = ConcurrentHashMap<Path, CachedHeader>()

    fun inspectHeader(headerPath: Path?): HeaderInfo {
        if (headerPath == null) return HeaderInfo(false, "", "")
        val normalized = headerPath.toAbsolutePath().normalize()
        val fileName = normalized.fileName?.toString().orEmpty()
        if (!fileName.endsWith(".h")) return HeaderInfo(false, "", "")

        val headersDir = normalized.parent
        if (headersDir == null || headersDir.fileName?.toString() != "Headers") {
            return HeaderInfo(false, "", "")
        }
        val frameworkDir = headersDir.parent
        val fwDirName = frameworkDir?.fileName?.toString().orEmpty()
        if (!fwDirName.endsWith(".framework")) return HeaderInfo(false, "", "")
        val frameworkName = fwDirName.removeSuffix(".framework")
        if (!Files.isRegularFile(normalized)) return HeaderInfo(false, frameworkName, "")

        return try {
            val mtime = Files.getLastModifiedTime(normalized)
            val cached = CACHE[normalized]
            if (cached != null && cached.mtime == mtime) {
                return cached.info
            }
            val prefixText = readPrefix(normalized)
            val info = inspectHeaderText(prefixText, frameworkName)
            CACHE[normalized] = CachedHeader(mtime, info)
            info
        } catch (_: IOException) {
            HeaderInfo(false, frameworkName, "")
        }
    }

    internal fun inspectHeaderText(headerPrefix: String?, frameworkName: String): HeaderInfo {
        if (headerPrefix.isNullOrEmpty()) return HeaderInfo(false, frameworkName, "")
        var hits = 0
        for (marker in KMP_MARKERS) {
            if (marker in headerPrefix) {
                hits++
                if (hits >= 2) break
            }
        }
        if (hits < 2) return HeaderInfo(false, frameworkName, "")

        val classPrefix = extractPrefix(BASE_INTERFACE_PREFIX, headerPrefix, "Kotlin")
            ?: extractPrefix(NUMBER_INTERFACE_PREFIX, headerPrefix, "Kotlin")
        return HeaderInfo(true, frameworkName, classPrefix.orEmpty())
    }

    private fun extractPrefix(pattern: Pattern, text: String, unprefixedToken: String): String? {
        val m = pattern.matcher(text)
        if (!m.find()) return null
        val captured = m.group(1)
        return if (unprefixedToken == captured) "" else captured
    }

    fun parseTargetAtLine(headerText: CharSequence?, zeroBasedLine: Int, classPrefix: String?): HeaderTarget? {
        if (headerText.isNullOrEmpty()) return null
        val lines = splitLines(headerText)
        if (lines.isEmpty()) return null
        val lineIdx = zeroBasedLine.coerceIn(0, lines.lastIndex)
        return parseTargetAtLineIndex(lines, lineIdx, classPrefix.orEmpty())
    }

    private fun parseTargetAtLineIndex(lines: List<String>, lineIdx: Int, prefix: String): HeaderTarget? {
        val rawLine = lines[lineIdx].trim()
        var effectiveIdx = lineIdx
        // Attribute / swift_name lines can appear directly above `@interface` or `@protocol`.
        if (rawLine.startsWith("__attribute__") || rawLine.startsWith("NS_SWIFT_NAME")) {
            var seenNonEmpty = 0
            for (i in lineIdx + 1 until lines.size) {
                val nextTrimmed = lines[i].trim()
                if (nextTrimmed.isEmpty()) continue
                seenNonEmpty++
                if (nextTrimmed == "@end" || nextTrimmed.endsWith(";")) break
                if (INTERFACE_OR_PROTOCOL.matcher(nextTrimmed).find()) {
                    effectiveIdx = i
                    break
                }
                if (seenNonEmpty >= 3) break
            }
        }
        val line = lines[effectiveIdx].trim()

        // Case A: Cursor/definition landed on `@interface ...` or `@protocol ...`
        val typeMatcher = INTERFACE_OR_PROTOCOL.matcher(line)
        if (typeMatcher.find()) {
            val isProtocol = typeMatcher.group(1) == "protocol"
            val objcName = typeMatcher.group(2)
            val swiftName = findNearbySwiftName(lines, effectiveIdx)
            val kotlinName = resolveOwnerKotlinName(objcName, swiftName, prefix, isProtocol)
            val isFacade = !isProtocol && (swiftName?.endsWith("Kt") == true || kotlinName.endsWith("Kt"))
            val kind = when {
                isProtocol -> TargetKind.PROTOCOL
                isFacade -> TargetKind.FILE_FACADE
                else -> TargetKind.TYPE
            }
            return HeaderTarget(kind, objcName, swiftName, kotlinName, null, emptyList(), false, isProtocol, isFacade)
        }

        // Case B: Method (`+` / `-`) or `@property`
        val joined = joinDeclaration(lines, effectiveIdx)
        val isProperty = joined.startsWith("@property")
        val isClassMethod = joined.startsWith("+")
        val isInstanceMethod = joined.startsWith("-")
        if (!isProperty && !isClassMethod && !isInstanceMethod) return null

        val owner = findEnclosingOwner(lines, effectiveIdx, prefix) ?: return null
        val objcMemberName = if (isProperty) {
            PROPERTY_NAME.matcher(joined).let { if (it.find()) it.group(1) else null }
        } else {
            OBJC_METHOD_START.matcher(joined).let { if (it.find()) it.group(1) else null }
        }

        val swiftName = extractSwiftName(joined)
        if (swiftName == "shared") {
            return HeaderTarget(
                TargetKind.OBJECT_SINGLETON, owner.objcName, owner.swiftName,
                owner.kotlinName, "shared", emptyList(), true, owner.isProtocol, owner.isFacade,
                objcMemberName ?: "shared"
            )
        }
        if (swiftName == "companion") {
            return HeaderTarget(
                TargetKind.COMPANION_SINGLETON, owner.objcName, owner.swiftName,
                owner.kotlinName, "companion", emptyList(), true, owner.isProtocol, owner.isFacade,
                objcMemberName ?: "companion"
            )
        }

        var memberName: String? = null
        var swiftLabels = emptyList<String>()
        if (swiftName != null) {
            val open = swiftName.indexOf('(')
            val close = swiftName.lastIndexOf(')')
            if (open > 0 && close > open) {
                memberName = swiftName.substring(0, open).trim()
                swiftLabels = parseSwiftNameLabels(swiftName.substring(open + 1, close))
            } else {
                memberName = swiftName.trim()
            }
        }
        if (memberName.isNullOrEmpty()) {
            memberName = objcMemberName
        }
        if (memberName.isNullOrEmpty()) return null

        val kind = if (isProperty) TargetKind.PROPERTY else TargetKind.METHOD
        return HeaderTarget(
            kind, owner.objcName, owner.swiftName, owner.kotlinName,
            memberName, swiftLabels, isClassMethod, owner.isProtocol, owner.isFacade,
            objcMemberName ?: memberName
        )
    }

    /**
     * Checks whether a parsed [target] actually corresponds to the symbol clicked in source code,
     * rejecting unrelated declarations hit via stale line numbers in regenerated KMP headers.
     */
    fun matchesSourceSymbol(
        target: HeaderTarget,
        sourceWord: String?,
        swiftContext: SourceScanner.SwiftCaretContext?,
        classPrefix: String?
    ): Boolean {
        if (sourceWord.isNullOrBlank()) return true
        val prefix = classPrefix.orEmpty()

        if (swiftContext != null && swiftContext.owner != null && swiftContext.bridgeKind != null) {
            return if (swiftContext.identifierOffset == swiftContext.ownerOffset) {
                isOwnerTargetKind(target.kind) && matchesOwner(target, sourceWord, prefix)
            } else {
                isMemberTargetKind(target.kind) &&
                    matchesMember(target, sourceWord) &&
                    matchesOwner(target, swiftContext.owner, prefix)
            }
        }

        return when (target.kind) {
            TargetKind.FILE_FACADE,
            TargetKind.TYPE,
            TargetKind.PROTOCOL -> matchesOwner(target, sourceWord, prefix)

            TargetKind.OBJECT_SINGLETON -> sourceWord == "shared" || matchesOwner(target, sourceWord, prefix)
            TargetKind.COMPANION_SINGLETON -> sourceWord == "companion" || matchesOwner(target, sourceWord, prefix)
            TargetKind.METHOD,
            TargetKind.PROPERTY -> matchesMember(target, sourceWord)
        }
    }

    /**
     * Recovers matching [HeaderTarget] declarations inside a regenerated KMP header when every
     * `sourcekit-lsp` line number drifted due to stale DerivedData / IndexStoreDB state.
     */
    fun findMatchingTargetsInHeader(
        headerText: CharSequence?,
        sourceWord: String?,
        swiftContext: SourceScanner.SwiftCaretContext?,
        classPrefix: String?,
        hintLines: Collection<Int> = emptyList()
    ): List<HeaderTarget> {
        if (headerText.isNullOrEmpty() || sourceWord.isNullOrBlank()) return emptyList()
        val lines = splitLines(headerText)
        if (lines.isEmpty()) return emptyList()

        val prefix = classPrefix.orEmpty()
        val matchNeedle = if (swiftContext != null && swiftContext.owner != null && swiftContext.bridgeKind != null) {
            sourceWord
        } else {
            sourceWord
        }

        data class RankedHit(val distance: Int, val lineIndex: Int, val target: HeaderTarget)

        val candidates = ArrayList<RankedHit>()
        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.isEmpty()) continue
            val isTypeLine = trimmed.startsWith("@interface") || trimmed.startsWith("@protocol")
            val isMemberLine = trimmed.startsWith("@property") || trimmed.startsWith("+") || trimmed.startsWith("-")
            if (!isTypeLine && !isMemberLine) continue

            // Pre-filter lines quickly to avoid scanning thousands of unrelated declarations.
            val hitHint = if (isTypeLine) {
                trimmed.contains(matchNeedle) ||
                    (i > 0 && lines[i - 1].contains(matchNeedle)) ||
                    (i > 1 && lines[i - 2].contains(matchNeedle))
            } else {
                joinDeclaration(lines, i).contains(matchNeedle)
            }
            if (!hitHint) continue

            val target = parseTargetAtLineIndex(lines, i, prefix) ?: continue
            if (!matchesSourceSymbol(target, sourceWord, swiftContext, prefix)) continue

            val distance = if (hintLines.isEmpty()) {
                0
            } else {
                hintLines.minOf { kotlin.math.abs(it - i) }
            }
            candidates.add(RankedHit(distance, i, target))
        }

        if (candidates.isEmpty()) return emptyList()
        return candidates
            .sortedWith(compareBy<RankedHit> { it.distance }.thenBy { it.lineIndex })
            .map { it.target }
            .distinct()
    }

    private fun isOwnerTargetKind(kind: TargetKind): Boolean = when (kind) {
        TargetKind.FILE_FACADE,
        TargetKind.TYPE,
        TargetKind.PROTOCOL,
        TargetKind.OBJECT_SINGLETON,
        TargetKind.COMPANION_SINGLETON -> true

        TargetKind.METHOD,
        TargetKind.PROPERTY -> false
    }

    private fun isMemberTargetKind(kind: TargetKind): Boolean = when (kind) {
        TargetKind.METHOD,
        TargetKind.PROPERTY,
        TargetKind.OBJECT_SINGLETON,
        TargetKind.COMPANION_SINGLETON -> true

        TargetKind.FILE_FACADE,
        TargetKind.TYPE,
        TargetKind.PROTOCOL -> false
    }

    private fun matchesOwner(target: HeaderTarget, candidate: String, classPrefix: String): Boolean {
        val rawNames = ArrayList<String>(6)
        target.ownerSwiftName?.takeIf { it.isNotEmpty() }?.let { swift ->
            rawNames.add(swift)
            val tail = swift.substringAfterLast('.')
            if (tail != swift) rawNames.add(tail)
        }
        if (target.ownerKotlinName.isNotEmpty()) {
            rawNames.add(target.ownerKotlinName)
            val tail = target.ownerKotlinName.substringAfterLast('.')
            if (tail != target.ownerKotlinName) rawNames.add(tail)
        }
        if (target.ownerObjCName.isNotEmpty()) {
            rawNames.add(target.ownerObjCName)
            if (classPrefix.isNotEmpty() &&
                target.ownerObjCName.startsWith(classPrefix) &&
                target.ownerObjCName.length > classPrefix.length
            ) {
                rawNames.add(target.ownerObjCName.removePrefix(classPrefix))
            }
        }
        for (name in rawNames) {
            if (candidate == name) return true
            if (target.ownerIsProtocol && candidate == stripProtocolSuffix(name, true)) return true
        }
        return false
    }

    private fun matchesMember(target: HeaderTarget, candidate: String): Boolean = when (target.kind) {
        TargetKind.OBJECT_SINGLETON -> candidate == "shared" || target.objcMemberName == candidate
        TargetKind.COMPANION_SINGLETON -> candidate == "companion" || target.objcMemberName == candidate
        else -> target.memberName == candidate || target.objcMemberName == candidate
    }

    private fun findEnclosingOwner(lines: List<String>, fromLine: Int, classPrefix: String): OwnerContext? {
        for (i in fromLine - 1 downTo 0) {
            val trimmed = lines[i].trim()
            if (trimmed == "@end") return null
            val m = INTERFACE_OR_PROTOCOL.matcher(trimmed)
            if (m.find()) {
                val isProtocol = m.group(1) == "protocol"
                val objcName = m.group(2)
                val swiftName = findNearbySwiftName(lines, i)
                val kotlinName = resolveOwnerKotlinName(objcName, swiftName, classPrefix, isProtocol)
                val isFacade = !isProtocol && (swiftName?.endsWith("Kt") == true || kotlinName.endsWith("Kt"))
                return OwnerContext(objcName, swiftName, kotlinName, isProtocol, isFacade)
            }
        }
        return null
    }

    private fun findNearbySwiftName(lines: List<String>, declLine: Int): String? {
        extractSwiftName(lines[declLine])?.let { return it }
        for (i in declLine - 1 downTo maxOf(0, declLine - 3)) {
            val t = lines[i].trim()
            if (t.isEmpty() || t == "@end" || t.endsWith(";")) break
            extractSwiftName(t)?.let { return it }
        }
        return null
    }

    private fun extractSwiftName(text: String): String? {
        val m = SWIFT_NAME_ATTR.matcher(text)
        if (!m.find()) return null
        return (m.group(1) ?: m.group(2)).trim()
    }

    private fun joinDeclaration(lines: List<String>, startLine: Int): String {
        val sb = StringBuilder()
        for (i in startLine until minOf(lines.size, startLine + 8)) {
            val t = lines[i].trim()
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(t)
            if (t.endsWith(";") || t.endsWith("{")) break
        }
        return sb.toString()
    }

    private fun resolveOwnerKotlinName(
        objcName: String,
        swiftName: String?,
        classPrefix: String?,
        isProtocol: Boolean
    ): String {
        if (!swiftName.isNullOrEmpty() && '(' !in swiftName) {
            return stripProtocolSuffix(swiftName, isProtocol)
        }
        var stripped = objcName
        if (!classPrefix.isNullOrEmpty() && stripped.startsWith(classPrefix) && stripped.length > classPrefix.length) {
            stripped = stripped.substring(classPrefix.length)
        }
        return stripProtocolSuffix(stripped, isProtocol)
    }

    private fun stripProtocolSuffix(name: String, isProtocol: Boolean): String {
        if (isProtocol && name.endsWith("Protocol") && name.length > "Protocol".length) {
            return name.removeSuffix("Protocol")
        }
        return name
    }

    private fun parseSwiftNameLabels(insideParens: String): List<String> {
        val trimmed = insideParens.trim()
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.split(":").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun splitLines(text: CharSequence): List<String> {
        val lines = mutableListOf<String>()
        var start = 0
        val len = text.length
        for (i in 0 until len) {
            if (text[i] == '\n') {
                val end = if (i > start && text[i - 1] == '\r') i - 1 else i
                lines.add(text.subSequence(start, end).toString())
                start = i + 1
            }
        }
        if (start <= len) {
            lines.add(text.subSequence(start, len).toString())
        }
        return lines
    }

    @Throws(IOException::class)
    private fun readPrefix(path: Path): String =
        Files.newInputStream(path).use { inStream ->
            String(inStream.readNBytes(FINGERPRINT_SCAN_BYTES), StandardCharsets.UTF_8)
        }
}
