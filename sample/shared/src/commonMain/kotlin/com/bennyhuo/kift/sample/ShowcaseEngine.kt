package com.bennyhuo.kift.sample

/**
 * Entry point shared across Swift, Objective-C, and XCTest targets in KiftShowcase.
 */
object ShowcaseRepository {
    fun defaultHighlights(): ArrayList<FeatureHighlight> {
        // Reserve extra capacity (16 slots for 5 items) to demonstrate backing-array stats.
        val list = ArrayList<FeatureHighlight>(16)
        list.add(FeatureHighlight("lsp", "SourceKit-LSP Intelligence", "Editor", 12, true))
        list.add(FeatureHighlight("bridge", "Bidirectional KMP Bridge", "Bridge", 8, true))
        list.add(FeatureHighlight("lldb", "Zero-JIT LLDB Formatter", "Debugger", 4, true))
        list.add(FeatureHighlight("layout", "Native Memory Layout Inspector", "Debugger", 15, true))
        list.add(FeatureHighlight("explorer", "Apple Device Explorer", "Tools", 19, true))
        return list
    }

    fun defaultMetrics(): LinkedHashMap<String, String> = linkedMapOf(
        "formatter" to "zero-jit-cached",
        "indexMode" to "shared-derived-data",
        "protocol" to "lldb-dap",
        "console" to "unified-oslog"
    )

    fun defaultFlags(): HashSet<String> = hashSetOf(
        "sourcekit-lsp",
        "kmp-bridge",
        "memory-layout",
        "device-explorer"
    )
}

fun createDefaultSnapshot(): DiagnosticSnapshot = DiagnosticSnapshot(
    isDebug = true,
    buildNumber = 202612,
    title = "Kift Showcase v0.11",
    activeTag = 7,
    payloadSize = 4096L,
    stage = ReleaseStage.PRODUCTION,
    highlights = ShowcaseRepository.defaultHighlights(),
    metrics = ShowcaseRepository.defaultMetrics(),
    activeFlags = ShowcaseRepository.defaultFlags()
)

fun formatSummary(snapshot: DiagnosticSnapshot): String {
    val verified = snapshot.verifiedCount()
    val avgMs = snapshot.averageLatencyMs()
    return "${snapshot.title} (#${snapshot.buildNumber}) — $verified/${snapshot.highlights.size} verified, avg ${avgMs}ms"
}

fun evaluateDiagnostics(snapshot: DiagnosticSnapshot, categoryFilter: String): List<FeatureHighlight> {
    if (categoryFilter.isBlank()) return snapshot.highlights.toList()
    return snapshot.highlights.filter { it.category.equals(categoryFilter, ignoreCase = true) }
}

/**
 * Deterministic Kotlin/Native breakpoint anchor for manual debugging and automated E2E tests.
 * When invoked from Swift with a bridged [snapshot], the Kotlin object carries a live
 * Objective-C wrapper in its `ExtraObjectData.associatedObject_` slot.
 */
fun inspectLiveSnapshot(snapshot: DiagnosticSnapshot): String {
    val highlights = snapshot.highlights
    val metrics = snapshot.metrics
    val flags = snapshot.activeFlags
    val summary = formatSummary(snapshot) // KIFT_BREAKPOINT_KOTLIN
    return "$summary [${highlights.size} items, ${metrics.size} metrics, ${flags.size} flags]"
}
