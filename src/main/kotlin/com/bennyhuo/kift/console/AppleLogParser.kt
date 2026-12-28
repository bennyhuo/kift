package com.bennyhuo.kift.console

import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Parses Apple runtime output from both stdio (`NSLog`, `print`, `stderr`) and Simulator
 * Apple Unified Logging (`simctl spawn <udid> log stream --style ndjson`) into structured
 * [AppleLogEntry] records.
 */
object AppleLogParser {
    private val ANSI_ESCAPE_REGEX = Regex("\\u001B\\[[;\\d]*[ -/]*[@-~]")
    private val NSLOG_PREFIX_REGEX = Regex(
        "^(\\d{4}-\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d{3,6})(?:[+-]\\d{4})?\\s+([^\\s\\[]+)\\[(\\d+):([0-9a-fA-Fx]+)]\\s?(.*)$"
    )
    private val UNIFIED_TS_REGEX = Regex("^(\\d{4}-\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d{3,6})")
    private val LEVEL_PREFIX_REGEX = Regex("^\\[(D|DEBUG|I|INFO|W|WARN|WARNING|E|ERR|ERROR|F|FAULT|FATAL)]\\s+(.*)$", RegexOption.IGNORE_CASE)
    private val ANGLE_SOURCE_REGEX = Regex("^<([^<>:\\s]+\\.[A-Za-z0-9_+]+):(\\d+)(?:::([^<>]+))?>\\s+(.*)$")
    private val BRACKET_SOURCE_REGEX = Regex("^\\[([^\\]\\s:]+\\.(?:swift|kt|kts|m|mm|h|hpp|c|cpp|cc)):(\\d+)]\\s+(.*)$", RegexOption.IGNORE_CASE)

    private val FULL_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private val SHORT_TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)

    fun parseStdioLine(
        rawLine: String,
        isErrorStream: Boolean,
        isSystem: Boolean = false,
        sequence: Long = 0L,
        arrivalMs: Long = System.currentTimeMillis()
    ): AppleLogEntry {
        val cleaned = stripControlSuffixAndAnsi(rawLine)
        if (isSystem) {
            val (tsFull, tsShort) = formatArrivalTimestamp(arrivalMs)
            return AppleLogEntry(
                sequence = sequence,
                arrivalMs = arrivalMs,
                origin = AppleLogOrigin.SYSTEM,
                timestampFull = tsFull,
                timestampShort = tsShort,
                processName = null,
                pid = null,
                tid = null,
                level = AppleLogLevel.SYSTEM,
                subsystem = null,
                category = null,
                library = null,
                source = null,
                message = cleaned,
                rawLine = cleaned,
                dedupKey = cleaned.trim()
            )
        }

        val nslogMatch = NSLOG_PREFIX_REGEX.matchEntire(cleaned)
        if (nslogMatch != null) {
            val datePart = nslogMatch.groupValues[1]
            val timePart = normalizeMillis(nslogMatch.groupValues[2])
            val processName = nslogMatch.groupValues[3]
            val pid = nslogMatch.groupValues[4].toIntOrNull()
            val tid = nslogMatch.groupValues[5]
            val body = nslogMatch.groupValues[6]

            val (embeddedLevel, source, message) = extractEmbeddedMetadata(body)
            // NSLog always writes to stderr; default to DEFAULT unless the body signals a real error/warning.
            val level = embeddedLevel ?: inferLevelFromMessage(message, defaultLevel = AppleLogLevel.DEFAULT)

            return AppleLogEntry(
                sequence = sequence,
                arrivalMs = arrivalMs,
                origin = AppleLogOrigin.NSLOG,
                timestampFull = "$datePart $timePart",
                timestampShort = timePart,
                processName = processName,
                pid = pid,
                tid = tid,
                level = level,
                subsystem = null,
                category = null,
                library = null,
                source = source,
                message = message,
                rawLine = cleaned,
                dedupKey = body.trim()
            )
        }

        val (tsFull, tsShort) = formatArrivalTimestamp(arrivalMs)
        val (embeddedLevel, source, message) = extractEmbeddedMetadata(cleaned)
        val defaultLevel = if (isErrorStream) {
            inferStderrDefaultLevel(message)
        } else {
            inferLevelFromMessage(message, defaultLevel = AppleLogLevel.DEFAULT)
        }
        return AppleLogEntry(
            sequence = sequence,
            arrivalMs = arrivalMs,
            origin = if (isErrorStream) AppleLogOrigin.STDERR else AppleLogOrigin.STDOUT,
            timestampFull = tsFull,
            timestampShort = tsShort,
            processName = null,
            pid = null,
            tid = null,
            level = embeddedLevel ?: defaultLevel,
            subsystem = null,
            category = null,
            library = null,
            source = source,
            message = message,
            rawLine = cleaned,
            dedupKey = cleaned.trim()
        )
    }

    fun parseUnifiedLogJson(
        line: String,
        sequence: Long = 0L,
        arrivalMs: Long = System.currentTimeMillis()
    ): AppleLogEntry? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return null

        val obj = try {
            JsonParser.parseString(trimmed).takeIf { it.isJsonObject }?.asJsonObject
        } catch (_: Exception) {
            null
        } ?: return null

        val eventType = obj.get("eventType")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (eventType != "logEvent") return null

        val eventMessage = obj.get("eventMessage")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val rawTimestamp = obj.get("timestamp")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val (tsFull, tsShort) = parseUnifiedTimestamp(rawTimestamp, arrivalMs)

        val processPath = obj.get("processImagePath")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val processName = basenameOf(processPath)
        val senderPath = obj.get("senderImagePath")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val library = basenameOf(senderPath)

        val pid = obj.get("processID")?.takeIf { it.isJsonPrimitive }?.asInt
        val tid = obj.get("threadID")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
        val subsystem = obj.get("subsystem")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val category = obj.get("category")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }

        val osLevel = when (obj.get("messageType")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase(Locale.ROOT)) {
            "debug" -> AppleLogLevel.DEBUG
            "info" -> AppleLogLevel.INFO
            "error" -> AppleLogLevel.ERROR
            "fault" -> AppleLogLevel.FAULT
            else -> AppleLogLevel.DEFAULT
        }

        val (embeddedLevel, source, cleanMessage) = extractEmbeddedMetadata(eventMessage)
        val effectiveLevel = when {
            osLevel == AppleLogLevel.FAULT || osLevel == AppleLogLevel.ERROR -> osLevel
            embeddedLevel != null -> embeddedLevel
            else -> osLevel
        }

        val isAppleSystem = subsystem?.startsWith("com.apple.") == true &&
            effectiveLevel.severity < AppleLogLevel.ERROR.severity

        return AppleLogEntry(
            sequence = sequence,
            arrivalMs = arrivalMs,
            origin = AppleLogOrigin.OSLOG,
            timestampFull = tsFull,
            timestampShort = tsShort,
            processName = processName,
            pid = pid,
            tid = tid,
            level = effectiveLevel,
            subsystem = subsystem,
            category = category,
            library = library,
            source = source,
            message = cleanMessage,
            rawLine = eventMessage,
            dedupKey = eventMessage.trim(),
            isAppleSystemLog = isAppleSystem
        )
    }

    private fun extractEmbeddedMetadata(rawBody: String): Triple<AppleLogLevel?, AppleLogSource?, String> {
        var rest = rawBody
        var level: AppleLogLevel? = null
        var source: AppleLogSource? = null

        val levelMatch = LEVEL_PREFIX_REGEX.matchEntire(rest)
        if (levelMatch != null) {
            level = AppleLogLevel.fromTag(levelMatch.groupValues[1])
            rest = levelMatch.groupValues[2]
        }

        val angleMatch = ANGLE_SOURCE_REGEX.matchEntire(rest)
        if (angleMatch != null) {
            val file = angleMatch.groupValues[1]
            val line = angleMatch.groupValues[2].toIntOrNull()
            val symbol = angleMatch.groupValues[3].takeIf { it.isNotBlank() }
            val rawTag = buildString {
                append('<').append(file).append(':').append(angleMatch.groupValues[2])
                if (symbol != null) append("::").append(symbol)
                append('>')
            }
            source = AppleLogSource(fileName = file, line = line, symbol = symbol, rawTag = rawTag)
            rest = angleMatch.groupValues[4]
        } else {
            val bracketMatch = BRACKET_SOURCE_REGEX.matchEntire(rest)
            if (bracketMatch != null) {
                val file = bracketMatch.groupValues[1]
                val line = bracketMatch.groupValues[2].toIntOrNull()
                source = AppleLogSource(
                    fileName = file,
                    line = line,
                    symbol = null,
                    rawTag = "[$file:${bracketMatch.groupValues[2]}]"
                )
                rest = bracketMatch.groupValues[3]
            }
        }

        return Triple(level, source, rest)
    }

    private fun inferLevelFromMessage(message: String, defaultLevel: AppleLogLevel): AppleLogLevel {
        val trimmed = message.trimStart()
        return when {
            trimmed.startsWith("*** Terminating app", ignoreCase = true) ||
                trimmed.startsWith("Fatal error:", ignoreCase = true) -> AppleLogLevel.FAULT
            trimmed.startsWith("*** Assertion failure", ignoreCase = true) ||
                trimmed.startsWith("ERROR:", ignoreCase = true) -> AppleLogLevel.ERROR
            trimmed.startsWith("WARNING:", ignoreCase = true) -> AppleLogLevel.WARNING
            else -> defaultLevel
        }
    }

    private fun inferStderrDefaultLevel(message: String): AppleLogLevel {
        val trimmed = message.trimStart()
        return when {
            trimmed.startsWith("warning:", ignoreCase = true) -> AppleLogLevel.WARNING
            trimmed.startsWith("note:", ignoreCase = true) -> AppleLogLevel.INFO
            trimmed.startsWith("Fatal error:", ignoreCase = true) ||
                trimmed.startsWith("*** Terminating app", ignoreCase = true) -> AppleLogLevel.FAULT
            else -> AppleLogLevel.ERROR
        }
    }

    private fun parseUnifiedTimestamp(raw: String, fallbackMs: Long): Pair<String, String> {
        val match = UNIFIED_TS_REGEX.find(raw)
        if (match != null) {
            val date = match.groupValues[1]
            val time = normalizeMillis(match.groupValues[2])
            return "$date $time" to time
        }
        return formatArrivalTimestamp(fallbackMs)
    }

    private fun normalizeMillis(rawTime: String): String {
        val dot = rawTime.indexOf('.')
        if (dot < 0 || rawTime.length <= dot + 4) return rawTime
        return rawTime.substring(0, dot + 4)
    }

    private fun formatArrivalTimestamp(epochMs: Long): Pair<String, String> {
        val zdt = Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
        return FULL_TIME_FORMATTER.format(zdt) to SHORT_TIME_FORMATTER.format(zdt)
    }

    private fun basenameOf(path: String): String? {
        if (path.isBlank()) return null
        val slash = path.lastIndexOf('/')
        val base = if (slash >= 0) path.substring(slash + 1) else path
        return base.takeIf { it.isNotBlank() }
    }

    private fun stripControlSuffixAndAnsi(raw: String): String {
        val noNewline = raw.trimEnd('\r', '\n')
        return if ('\u001B' in noNewline) ANSI_ESCAPE_REGEX.replace(noNewline, "") else noNewline
    }
}

/**
 * Deduplicates `NSLog` lines that appear simultaneously on process `stderr` and in Simulator
 * Unified Logging (`simctl spawn ... log stream`) with an empty subsystem.
 *
 * Genuine `os.Logger` / `os_log` messages with a non-empty subsystem are never suppressed.
 */
class AppleLogDeduplicator(
    private val windowMs: Long = 2_500L,
    private val maxEntries: Int = 256
) {
    private data class SeenRecord(val origin: AppleLogOrigin, val arrivalMs: Long)

    private val recent = LinkedHashMap<String, SeenRecord>(maxEntries + 1, 0.75f, true)

    @Synchronized
    fun shouldDrop(entry: AppleLogEntry): Boolean {
        val isBlankSubsystemOsLog = entry.origin == AppleLogOrigin.OSLOG && entry.subsystem.isNullOrBlank()
        val isNsLog = entry.origin == AppleLogOrigin.NSLOG
        if (!isBlankSubsystemOsLog && !isNsLog) return false

        val key = entry.dedupKey
        if (key.isEmpty()) return false

        val now = entry.arrivalMs
        pruneExpired(now)

        val existing = recent[key]
        if (existing != null && existing.origin != entry.origin && kotlin.math.abs(now - existing.arrivalMs) <= windowMs) {
            // Matched counterpart from the opposite stream within the dedup window; consume and drop duplicate.
            recent.remove(key)
            return true
        }

        recent[key] = SeenRecord(entry.origin, now)
        while (recent.size > maxEntries) {
            val eldest = recent.entries.iterator().next()
            recent.remove(eldest.key)
        }
        return false
    }

    @Synchronized
    fun clear() {
        recent.clear()
    }

    private fun pruneExpired(nowMs: Long) {
        val iter = recent.entries.iterator()
        while (iter.hasNext()) {
            val record = iter.next().value
            if (nowMs - record.arrivalMs > windowMs) {
                iter.remove()
            }
        }
    }
}
