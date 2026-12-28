package com.bennyhuo.kift.debug

import com.google.gson.JsonObject
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.xdebugger.breakpoints.SuspendPolicy
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Source breakpoint specification serialized to DAP `setBreakpoints`.
 * Line numbers in [SourceBreakpointSpec] are 1-based per DAP specification.
 */
data class SourceBreakpointSpec(
    val line: Int,
    val condition: String? = null,
    val logMessage: String? = null
) {
    fun toDapMap(): Map<String, Any> = buildMap {
        put("line", line)
        if (!condition.isNullOrBlank()) {
            put("condition", condition)
        }
        if (!logMessage.isNullOrBlank()) {
            put("logMessage", logMessage)
        }
    }
}

/**
 * Parsed server response entry returned from DAP `setBreakpoints`.
 */
data class ResolvedBreakpoint(
    val id: Int?,
    val verified: Boolean,
    val message: String? = null
)

/**
 * Pure, testable breakpoint synchronization engine for DAP `setBreakpoints`.
 *
 * Tracks active breakpoints per normalized source file, queues updates before `attach` finishes
 * (`dapReady == false`), serializes per-file `setBreakpoints` calls on a single background thread
 * so rapid edits never race out of order, and maintains DAP breakpoint ID mappings for async
 * `breakpoint` verification and `stopped.hitBreakpointIds` lookups.
 */
class LldbDapBreakpointRegistry<B : Any>(
    private val filePathOf: (B) -> String,
    private val specOf: (B) -> SourceBreakpointSpec,
    private val sendSetBreakpoints: (sourcePath: String, specs: List<SourceBreakpointSpec>) -> CompletableFuture<List<ResolvedBreakpoint>>,
    private val onVerified: (B) -> Unit = {},
    private val onInvalid: (B, String) -> Unit = { _, _ -> }
) {
    private val lock = Any()
    private val breakpointsByFile = LinkedHashMap<String, MutableList<B>>()
    private val breakpointsByDapId = ConcurrentHashMap<Int, B>()
    private val dapIdsByBreakpoint = ConcurrentHashMap<B, Int>()
    private val pendingVerifiedDapIds = HashSet<Int>()
    private val syncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kift-dap-breakpoints").apply { isDaemon = true }
    }

    @Volatile
    var dapReady: Boolean = false

    @Volatile
    private var disposed: Boolean = false

    fun register(breakpoint: B) {
        val path = normalizePath(filePathOf(breakpoint))
        val shouldSync: Boolean
        synchronized(lock) {
            val list = breakpointsByFile.getOrPut(path) { mutableListOf() }
            if (!list.contains(breakpoint)) {
                list.add(breakpoint)
            }
            shouldSync = dapReady && !disposed
        }
        if (shouldSync) {
            scheduleFileSync(path)
        }
    }

    fun unregister(breakpoint: B) {
        val path = normalizePath(filePathOf(breakpoint))
        val shouldSync: Boolean
        synchronized(lock) {
            val list = breakpointsByFile[path]
            list?.remove(breakpoint)
            // Keep the empty key in `breakpointsByFile` only when syncing so DAP clears the file;
            // clean it up after syncing when no breakpoints remain.
            dapIdsByBreakpoint.remove(breakpoint)?.let { oldId ->
                breakpointsByDapId.remove(oldId, breakpoint)
            }
            shouldSync = dapReady && !disposed
        }
        if (shouldSync) {
            scheduleFileSync(path)
        }
    }

    /**
     * Synchronizes all currently registered files with the DAP server and waits up to
     * [timeoutSeconds] for all requests to complete. Called once after `attach` succeeds and
     * before `configurationDone`.
     */
    fun syncAllAndAwait(timeoutSeconds: Long = 10L) {
        val paths: List<String> = synchronized(lock) {
            breakpointsByFile.keys.toList()
        }
        if (paths.isEmpty()) return

        val futures = paths.map { scheduleFileSync(it) }
        try {
            CompletableFuture.allOf(*futures.toTypedArray()).get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (_: Exception) {
            // Do not block resuming the target indefinitely if a single breakpoint request stalls.
        }
    }

    /**
     * Handles an async DAP `breakpoint` event payload (`id`, `verified`, optional `message`).
     * Buffers verified IDs if the event arrives before `setBreakpoints` finishes recording the mapping.
     */
    fun handleBreakpointEvent(dapId: Int, verified: Boolean, message: String? = null) {
        val bp = synchronized(lock) {
            val mapped = breakpointsByDapId[dapId]
            if (mapped == null && verified) {
                pendingVerifiedDapIds.add(dapId)
            }
            mapped
        } ?: return

        if (verified) {
            onVerified(bp)
        } else if (!message.isNullOrBlank()) {
            onInvalid(bp, message)
        }
    }

    /**
     * Looks up the registered breakpoint associated with a DAP breakpoint ID (used for
     * `stopped.hitBreakpointIds`).
     */
    fun findBreakpointByDapId(dapId: Int): B? = synchronized(lock) { breakpointsByDapId[dapId] }

    /**
     * Falls back to matching a registered breakpoint by normalized source path and 1-based line
     * (or filename + line if paths differ by symlink/prefix).
     */
    fun findBreakpointByLocation(sourcePath: String, oneBasedLine: Int): B? {
        if (sourcePath.isBlank() || oneBasedLine <= 0) return null
        val normalized = normalizePath(sourcePath)
        val fileName = try {
            Path.of(normalized).fileName?.toString()
        } catch (_: Exception) {
            null
        }
        return synchronized(lock) {
            breakpointsByFile[normalized]
                ?.firstOrNull { specOf(it).line == oneBasedLine }
                ?.let { return@synchronized it }
            if (fileName.isNullOrEmpty()) return@synchronized null
            for ((path, list) in breakpointsByFile) {
                val candidateName = try {
                    Path.of(path).fileName?.toString()
                } catch (_: Exception) {
                    null
                }
                if (candidateName == fileName) {
                    list.firstOrNull { specOf(it).line == oneBasedLine }?.let { return@synchronized it }
                }
            }
            null
        }
    }

    fun dispose() {
        disposed = true
        syncExecutor.shutdownNow()
        synchronized(lock) {
            breakpointsByFile.clear()
            breakpointsByDapId.clear()
            dapIdsByBreakpoint.clear()
            pendingVerifiedDapIds.clear()
        }
    }

    private fun scheduleFileSync(path: String): CompletableFuture<Void> {
        val completion = CompletableFuture<Void>()
        if (disposed) {
            completion.complete(null)
            return completion
        }
        try {
            syncExecutor.execute {
                if (disposed) {
                    completion.complete(null)
                    return@execute
                }
                val snapshot: List<B>
                val specs: List<SourceBreakpointSpec>
                synchronized(lock) {
                    snapshot = breakpointsByFile[path]?.toList().orEmpty()
                    specs = snapshot.map(specOf)
                    if (snapshot.isEmpty()) {
                        breakpointsByFile.remove(path)
                    }
                }
                try {
                    val resolved = sendSetBreakpoints(path, specs).get(10L, TimeUnit.SECONDS)
                    updateResolvedMappings(snapshot, resolved)
                } catch (_: Exception) {
                    // Best-effort sync; keep existing state intact if the adapter rejects or times out.
                } finally {
                    completion.complete(null)
                }
            }
        } catch (_: Throwable) {
            completion.complete(null)
        }
        return completion
    }

    private fun updateResolvedMappings(sent: List<B>, resolved: List<ResolvedBreakpoint>) {
        val newlyVerified = ArrayList<B>()
        synchronized(lock) {
            // Remove stale IDs for breakpoints updated in this batch before writing new IDs.
            for (bp in sent) {
                dapIdsByBreakpoint.remove(bp)?.let { oldId ->
                    breakpointsByDapId.remove(oldId, bp)
                }
            }
            val count = minOf(sent.size, resolved.size)
            for (i in 0 until count) {
                val bp = sent[i]
                val result = resolved[i]
                val pendingVerified = if (result.id != null) {
                    breakpointsByDapId[result.id] = bp
                    dapIdsByBreakpoint[bp] = result.id
                    pendingVerifiedDapIds.remove(result.id)
                } else {
                    false
                }
                if (result.verified || pendingVerified) {
                    newlyVerified.add(bp)
                }
            }
        }
        for (bp in newlyVerified) {
            onVerified(bp)
        }
    }

    companion object {
        internal fun normalizePath(rawPath: String): String = try {
            Path.of(rawPath).toAbsolutePath().normalize().toString()
        } catch (_: Exception) {
            rawPath
        }
    }
}

/**
 * IntelliJ-bound wrapper around [LldbDapBreakpointRegistry] bridging [XLineBreakpoint] objects to
 * DAP `setBreakpoints` requests via [DapClient].
 */
class LldbDapBreakpointManager(
    private val dapClientProvider: () -> DapClient?,
    private val onVerified: (XLineBreakpoint<*>) -> Unit,
    private val onInvalid: (XLineBreakpoint<*>, String) -> Unit
) {
    private val registry = LldbDapBreakpointRegistry<XLineBreakpoint<*>>(
        filePathOf = { bp -> VfsUtilCore.urlToPath(bp.fileUrl) },
        specOf = Companion::toSpec,
        sendSetBreakpoints = { sourcePath, specs -> sendSetBreakpoints(sourcePath, specs) },
        onVerified = onVerified,
        onInvalid = onInvalid
    )

    var dapReady: Boolean
        get() = registry.dapReady
        set(value) {
            registry.dapReady = value
        }

    fun registerBreakpoint(breakpoint: XLineBreakpoint<*>) {
        registry.register(breakpoint)
    }

    fun unregisterBreakpoint(breakpoint: XLineBreakpoint<*>) {
        registry.unregister(breakpoint)
    }

    fun syncAllAndAwait(timeoutSeconds: Long = 10L) {
        registry.syncAllAndAwait(timeoutSeconds)
    }

    fun handleBreakpointEvent(body: JsonObject) {
        val bpObj = body.getAsJsonObject("breakpoint") ?: return
        val id = bpObj.get("id")?.takeIf { it.isJsonPrimitive }?.asInt ?: return
        val verified = bpObj.get("verified")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        val message = bpObj.get("message")?.takeIf { it.isJsonPrimitive }?.asString
        registry.handleBreakpointEvent(id, verified, message)
    }

    fun findBreakpointByDapId(dapId: Int): XLineBreakpoint<*>? = registry.findBreakpointByDapId(dapId)

    fun findBreakpointByLocation(sourcePath: String, oneBasedLine: Int): XLineBreakpoint<*>? =
        registry.findBreakpointByLocation(sourcePath, oneBasedLine)

    fun dispose() {
        registry.dispose()
    }

    private fun sendSetBreakpoints(
        sourcePath: String,
        specs: List<SourceBreakpointSpec>
    ): CompletableFuture<List<ResolvedBreakpoint>> {
        val client = dapClientProvider() ?: return CompletableFuture.completedFuture(emptyList())
        val args = mapOf(
            "source" to mapOf("path" to sourcePath),
            "breakpoints" to specs.map { it.toDapMap() }
        )
        return client.sendRequest("setBreakpoints", args).thenApply { body ->
            parseResolvedBreakpoints(body)
        }
    }

    companion object {
        internal fun toSpec(bp: XLineBreakpoint<*>): SourceBreakpointSpec {
            val condition = bp.conditionExpression?.expression?.takeIf { it.isNotBlank() }
            val logMessage = if (bp.suspendPolicy == SuspendPolicy.NONE) {
                bp.logExpressionObject?.expression?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            // IntelliJ line numbers are 0-based; DAP expects 1-based line numbers.
            return SourceBreakpointSpec(
                line = bp.line + 1,
                condition = condition,
                logMessage = logMessage
            )
        }

        internal fun parseResolvedBreakpoints(body: JsonObject): List<ResolvedBreakpoint> {
            val array = body.getAsJsonArray("breakpoints") ?: return emptyList()
            val result = ArrayList<ResolvedBreakpoint>(array.size())
            for (elem in array) {
                val obj = elem.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asInt
                val verified = obj.get("verified")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                val message = obj.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                result.add(ResolvedBreakpoint(id = id, verified = verified, message = message))
            }
            return result
        }
    }
}
