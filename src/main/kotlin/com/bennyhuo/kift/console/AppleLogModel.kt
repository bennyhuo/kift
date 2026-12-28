package com.bennyhuo.kift.console

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import java.util.Locale

enum class AppleLogLevel(val label: String, val badge: String, val severity: Int) {
    DEBUG("Debug", "D", 0),
    INFO("Info", "I", 1),
    DEFAULT("Default", " ", 2),
    WARNING("Warning", "W", 3),
    ERROR("Error", "E", 4),
    FAULT("Fault", "F", 5),
    SYSTEM("System", "•", 6);

    companion object {
        fun fromTag(raw: String?): AppleLogLevel? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "D", "DEBUG", "VERBOSE", "V" -> DEBUG
            "I", "INFO" -> INFO
            "DEFAULT", "NOTICE" -> DEFAULT
            "W", "WARN", "WARNING" -> WARNING
            "E", "ERR", "ERROR" -> ERROR
            "F", "FAULT", "FATAL", "CRITICAL" -> FAULT
            else -> null
        }
    }
}

enum class AppleLogOrigin {
    STDOUT,
    STDERR,
    NSLOG,
    OSLOG,
    SYSTEM
}

enum class AppleTimestampMode(val label: String) {
    HIDDEN("Hidden"),
    TIME_ONLY("Time (HH:mm:ss.SSS)"),
    FULL("Full (YYYY-MM-DD HH:mm:ss.SSS)");

    companion object {
        fun fromStored(raw: String?): AppleTimestampMode =
            entries.firstOrNull { it.name == raw } ?: TIME_ONLY
    }
}

data class AppleLogSource(
    val fileName: String,
    val line: Int?,
    val symbol: String?,
    val rawTag: String
)

data class AppleLogEntry(
    val sequence: Long,
    val arrivalMs: Long,
    val origin: AppleLogOrigin,
    val timestampFull: String?,
    val timestampShort: String?,
    val processName: String?,
    val pid: Int?,
    val tid: String?,
    val level: AppleLogLevel,
    val subsystem: String?,
    val category: String?,
    val library: String?,
    val source: AppleLogSource?,
    val message: String,
    val rawLine: String,
    val dedupKey: String = message.trim(),
    val isAppleSystemLog: Boolean = false
)

/**
 * Persistent Xcode-style console metadata visibility preferences.
 */
data class AppleConsoleSettings(
    val timestampMode: AppleTimestampMode = AppleTimestampMode.TIME_ONLY,
    val showProcess: Boolean = false,
    val showPidTid: Boolean = false,
    val showLevel: Boolean = true,
    val showSubsystemCategory: Boolean = true,
    val showLibrary: Boolean = false,
    val showSource: Boolean = true,
    val showSourceSymbol: Boolean = false,
    val hideAppleSystemLogs: Boolean = true
) {
    fun save() {
        if (ApplicationManager.getApplication() == null) return
        val props = PropertiesComponent.getInstance()
        props.setValue(KEY_TIMESTAMP_MODE, timestampMode.name)
        props.setValue(KEY_SHOW_PROCESS, showProcess, false)
        props.setValue(KEY_SHOW_PID_TID, showPidTid, false)
        props.setValue(KEY_SHOW_LEVEL, showLevel, true)
        props.setValue(KEY_SHOW_SUBSYSTEM_CATEGORY, showSubsystemCategory, true)
        props.setValue(KEY_SHOW_LIBRARY, showLibrary, false)
        props.setValue(KEY_SHOW_SOURCE, showSource, true)
        props.setValue(KEY_SHOW_SOURCE_SYMBOL, showSourceSymbol, false)
        props.setValue(KEY_HIDE_APPLE_SYSTEM, hideAppleSystemLogs, true)
    }

    companion object {
        private const val KEY_TIMESTAMP_MODE = "kift.console.timestampMode"
        private const val KEY_SHOW_PROCESS = "kift.console.showProcess"
        private const val KEY_SHOW_PID_TID = "kift.console.showPidTid"
        private const val KEY_SHOW_LEVEL = "kift.console.showLevel"
        private const val KEY_SHOW_SUBSYSTEM_CATEGORY = "kift.console.showSubsystemCategory"
        private const val KEY_SHOW_LIBRARY = "kift.console.showLibrary"
        private const val KEY_SHOW_SOURCE = "kift.console.showSource"
        private const val KEY_SHOW_SOURCE_SYMBOL = "kift.console.showSourceSymbol"
        private const val KEY_HIDE_APPLE_SYSTEM = "kift.console.hideAppleSystemLogs"

        fun load(): AppleConsoleSettings {
            if (ApplicationManager.getApplication() == null) return AppleConsoleSettings()
            val props = PropertiesComponent.getInstance()
            return AppleConsoleSettings(
                timestampMode = AppleTimestampMode.fromStored(props.getValue(KEY_TIMESTAMP_MODE)),
                showProcess = props.getBoolean(KEY_SHOW_PROCESS, false),
                showPidTid = props.getBoolean(KEY_SHOW_PID_TID, false),
                showLevel = props.getBoolean(KEY_SHOW_LEVEL, true),
                showSubsystemCategory = props.getBoolean(KEY_SHOW_SUBSYSTEM_CATEGORY, true),
                showLibrary = props.getBoolean(KEY_SHOW_LIBRARY, false),
                showSource = props.getBoolean(KEY_SHOW_SOURCE, true),
                showSourceSymbol = props.getBoolean(KEY_SHOW_SOURCE_SYMBOL, false),
                hideAppleSystemLogs = props.getBoolean(KEY_HIDE_APPLE_SYSTEM, true)
            )
        }
    }
}

/**
 * Live filter supporting minimum level, free-text inclusion, `-exclusion`, quoted phrases,
 * and structured field prefixes (`subsystem:`, `category:`, `library:`, `source:`, `process:`, `level:`).
 */
data class AppleLogFilter(
    val minLevel: AppleLogLevel? = null,
    val query: String = ""
) {
    private data class Term(
        val field: String?,
        val valueLower: String,
        val negated: Boolean
    )

    private val parsedTerms: List<Term> = parseQuery(query)

    fun matches(entry: AppleLogEntry, settings: AppleConsoleSettings): Boolean {
        if (settings.hideAppleSystemLogs && entry.isAppleSystemLog) {
            return false
        }
        if (minLevel != null && entry.origin != AppleLogOrigin.SYSTEM && entry.level.severity < minLevel.severity) {
            return false
        }
        if (parsedTerms.isEmpty()) return true

        for (term in parsedTerms) {
            val matched = matchesTerm(entry, term)
            if (term.negated && matched) return false
            if (!term.negated && !matched) return false
        }
        return true
    }

    private fun matchesTerm(entry: AppleLogEntry, term: Term): Boolean {
        val needle = term.valueLower
        return when (term.field) {
            "subsystem", "sub" -> entry.subsystem?.lowercase(Locale.ROOT)?.contains(needle) == true
            "category", "cat" -> entry.category?.lowercase(Locale.ROOT)?.contains(needle) == true
            "library", "lib", "sender" -> entry.library?.lowercase(Locale.ROOT)?.contains(needle) == true
            "source", "file" -> {
                val src = entry.source
                src != null && (
                    src.fileName.lowercase(Locale.ROOT).contains(needle) ||
                        src.symbol?.lowercase(Locale.ROOT)?.contains(needle) == true
                    )
            }
            "process", "proc" -> entry.processName?.lowercase(Locale.ROOT)?.contains(needle) == true
            "level", "type" -> {
                val parsed = AppleLogLevel.fromTag(needle)
                if (parsed != null) {
                    entry.level == parsed
                } else {
                    entry.level.label.lowercase(Locale.ROOT).contains(needle)
                }
            }
            else -> matchesAnyField(entry, needle)
        }
    }

    private fun matchesAnyField(entry: AppleLogEntry, needle: String): Boolean {
        if (entry.message.lowercase(Locale.ROOT).contains(needle)) return true
        if (entry.subsystem?.lowercase(Locale.ROOT)?.contains(needle) == true) return true
        if (entry.category?.lowercase(Locale.ROOT)?.contains(needle) == true) return true
        if (entry.library?.lowercase(Locale.ROOT)?.contains(needle) == true) return true
        if (entry.processName?.lowercase(Locale.ROOT)?.contains(needle) == true) return true
        val src = entry.source
        if (src != null) {
            if (src.fileName.lowercase(Locale.ROOT).contains(needle)) return true
            if (src.symbol?.lowercase(Locale.ROOT)?.contains(needle) == true) return true
        }
        return false
    }

    companion object {
        private val KNOWN_FIELDS = setOf(
            "subsystem", "sub", "category", "cat", "library", "lib", "sender",
            "source", "file", "process", "proc", "level", "type"
        )

        private fun parseQuery(raw: String): List<Term> {
            if (raw.isBlank()) return emptyList()
            val tokens = tokenize(raw)
            val terms = ArrayList<Term>(tokens.size)
            for (token in tokens) {
                var text = token
                var negated = false
                if (text.startsWith("-") && text.length > 1) {
                    negated = true
                    text = text.substring(1)
                }
                if (text.length >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
                    text = text.substring(1, text.length - 1)
                    if (text.isNotEmpty()) {
                        terms.add(Term(null, text.lowercase(Locale.ROOT), negated))
                    }
                    continue
                }
                val colon = text.indexOf(':')
                if (colon > 0 && colon < text.lastIndex) {
                    val candidateField = text.substring(0, colon).lowercase(Locale.ROOT)
                    if (candidateField in KNOWN_FIELDS) {
                        val value = text.substring(colon + 1).trim('"')
                        if (value.isNotEmpty()) {
                            terms.add(Term(candidateField, value.lowercase(Locale.ROOT), negated))
                            continue
                        }
                    }
                }
                if (text.isNotEmpty()) {
                    terms.add(Term(null, text.lowercase(Locale.ROOT), negated))
                }
            }
            return terms
        }

        private fun tokenize(raw: String): List<String> {
            val result = ArrayList<String>()
            val current = StringBuilder()
            var inQuotes = false
            for (ch in raw) {
                when {
                    ch == '"' -> {
                        inQuotes = !inQuotes
                        current.append(ch)
                    }
                    ch.isWhitespace() && !inQuotes -> {
                        if (current.isNotEmpty()) {
                            result.add(current.toString())
                            current.clear()
                        }
                    }
                    else -> current.append(ch)
                }
            }
            if (current.isNotEmpty()) {
                result.add(current.toString())
            }
            return result
        }
    }
}
