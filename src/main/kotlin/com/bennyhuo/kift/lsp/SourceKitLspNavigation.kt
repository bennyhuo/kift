package com.bennyhuo.kift.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyItem
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ReferenceContext
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.function.LongSupplier
import kotlin.math.max
import kotlin.math.min

/**
 * Shared `sourcekit-lsp` query, caching, identifier-range extraction, and presentation utilities
 * used by hover hyperlinks, Go to Declaration, and Go to Implementation(s).
 */
object SourceKitLspNavigation {
    private const val LSP_DEFINITION_TIMEOUT_MS = 1500
    private const val LSP_IMPLEMENTATION_TIMEOUT_MS = 2000
    private const val LSP_REFERENCES_TIMEOUT_MS = 30_000
    private const val MAX_CACHE_ENTRIES = 64
    private const val NON_EMPTY_TTL_MS = 5000L
    private const val EMPTY_TTL_MS = 800L
    private const val MAX_SUMMARY_LENGTH = 80
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val PLATFORM_SDK_REGEX = Regex("^(.*/Platforms/([^/]+)\\.platform/Developer/SDKs/[^/]+\\.sdk)/(.+)$")

    private val NON_NAVIGABLE_KEYWORDS = setOf(
        "if", "else", "for", "while", "repeat", "return", "let", "var", "func",
        "class", "struct", "enum", "protocol", "extension", "import", "private",
        "public", "internal", "fileprivate", "open", "static", "override", "final",
        "guard", "switch", "case", "default", "break", "continue", "fallthrough",
        "true", "false", "nil", "do", "try", "catch", "throw", "throws", "rethrows",
        "async", "await", "in", "where", "as", "is", "mutating", "nonmutating",
        "weak", "unowned", "lazy", "inout", "defer", "typealias", "associatedtype",
        "void", "NULL", "YES", "NO", "typedef", "const", "extern", "sizeof", "goto"
    )

    private val DEFINITION_CACHE = TtlCache<CacheKey, List<LspTargetLocation>>(
        MAX_CACHE_ENTRIES, NON_EMPTY_TTL_MS, EMPTY_TTL_MS, LongSupplier { System.currentTimeMillis() }
    )
    private val IMPLEMENTATION_CACHE = TtlCache<CacheKey, List<LspTargetLocation>>(
        MAX_CACHE_ENTRIES, NON_EMPTY_TTL_MS, EMPTY_TTL_MS, LongSupplier { System.currentTimeMillis() }
    )

    data class LspTargetLocation(
        val targetFile: VirtualFile?,
        val targetPath: Path,
        val targetRange: Range?,
        val zeroBasedLine: Int,
        val zeroBasedCol: Int,
        val originSelectionRange: Range?
    )

    data class LspCallHierarchyEntry(
        val item: CallHierarchyItem,
        val targetFile: VirtualFile?,
        val targetPath: Path,
        val declLine: Int,
        val declCol: Int,
        val callSiteLine: Int,
        val callSiteCol: Int
    )

    internal data class CacheKey(val filePath: String, val modStamp: Long, val startOffset: Int, val endOffset: Int)

    internal class TtlCache<K : Any, V : Any>(
        private val maxEntries: Int,
        private val nonEmptyTtlMs: Long,
        private val emptyTtlMs: Long,
        private val clockMs: LongSupplier
    ) {
        private data class CacheEntry<V>(val value: V, val expiresAtMs: Long)

        private val map = object : LinkedHashMap<K, CacheEntry<V>>(maxEntries + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, CacheEntry<V>>): Boolean =
                size > maxEntries
        }

        @Synchronized
        fun get(key: K): V? {
            val entry = map[key] ?: return null
            if (clockMs.asLong > entry.expiresAtMs) {
                map.remove(key)
                return null
            }
            return entry.value
        }

        @Synchronized
        fun put(key: K, value: V, empty: Boolean) {
            val ttl = if (empty) emptyTtlMs else nonEmptyTtlMs
            map[key] = CacheEntry(value, clockMs.asLong + ttl)
        }

        @Synchronized
        fun size(): Int = map.size
    }

    fun isSupportedFile(file: VirtualFile?): Boolean =
        file != null && SourceKitLspServerSupportProvider.isSupportedExtension(file)

    fun findRunningClient(project: Project, file: VirtualFile): LspClient? {
        val clients = LspClientManager.getInstance(project)
            .getClients(SourceKitLspServerSupportProvider::class.java)
        for (client in clients) {
            if (client.state == LspServerState.Running && client.descriptor.isSupportedFile(file)) {
                return client
            }
        }
        return null
    }

    fun identifierRangeAt(
        text: CharSequence?,
        offset: Int,
        allowTrailingCaret: Boolean
    ): TextRange? {
        if (text == null || text.isEmpty() || offset < 0 || offset > text.length) {
            return null
        }
        val anchor = when {
            offset < text.length && isIdentifierChar(text[offset]) -> offset
            allowTrailingCaret && offset > 0 && isIdentifierChar(text[offset - 1]) -> offset - 1
            else -> return null
        }

        var start = anchor
        while (start > 0 && isIdentifierChar(text[start - 1])) {
            start--
        }
        var end = anchor + 1
        while (end < text.length && isIdentifierChar(text[end])) {
            end++
        }
        if (text[start].isDigit()) {
            return null
        }
        return TextRange.create(start, end)
    }

    private fun isIdentifierChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'

    fun isNonNavigableKeyword(word: String): Boolean = word in NON_NAVIGABLE_KEYWORDS

    fun queryDefinitions(
        project: Project,
        file: VirtualFile,
        text: CharSequence,
        offset: Int
    ): List<LspTargetLocation> {
        val wordRange = identifierRangeAt(text, offset, false)
        val keyRange = wordRange ?: TextRange.create(offset, offset)
        val doc = FileDocumentManager.getInstance().getCachedDocument(file)
        val modStamp = doc?.modificationStamp ?: file.modificationStamp
        val cacheKey = CacheKey(file.path, modStamp, keyRange.startOffset, keyRange.endOffset)

        DEFINITION_CACHE.get(cacheKey)?.let { return it }
        if (ApplicationManager.getApplication().isDispatchThread) return emptyList()

        val client = findRunningClient(project, file) ?: return emptyList()

        val position = offsetToPosition(doc, text, offset)
        return try {
            val result = client.sendRequestSync(LSP_DEFINITION_TIMEOUT_MS) { server ->
                server.textDocumentService.definition(DefinitionParams(client.getDocumentIdentifier(file), position))
            } ?: return emptyList()
            val locations = extractLocations(client, result).toList()
            DEFINITION_CACHE.put(cacheKey, locations, locations.isEmpty())
            locations
        } catch (pce: ProcessCanceledException) {
            throw pce
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    fun queryImplementations(
        project: Project,
        file: VirtualFile,
        text: CharSequence,
        offset: Int
    ): List<LspTargetLocation> {
        val wordRange = identifierRangeAt(text, offset, true)
        val keyRange = wordRange ?: TextRange.create(offset, offset)
        val doc = FileDocumentManager.getInstance().getCachedDocument(file)
        val modStamp = doc?.modificationStamp ?: file.modificationStamp
        val cacheKey = CacheKey(file.path, modStamp, keyRange.startOffset, keyRange.endOffset)

        IMPLEMENTATION_CACHE.get(cacheKey)?.let { return it }
        if (ApplicationManager.getApplication().isDispatchThread) return emptyList()

        val client = findRunningClient(project, file) ?: return emptyList()

        val docId = client.getDocumentIdentifier(file)
        val position = offsetToPosition(doc, text, offset)
        val collected = ArrayList<LspTargetLocation>()
        try {
            val implResult = client.sendRequestSync(LSP_IMPLEMENTATION_TIMEOUT_MS) { server ->
                server.textDocumentService.implementation(ImplementationParams(docId, position))
            }
            if (implResult != null) {
                collected.addAll(extractLocations(client, implResult))
            }
            if (collected.isEmpty()) {
                val items = client.sendRequestSync(LSP_IMPLEMENTATION_TIMEOUT_MS) { server ->
                    server.textDocumentService.prepareTypeHierarchy(TypeHierarchyPrepareParams(docId, position))
                }
                if (items != null) {
                    for (item in items) {
                        if (item == null) continue
                        val subtypes = client.sendRequestSync(LSP_IMPLEMENTATION_TIMEOUT_MS) { server ->
                            server.textDocumentService.typeHierarchySubtypes(TypeHierarchySubtypesParams(item))
                        } ?: continue
                        for (sub in subtypes) {
                            if (sub == null) continue
                            val range = sub.selectionRange ?: sub.range
                            addLocation(client, sub.uri, range, null, collected)
                        }
                    }
                }
            }
        } catch (pce: ProcessCanceledException) {
            throw pce
        } catch (_: RuntimeException) {
            return emptyList()
        }

        val filtered = deduplicateAndFilterSelf(file, doc, keyRange, collected)
        IMPLEMENTATION_CACHE.put(cacheKey, filtered, filtered.isEmpty())
        return filtered
    }

    fun queryReferences(
        project: Project,
        file: VirtualFile,
        text: CharSequence,
        offset: Int,
        includeDeclaration: Boolean = false
    ): List<LspTargetLocation> {
        if (ApplicationManager.getApplication().isDispatchThread) return emptyList()
        val client = findRunningClient(project, file) ?: return emptyList()

        val doc = FileDocumentManager.getInstance().getCachedDocument(file)
        val wordRange = identifierRangeAt(text, offset, true) ?: TextRange.create(offset, offset)
        val position = offsetToPosition(doc, text, offset)
        val collected = ArrayList<LspTargetLocation>()
        try {
            val refs = client.sendRequestSync(LSP_REFERENCES_TIMEOUT_MS) { server ->
                server.textDocumentService.references(
                    ReferenceParams(
                        client.getDocumentIdentifier(file),
                        position,
                        ReferenceContext(includeDeclaration)
                    )
                )
            } ?: return emptyList()
            for (loc in refs) {
                if (loc != null) {
                    addLocation(client, loc.uri, loc.range, null, collected)
                }
            }
        } catch (pce: ProcessCanceledException) {
            throw pce
        } catch (_: RuntimeException) {
            return emptyList()
        }

        if (!includeDeclaration) {
            return deduplicateAndFilterSelf(file, doc, wordRange, collected)
        }
        val results = ArrayList<LspTargetLocation>(collected.size)
        val seen = HashSet<String>()
        for (loc in collected) {
            val dedupKey = "${loc.targetPath}:${loc.zeroBasedLine}:${loc.zeroBasedCol}"
            if (seen.add(dedupKey)) {
                results.add(loc)
            }
        }
        return preferRealSourceLocations(results)
    }

    /**
     * Resolves an LSP target range to a non-empty [TextRange] within [content].
     * `sourcekit-lsp` frequently returns zero-width ranges for `textDocument/references`,
     * so empty ranges are expanded to the identifier token at the reported offset.
     */
    fun resolveUsageRange(
        content: CharSequence,
        targetRange: Range?,
        zeroBasedLine: Int,
        zeroBasedCol: Int
    ): TextRange {
        if (content.isEmpty()) return TextRange.EMPTY_RANGE
        val start = positionToOffset(content, zeroBasedLine, zeroBasedCol).coerceIn(0, content.length)
        val rawEnd = targetRange?.end?.let {
            positionToOffset(content, it.line, it.character).coerceIn(start, content.length)
        } ?: start
        if (rawEnd > start) {
            return TextRange.create(start, rawEnd)
        }
        identifierRangeAt(content, start, false)?.let { return it }
        return TextRange.create(start, min(start + 1, content.length))
    }

    fun prepareCallHierarchy(
        project: Project,
        file: VirtualFile,
        text: CharSequence,
        offset: Int
    ): List<LspCallHierarchyEntry> {
        if (ApplicationManager.getApplication().isDispatchThread) return emptyList()
        val client = findRunningClient(project, file) ?: return emptyList()
        val doc = FileDocumentManager.getInstance().getCachedDocument(file)
        val position = offsetToPosition(doc, text, offset)
        return try {
            val items = client.sendRequestSync(LSP_IMPLEMENTATION_TIMEOUT_MS) { server ->
                server.textDocumentService.prepareCallHierarchy(
                    CallHierarchyPrepareParams(client.getDocumentIdentifier(file), position)
                )
            } ?: return emptyList()
            items.mapNotNull { item ->
                if (item == null) return@mapNotNull null
                val declRange = item.selectionRange ?: item.range
                toCallHierarchyEntry(client, item, declRange, declRange)
            }
        } catch (pce: ProcessCanceledException) {
            throw pce
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    fun queryIncomingCalls(
        project: Project,
        file: VirtualFile,
        item: CallHierarchyItem
    ): List<LspCallHierarchyEntry> {
        if (ApplicationManager.getApplication().isDispatchThread) return emptyList()
        val client = findRunningClient(project, file) ?: return emptyList()
        return try {
            val calls = client.sendRequestSync(LSP_IMPLEMENTATION_TIMEOUT_MS) { server ->
                server.textDocumentService.callHierarchyIncomingCalls(CallHierarchyIncomingCallsParams(item))
            } ?: return emptyList()
            calls.mapNotNull { call ->
                val from = call?.from ?: return@mapNotNull null
                val declRange = from.selectionRange ?: from.range
                val callSiteRange = call.fromRanges?.firstOrNull() ?: declRange
                toCallHierarchyEntry(client, from, declRange, callSiteRange)
            }
        } catch (pce: ProcessCanceledException) {
            throw pce
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    fun queryOutgoingCalls(
        project: Project,
        file: VirtualFile,
        item: CallHierarchyItem
    ): List<LspCallHierarchyEntry> {
        if (ApplicationManager.getApplication().isDispatchThread) return emptyList()
        val client = findRunningClient(project, file) ?: return emptyList()
        return try {
            val calls = client.sendRequestSync(LSP_IMPLEMENTATION_TIMEOUT_MS) { server ->
                server.textDocumentService.callHierarchyOutgoingCalls(CallHierarchyOutgoingCallsParams(item))
            } ?: return emptyList()
            calls.mapNotNull { call ->
                val to = call?.to ?: return@mapNotNull null
                val declRange = to.selectionRange ?: to.range
                val callSiteRange = call.fromRanges?.firstOrNull() ?: declRange
                toCallHierarchyEntry(client, to, declRange, callSiteRange)
            }
        } catch (pce: ProcessCanceledException) {
            throw pce
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    private fun toCallHierarchyEntry(
        client: LspClient,
        item: CallHierarchyItem,
        declRange: Range?,
        callSiteRange: Range?
    ): LspCallHierarchyEntry? {
        val uri = item.uri ?: return null
        if (!uri.startsWith("file:")) return null
        return try {
            val path = Path.of(URI.create(uri))
            var targetFile = client.descriptor.findFileByUri(uri)
            if (targetFile == null) {
                val fs = LocalFileSystem.getInstance()
                targetFile = fs.findFileByNioFile(path) ?: fs.refreshAndFindFileByNioFile(path)
            }
            val declStart = declRange?.start
            val callStart = callSiteRange?.start ?: declStart
            LspCallHierarchyEntry(
                item = item,
                targetFile = targetFile,
                targetPath = path,
                declLine = max(0, declStart?.line ?: 0),
                declCol = max(0, declStart?.character ?: 0),
                callSiteLine = max(0, callStart?.line ?: 0),
                callSiteCol = max(0, callStart?.character ?: 0)
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun deduplicateAndFilterSelf(
        currentFile: VirtualFile,
        doc: Document?,
        wordRange: TextRange,
        locations: List<LspTargetLocation>
    ): List<LspTargetLocation> {
        if (locations.isEmpty()) return emptyList()
        val results = ArrayList<LspTargetLocation>(locations.size)
        val seen = HashSet<String>()
        for (loc in locations) {
            if (isSelfLocation(currentFile, doc, wordRange, loc)) continue
            val dedupKey = "${loc.targetPath}:${loc.zeroBasedLine}:${loc.zeroBasedCol}"
            if (seen.add(dedupKey)) {
                results.add(loc)
            }
        }
        return preferRealSourceLocations(results)
    }

    internal fun isBuildArtifactCopy(path: Path): Boolean {
        val normalized = path.toString().replace('\\', '/')
        return normalized.contains("/DerivedData/") ||
            normalized.contains("/Pods/Headers/") ||
            normalized.contains("/.build/")
    }

    /**
     * Drops copied build-artifact headers (such as `DerivedData` framework header copies) when
     * at least one real source location is present among multiple `sourcekit-lsp` candidates,
     * and collapses duplicate Apple Platform SDK headers by SDK-relative path preferring `iPhoneOS`.
     */
    internal fun preferRealSourceLocations(locations: List<LspTargetLocation>): List<LspTargetLocation> {
        if (locations.size <= 1) return locations
        val realSources = locations.filter { !isBuildArtifactCopy(it.targetPath) }
        val nonArtifacts = realSources.ifEmpty { locations }
        return deduplicateSdkLocations(nonArtifacts)
    }

    internal fun deduplicateSdkLocations(locations: List<LspTargetLocation>): List<LspTargetLocation> {
        if (locations.size <= 1) return locations
        data class SdkCandidate(val sdkRoot: String, val platform: String, val relativePath: String)
        data class WinningSdk(val priority: Int, val sdkRoot: String)

        val parsed = locations.map { loc ->
            val match = PLATFORM_SDK_REGEX.matchEntire(loc.targetPath.toString().replace('\\', '/'))
            if (match != null) {
                SdkCandidate(
                    sdkRoot = match.groupValues[1],
                    platform = match.groupValues[2],
                    relativePath = match.groupValues[3]
                )
            } else {
                null
            }
        }

        val winnersByRelPath = HashMap<String, WinningSdk>()
        for (candidate in parsed) {
            if (candidate == null) continue
            val priority = platformSdkPriority(candidate.platform)
            val existing = winnersByRelPath[candidate.relativePath]
            if (existing == null || priority < existing.priority) {
                winnersByRelPath[candidate.relativePath] = WinningSdk(priority, candidate.sdkRoot)
            }
        }
        if (winnersByRelPath.isEmpty()) return locations

        return locations.filterIndexed { index, _ ->
            val candidate = parsed[index] ?: return@filterIndexed true
            candidate.sdkRoot == winnersByRelPath[candidate.relativePath]?.sdkRoot
        }
    }

    private fun platformSdkPriority(platform: String): Int =
        when (platform.lowercase()) {
            "iphoneos" -> 0
            "iphonesimulator" -> 1
            "macosx" -> 2
            "appletvos" -> 3
            "appletvsimulator" -> 4
            "watchos" -> 5
            "watchsimulator" -> 6
            "xros" -> 7
            "xrsimulator" -> 8
            else -> 99
        }

    private fun extractLocations(
        client: LspClient,
        result: Either<out List<Location>?, out List<LocationLink>?>
    ): List<LspTargetLocation> {
        val locations = ArrayList<LspTargetLocation>()
        if (result.isLeft) {
            for (loc in result.left) {
                addLocation(client, loc.uri, loc.range, null, locations)
            }
        } else if (result.isRight) {
            for (link in result.right) {
                val range = link.targetSelectionRange ?: link.targetRange
                addLocation(client, link.targetUri, range, link.originSelectionRange, locations)
            }
        }
        return locations
    }

    private fun addLocation(
        client: LspClient,
        uri: String?,
        targetRange: Range?,
        originSelectionRange: Range?,
        out: MutableList<LspTargetLocation>
    ) {
        if (uri == null || !uri.startsWith("file:")) return
        try {
            val path = Path.of(URI.create(uri))
            val start = targetRange?.start
            val line = if (start == null) 0 else max(0, start.line)
            val col = if (start == null) 0 else max(0, start.character)
            var targetFile = client.descriptor.findFileByUri(uri)
            if (targetFile == null) {
                val fs = LocalFileSystem.getInstance()
                targetFile = fs.findFileByNioFile(path) ?: fs.refreshAndFindFileByNioFile(path)
            }
            out.add(LspTargetLocation(targetFile, path, targetRange, line, col, originSelectionRange))
        } catch (_: IllegalArgumentException) {
        }
    }

    fun resolveTargetOffset(targetFile: VirtualFile?, zeroBasedLine: Int, zeroBasedCol: Int): Int {
        if (targetFile == null) return 0
        val doc = FileDocumentManager.getInstance().getDocument(targetFile)
        if (doc == null || doc.lineCount == 0) return 0
        val line = zeroBasedLine.coerceIn(0, doc.lineCount - 1)
        val lineStart = doc.getLineStartOffset(line)
        val lineEnd = doc.getLineEndOffset(line)
        return min(lineStart + max(0, zeroBasedCol), lineEnd)
    }

    fun isSelfLocation(
        currentFile: VirtualFile,
        doc: Document?,
        wordRange: TextRange,
        loc: LspTargetLocation
    ): Boolean {
        val sameFile = currentFile == loc.targetFile || samePath(currentFile.path, loc.targetPath)
        if (!sameFile) return false
        val targetOffset = if (doc != null && doc.lineCount > 0) {
            val line = loc.zeroBasedLine.coerceIn(0, doc.lineCount - 1)
            val lineStart = doc.getLineStartOffset(line)
            val lineEnd = doc.getLineEndOffset(line)
            min(lineStart + max(0, loc.zeroBasedCol), lineEnd)
        } else {
            resolveTargetOffset(loc.targetFile, loc.zeroBasedLine, loc.zeroBasedCol)
        }
        return targetOffset in wordRange.startOffset..wordRange.endOffset
    }

    internal fun isSelfLocation(
        currentPath: String?,
        content: CharSequence?,
        wordRange: TextRange,
        loc: LspTargetLocation
    ): Boolean {
        if (!samePath(currentPath, loc.targetPath)) return false
        if (content == null || loc.zeroBasedLine < 0) return false
        val targetOffset = positionToOffset(content, loc.zeroBasedLine, loc.zeroBasedCol)
        return targetOffset in wordRange.startOffset..wordRange.endOffset
    }

    private fun positionToOffset(content: CharSequence, zeroBasedLine: Int, zeroBasedCol: Int): Int {
        var line = 0
        var idx = 0
        val len = content.length
        while (line < zeroBasedLine && idx < len) {
            if (content[idx] == '\n') line++
            idx++
        }
        if (line != zeroBasedLine) return len
        var lineEnd = idx
        while (lineEnd < len && content[lineEnd] != '\n' && content[lineEnd] != '\r') {
            lineEnd++
        }
        return min(idx + max(0, zeroBasedCol), lineEnd)
    }

    private fun samePath(vfsPath: String?, targetPath: Path): Boolean {
        if (vfsPath == null) return false
        return try {
            Path.of(vfsPath).toAbsolutePath().normalize() == targetPath.toAbsolutePath().normalize()
        } catch (_: RuntimeException) {
            false
        }
    }

    fun extractDeclarationSummary(
        targetFile: VirtualFile?,
        zeroBasedLine: Int,
        fallback: String
    ): String {
        if (targetFile == null) return fallback
        FileDocumentManager.getInstance().getCachedDocument(targetFile)?.let { cached ->
            return extractDeclarationSummary(cached.charsSequence, zeroBasedLine, fallback)
        }
        if (targetFile.isInLocalFileSystem) {
            try {
                val path = targetFile.toNioPath()
                if (Files.isRegularFile(path)) {
                    Files.lines(path, StandardCharsets.UTF_8).use { lines ->
                        val line = lines.skip(max(0, zeroBasedLine).toLong()).findFirst().orElse(null)
                        return sanitizeSummaryLine(line, fallback)
                    }
                }
            } catch (_: IOException) {
            } catch (_: UnsupportedOperationException) {
            }
        }
        val doc = FileDocumentManager.getInstance().getDocument(targetFile)
        return if (doc != null) extractDeclarationSummary(doc.charsSequence, zeroBasedLine, fallback) else fallback
    }

    fun extractDeclarationSummary(
        content: CharSequence?,
        zeroBasedLine: Int,
        fallback: String
    ): String {
        if (content == null || zeroBasedLine < 0) return fallback
        var lineIndex = 0
        var start = 0
        val len = content.length
        while (lineIndex < zeroBasedLine && start < len) {
            if (content[start] == '\n') {
                lineIndex++
            }
            start++
        }
        if (lineIndex != zeroBasedLine || start > len) return fallback
        var end = start
        while (end < len && content[end] != '\n' && content[end] != '\r') {
            end++
        }
        return sanitizeSummaryLine(content.subSequence(start, end).toString(), fallback)
    }

    private fun sanitizeSummaryLine(rawLine: String?, fallback: String): String {
        if (rawLine == null) return fallback
        val collapsed = rawLine.trim().replace(WHITESPACE_REGEX, " ")
        var end = collapsed.length
        while (end > 0) {
            val ch = collapsed[end - 1]
            if (ch == '{' || ch == ';' || ch.isWhitespace()) {
                end--
            } else {
                break
            }
        }
        val cleaned = collapsed.substring(0, end).trim()
        if (cleaned.isEmpty()) return fallback
        if (cleaned.length > MAX_SUMMARY_LENGTH) {
            return "${cleaned.substring(0, MAX_SUMMARY_LENGTH - 1).trim()}…"
        }
        return cleaned
    }

    fun relativeLocationString(
        project: Project,
        vf: VirtualFile,
        zeroBasedLine: Int
    ): String {
        val contentRoot = ProjectFileIndex.getInstance(project).getContentRootForFile(vf)
        val basePath = project.basePath
        val relativeTo = when {
            contentRoot != null && contentRoot.path != basePath -> contentRoot.parent
            contentRoot == null && basePath != null -> LocalFileSystem.getInstance().findFileByPath(basePath)
            else -> contentRoot
        }
        val rel = relativeTo?.let { VfsUtilCore.getRelativePath(vf, it) }
        val displayPath = rel ?: vf.name
        return "$displayPath:${max(0, zeroBasedLine) + 1}"
    }

    fun offsetToPosition(doc: Document?, text: CharSequence, offset: Int): Position {
        if (doc != null) {
            val clamped = offset.coerceIn(0, doc.textLength)
            val line = doc.getLineNumber(clamped)
            val col = clamped - doc.getLineStartOffset(line)
            return Position(line, col)
        }
        var line = 0
        var lineStart = 0
        val clamped = offset.coerceIn(0, text.length)
        for (i in 0 until clamped) {
            if (text[i] == '\n') {
                line++
                lineStart = i + 1
            }
        }
        return Position(line, clamped - lineStart)
    }
}
