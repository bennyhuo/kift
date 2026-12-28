package com.bennyhuo.kift.console

/**
 * Formats structured [AppleLogEntry] instances into styled segments and source hyperlinks
 * according to the user's [AppleConsoleSettings].
 */
object AppleLogFormatter {
    enum class SegmentStyle {
        META_DIM,
        LEVEL_DEBUG,
        LEVEL_INFO,
        LEVEL_DEFAULT,
        LEVEL_WARNING,
        LEVEL_ERROR,
        LEVEL_FAULT,
        SUBSYSTEM,
        SOURCE_LINK,
        MESSAGE_NORMAL,
        MESSAGE_DEBUG,
        MESSAGE_WARNING,
        MESSAGE_ERROR,
        MESSAGE_SYSTEM
    }

    data class FormattedSegment(
        val text: String,
        val style: SegmentStyle,
        val sourceLink: AppleLogSource? = null
    )

    private val INLINE_SOURCE_REGEX = Regex(
        "\\b([A-Za-z0-9_+.-]+\\.(?:swift|kt|kts|m|mm|h|hpp|c|cpp|cc)):(\\d+)\\b"
    )

    fun format(entry: AppleLogEntry, settings: AppleConsoleSettings): List<FormattedSegment> {
        if (entry.origin == AppleLogOrigin.SYSTEM) {
            return listOf(FormattedSegment("${entry.message}\n", SegmentStyle.MESSAGE_SYSTEM))
        }

        val segments = ArrayList<FormattedSegment>(8)
        var hasPrefix = false

        fun appendPrefixSeparator() {
            if (hasPrefix) {
                segments.add(FormattedSegment(" ", SegmentStyle.META_DIM))
            }
            hasPrefix = true
        }

        // 1. Timestamp
        val tsText = when (settings.timestampMode) {
            AppleTimestampMode.HIDDEN -> null
            AppleTimestampMode.TIME_ONLY -> entry.timestampShort ?: entry.timestampFull
            AppleTimestampMode.FULL -> entry.timestampFull ?: entry.timestampShort
        }
        if (!tsText.isNullOrBlank()) {
            appendPrefixSeparator()
            segments.add(FormattedSegment(tsText, SegmentStyle.META_DIM))
        }

        // 2. Process name and/or PID:TID
        val procPart = buildProcessPart(entry, settings)
        if (procPart != null) {
            appendPrefixSeparator()
            segments.add(FormattedSegment(procPart, SegmentStyle.META_DIM))
        }

        // 3. Level badge (omit noisy blank badge for plain DEFAULT messages)
        if (settings.showLevel && entry.level != AppleLogLevel.DEFAULT) {
            appendPrefixSeparator()
            segments.add(FormattedSegment("[${entry.level.badge}]", levelStyle(entry.level)))
        }

        // 4. Unified Logging Subsystem & Category
        if (settings.showSubsystemCategory) {
            val subCat = buildSubsystemCategoryPart(entry)
            if (subCat != null) {
                appendPrefixSeparator()
                segments.add(FormattedSegment(subCat, SegmentStyle.SUBSYSTEM))
            }
        }

        // 5. Sender Library (Xcode's Library metadata column)
        if (settings.showLibrary && !entry.library.isNullOrBlank()) {
            appendPrefixSeparator()
            segments.add(FormattedSegment("(${entry.library})", SegmentStyle.META_DIM))
        }

        // 6. Parsed source location (`file:line` or `file:line::symbol`) as clickable link
        if (settings.showSource && entry.source != null) {
            appendPrefixSeparator()
            val src = entry.source
            val display = buildString {
                append(src.fileName)
                if (src.line != null) append(':').append(src.line)
                if (settings.showSourceSymbol && !src.symbol.isNullOrBlank()) {
                    append("::").append(src.symbol)
                }
            }
            segments.add(FormattedSegment(display, SegmentStyle.SOURCE_LINK, sourceLink = src))
        }

        // 7. Message body (with inline `file.ext:line` hyperlink detection)
        if (hasPrefix) {
            segments.add(FormattedSegment(" ", SegmentStyle.META_DIM))
        }
        appendMessageWithInlineLinks(entry.message, messageStyle(entry.level), segments)
        segments.add(FormattedSegment("\n", messageStyle(entry.level)))
        return segments
    }

    fun formatPlainText(entry: AppleLogEntry, settings: AppleConsoleSettings): String =
        format(entry, settings).joinToString("") { it.text }

    private fun buildProcessPart(entry: AppleLogEntry, settings: AppleConsoleSettings): String? {
        val name = if (settings.showProcess) entry.processName?.takeIf { it.isNotBlank() } else null
        val pidTid = if (settings.showPidTid) {
            when {
                entry.pid != null && !entry.tid.isNullOrBlank() -> "[${entry.pid}:${entry.tid}]"
                entry.pid != null -> "[${entry.pid}]"
                !entry.tid.isNullOrBlank() -> "[${entry.tid}]"
                else -> null
            }
        } else {
            null
        }
        return when {
            name != null && pidTid != null -> "$name$pidTid"
            name != null -> name
            pidTid != null -> pidTid
            else -> null
        }
    }

    private fun buildSubsystemCategoryPart(entry: AppleLogEntry): String? {
        val sub = entry.subsystem?.takeIf { it.isNotBlank() }
        val cat = entry.category?.takeIf { it.isNotBlank() }
        return when {
            sub != null && cat != null -> "[$sub:$cat]"
            sub != null -> "[$sub]"
            cat != null -> "[$cat]"
            else -> null
        }
    }

    private fun appendMessageWithInlineLinks(
        message: String,
        style: SegmentStyle,
        out: MutableList<FormattedSegment>
    ) {
        if (message.isEmpty()) return
        var cursor = 0
        for (match in INLINE_SOURCE_REGEX.findAll(message)) {
            val range = match.range
            if (range.first > cursor) {
                out.add(FormattedSegment(message.substring(cursor, range.first), style))
            }
            val fileName = match.groupValues[1]
            val line = match.groupValues[2].toIntOrNull()
            val text = match.value
            out.add(
                FormattedSegment(
                    text = text,
                    style = SegmentStyle.SOURCE_LINK,
                    sourceLink = AppleLogSource(fileName, line, null, text)
                )
            )
            cursor = range.last + 1
        }
        if (cursor < message.length) {
            out.add(FormattedSegment(message.substring(cursor), style))
        }
    }

    private fun levelStyle(level: AppleLogLevel): SegmentStyle = when (level) {
        AppleLogLevel.DEBUG -> SegmentStyle.LEVEL_DEBUG
        AppleLogLevel.INFO -> SegmentStyle.LEVEL_INFO
        AppleLogLevel.DEFAULT -> SegmentStyle.LEVEL_DEFAULT
        AppleLogLevel.WARNING -> SegmentStyle.LEVEL_WARNING
        AppleLogLevel.ERROR -> SegmentStyle.LEVEL_ERROR
        AppleLogLevel.FAULT -> SegmentStyle.LEVEL_FAULT
        AppleLogLevel.SYSTEM -> SegmentStyle.MESSAGE_SYSTEM
    }

    private fun messageStyle(level: AppleLogLevel): SegmentStyle = when (level) {
        AppleLogLevel.DEBUG -> SegmentStyle.MESSAGE_DEBUG
        AppleLogLevel.WARNING -> SegmentStyle.MESSAGE_WARNING
        AppleLogLevel.ERROR, AppleLogLevel.FAULT -> SegmentStyle.MESSAGE_ERROR
        AppleLogLevel.SYSTEM -> SegmentStyle.MESSAGE_SYSTEM
        else -> SegmentStyle.MESSAGE_NORMAL
    }
}
