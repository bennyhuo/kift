package com.bennyhuo.kift.debug

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

/**
 * Strongly typed model for the JSON report emitted by `kmp_kotlin_lldb.py`'s `kift-layout` command.
 */
data class KotlinMemoryLayoutReport(
    val address: String,
    val qualifiedName: String,
    val simpleName: String,
    val kind: String,
    val ptrSize: Int,
    val headerRaw: String,
    val gcTagBits: Int,
    val typeInfoAddr: String,
    val superTypeName: String,
    val typeFlags: Long?,
    val hasExtraObjectData: Boolean,
    val extraObjectDataAddr: String?,
    val associatedObjectRawAddr: String?,
    val associatedObjC: AssociatedObjCInfo?,
    val hasWeakReferenceCounter: Boolean,
    val totalSize: Int,
    val headerSize: Int,
    val payloadSize: Int,
    val paddingSize: Int,
    val utilizationPercent: Double,
    val arrayCount: Int,
    val arrayElemType: String,
    val arrayElemSize: Int,
    val segments: List<MemorySegment>,
    val containerStats: ContainerStats?,
    val rawHex: String
) {
    data class MemorySegment(
        val offset: Int,
        val size: Int,
        val kind: String,
        val name: String,
        val typeName: String,
        val value: String,
        val childAddress: String?,
        val isGcRef: Boolean
    ) {
        val endOffset: Int
            get() = offset + size
    }

    data class ObjCIvarInfo(
        val name: String,
        val type: String,
        val value: String
    )

    data class AssociatedObjCInfo(
        val address: String,
        val className: String,
        val description: String,
        val ivars: List<ObjCIvarInfo>
    )

    data class ContainerStats(
        val kind: String,
        val backingAddress: String,
        val usedCount: Int,
        val capacity: Int,
        val backingBytes: Int,
        val wastedBytes: Int
    )

    companion object {
        const val JSON_BEGIN = "__KIFT_LAYOUT_JSON_BEGIN__"
        const val JSON_END = "__KIFT_LAYOUT_JSON_END__"

        fun parseFromLldbOutput(rawOutput: String): Result<KotlinMemoryLayoutReport> {
            val startIdx = rawOutput.indexOf(JSON_BEGIN)
            val endIdx = rawOutput.indexOf(JSON_END)
            val hasMarkers = startIdx >= 0 && endIdx > startIdx
            val jsonText = if (hasMarkers) {
                rawOutput.substring(startIdx + JSON_BEGIN.length, endIdx).trim()
            } else {
                rawOutput.trim()
            }
            if (jsonText.isEmpty()) {
                return Result.failure(IllegalStateException("Empty layout output from LLDB."))
            }
            if (!hasMarkers && !jsonText.startsWith("{")) {
                return Result.failure(IllegalStateException("LLDB returned non-JSON output: $jsonText"))
            }
            return try {
                val root = JsonParser.parseString(jsonText).asJsonObject
                val err = root.str("error")
                if (!err.isNullOrBlank()) {
                    return Result.failure(IllegalStateException(err))
                }
                val segments = root.getAsJsonArray("segments")?.mapNotNull { el ->
                    val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    MemorySegment(
                        offset = o.int("offset", 0),
                        size = o.int("size", 0),
                        kind = o.str("kind").orEmpty(),
                        name = o.str("name").orEmpty(),
                        typeName = o.str("typeName").orEmpty(),
                        value = o.str("value").orEmpty(),
                        childAddress = o.str("childAddress")?.takeIf { it.isNotBlank() },
                        isGcRef = o.bool("isGcRef", false)
                    )
                }.orEmpty()

                val assocObjC = root.obj("associatedObjC")?.let { o ->
                    val ivars = o.getAsJsonArray("ivars")?.mapNotNull { iv ->
                        val io = iv.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                        ObjCIvarInfo(
                            name = io.str("name").orEmpty(),
                            type = io.str("type").orEmpty(),
                            value = io.str("value").orEmpty()
                        )
                    }.orEmpty()
                    AssociatedObjCInfo(
                        address = o.str("address").orEmpty(),
                        className = o.str("className").orEmpty(),
                        description = o.str("description").orEmpty(),
                        ivars = ivars
                    )
                }

                val container = root.obj("containerStats")?.let { c ->
                    ContainerStats(
                        kind = c.str("kind").orEmpty(),
                        backingAddress = c.str("backingAddress").orEmpty(),
                        usedCount = c.int("usedCount", 0),
                        capacity = c.int("capacity", 0),
                        backingBytes = c.int("backingBytes", 0),
                        wastedBytes = c.int("wastedBytes", 0)
                    )
                }

                Result.success(
                    KotlinMemoryLayoutReport(
                        address = root.str("address").orEmpty(),
                        qualifiedName = root.str("qualifiedName").orEmpty(),
                        simpleName = root.str("simpleName").orEmpty(),
                        kind = root.str("kind").orEmpty(),
                        ptrSize = root.int("ptrSize", 8),
                        headerRaw = root.str("headerRaw").orEmpty(),
                        gcTagBits = root.int("gcTagBits", 0),
                        typeInfoAddr = root.str("typeInfoAddr").orEmpty(),
                        superTypeName = root.str("superTypeName").orEmpty(),
                        typeFlags = root.longOrNull("typeFlags"),
                        hasExtraObjectData = root.bool("hasExtraObjectData", false),
                        extraObjectDataAddr = root.str("extraObjectDataAddr"),
                        associatedObjectRawAddr = root.str("associatedObjectRawAddr"),
                        associatedObjC = assocObjC,
                        hasWeakReferenceCounter = root.bool("hasWeakReferenceCounter", false),
                        totalSize = root.int("totalSize", 0),
                        headerSize = root.int("headerSize", 8),
                        payloadSize = root.int("payloadSize", 0),
                        paddingSize = root.int("paddingSize", 0),
                        utilizationPercent = root.double("utilizationPercent", 100.0),
                        arrayCount = root.int("arrayCount", 0),
                        arrayElemType = root.str("arrayElemType").orEmpty(),
                        arrayElemSize = root.int("arrayElemSize", 0),
                        segments = segments,
                        containerStats = container,
                        rawHex = root.str("rawHex").orEmpty()
                    )
                )
            } catch (t: Throwable) {
                Result.failure(IllegalStateException("Failed to parse layout JSON: ${t.message}", t))
            }
        }

        fun formatHexDump(rawHex: String, baseAddressHex: String): String {
            if (rawHex.length < 2) return "(no raw memory bytes captured)"
            val byteCount = rawHex.length / 2
            val baseAddr = baseAddressHex.removePrefix("0x").removePrefix("0X").toULongOrNull(16) ?: 0UL
            return buildString {
                var row = 0
                while (row < byteCount) {
                    val rowAddr = baseAddr + row.toULong()
                    append(String.format(Locale.ROOT, "+%04X  0x%x:  ", row, rowAddr.toLong()))
                    val ascii = StringBuilder()
                    for (col in 0 until 16) {
                        val idx = row + col
                        if (col == 8) append(' ')
                        if (idx < byteCount) {
                            val hi = rawHex[idx * 2]
                            val lo = rawHex[idx * 2 + 1]
                            append(hi.uppercaseChar()).append(lo.uppercaseChar()).append(' ')
                            val b = rawHex.substring(idx * 2, idx * 2 + 2).toIntOrNull(16) ?: 0
                            ascii.append(if (b in 32..126) b.toChar() else '.')
                        } else {
                            append("   ")
                            ascii.append(' ')
                        }
                    }
                    append(" |")
                    append(ascii)
                    append('|')
                    if (row + 16 < byteCount) append('\n')
                    row += 16
                }
            }
        }

        fun formatPlainTextReport(report: KotlinMemoryLayoutReport): String = buildString {
            appendLine("${report.qualifiedName} @ ${report.address}")
            appendLine(
                "Total: ${report.totalSize} B | Header: ${report.headerSize} B | " +
                    "Payload: ${report.payloadSize} B | Padding: ${report.paddingSize} B " +
                    "(${report.utilizationPercent}% used)"
            )
            if (report.superTypeName.isNotBlank()) {
                appendLine("Superclass: ${report.superTypeName}")
            }
            if (report.hasExtraObjectData) {
                appendLine("ExtraObjectData: ${report.extraObjectDataAddr}")
                report.associatedObjC?.let { objc ->
                    appendLine("Associated ObjC Object: ${objc.className} @ ${objc.address}")
                    if (objc.description.isNotBlank()) {
                        appendLine("  Description: ${objc.description}")
                    }
                    for (ivar in objc.ivars) {
                        appendLine("  ivar ${ivar.name}: ${ivar.type} = ${ivar.value}")
                    }
                } ?: report.associatedObjectRawAddr?.let { raw ->
                    appendLine("Associated Object (raw): $raw")
                }
            }
            report.containerStats?.let { cs ->
                appendLine(
                    "Backing Storage (${cs.kind}): ${cs.backingBytes} B @ ${cs.backingAddress} " +
                        "(used ${cs.usedCount} / capacity ${cs.capacity}, unused ${cs.wastedBytes} B)"
                )
            }
            appendLine()
            appendLine(String.format(Locale.ROOT, "%-12s %-7s %-10s %-28s %-20s %s", "OFFSET", "SIZE", "KIND", "NAME", "TYPE", "VALUE"))
            for (seg in report.segments) {
                val off = String.format(Locale.ROOT, "+0x%02X (+%d)", seg.offset, seg.offset)
                appendLine(
                    String.format(
                        Locale.ROOT,
                        "%-12s %-7s %-10s %-28s %-20s %s",
                        off,
                        "${seg.size} B",
                        seg.kind,
                        seg.name,
                        seg.typeName,
                        seg.value
                    )
                )
            }
        }

        private fun JsonObject.str(key: String): String? =
            get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString

        private fun JsonObject.int(key: String, default: Int): Int =
            get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asInt ?: default

        private fun JsonObject.longOrNull(key: String): Long? =
            get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asLong

        private fun JsonObject.double(key: String, default: Double): Double =
            get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asDouble ?: default

        private fun JsonObject.bool(key: String, default: Boolean): Boolean =
            get(key)?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asBoolean ?: default

        private fun JsonObject.obj(key: String): JsonObject? {
            val el: JsonElement = get(key) ?: return null
            return if (el.isJsonObject) el.asJsonObject else null
        }
    }
}
