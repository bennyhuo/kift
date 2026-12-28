package com.bennyhuo.kift.sample

enum class ReleaseStage {
    DRAFT,
    BETA,
    PRODUCTION
}

/**
 * Represents a single Kift capability card rendered in the iOS Showcase app.
 */
data class FeatureHighlight(
    val id: String,
    val title: String,
    val category: String,
    val latencyMs: Int,
    val verified: Boolean
)

/**
 * Base diagnostic carrier with a 1-byte flag so subclass alignment naturally produces
 * visible padding bytes in Kotlin/Native Memory Layout Inspector.
 */
open class BaseDiagnostic(
    val isDebug: Boolean
)

/**
 * Rich Kotlin/Native domain object intentionally laid out with mixed primitive widths,
 * GC object references, and an over-allocated ArrayList backing buffer so both the
 * zero-JIT LLDB formatter and the Kotlin/Native Memory Layout Inspector showcase
 * alignment padding, GC reference drill-down, container waste, and ObjC associatedObject_.
 */
class DiagnosticSnapshot(
    isDebug: Boolean,
    val buildNumber: Int,
    val title: String,
    val activeTag: Byte,
    val payloadSize: Long,
    val stage: ReleaseStage,
    val highlights: ArrayList<FeatureHighlight>,
    val metrics: LinkedHashMap<String, String>,
    val activeFlags: HashSet<String>
) : BaseDiagnostic(isDebug) {
    fun verifiedCount(): Int = highlights.count { it.verified }

    fun averageLatencyMs(): Int {
        if (highlights.isEmpty()) return 0
        return highlights.sumOf { it.latencyMs } / highlights.size
    }
}
