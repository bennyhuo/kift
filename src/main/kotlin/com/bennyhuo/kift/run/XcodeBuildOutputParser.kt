package com.bennyhuo.kift.run

import java.nio.file.Path

/**
 * Parses `xcodebuild` and nested Gradle/Kotlin compiler output into structured build tree nodes,
 * clickable file diagnostics (errors/warnings), and per-node output logs.
 */
class XcodeBuildOutputParser(
    private val sink: EventSink,
    private val rootId: String = DEFAULT_ROOT_ID
) {
    enum class DiagnosticKind {
        ERROR,
        WARNING,
        INFO
    }

    interface EventSink {
        fun onStartNode(nodeId: String, parentId: String, title: String)
        fun onFinishNode(nodeId: String, title: String, success: Boolean)
        fun onFileMessage(
            parentId: String,
            kind: DiagnosticKind,
            group: String,
            message: String,
            detail: String,
            file: Path,
            lineZeroBased: Int,
            columnZeroBased: Int
        )

        fun onMessage(
            parentId: String,
            kind: DiagnosticKind,
            group: String,
            message: String,
            detail: String
        )

        fun onOutput(parentId: String, text: String, isStderr: Boolean)
    }

    private data class TargetState(
        val id: String,
        val title: String,
        var hasErrors: Boolean = false
    )

    private data class ScriptState(
        val id: String,
        val targetId: String,
        val title: String,
        var hasErrors: Boolean = false,
        val gradleTasks: MutableList<String> = mutableListOf()
    )

    private data class DiagnosticKey(
        val kind: DiagnosticKind,
        val file: String,
        val line: Int,
        val column: Int,
        val message: String
    )

    var errorCount: Int = 0
        private set

    var warningCount: Int = 0
        private set

    val hasFailures: Boolean
        get() = errorCount > 0 || scriptFailureSeen

    private var prepareStarted = false
    private var prepareFinished = false
    private var activeTarget: TargetState? = null
    private var activeScript: ScriptState? = null
    private var currentParentId: String = rootId
    private var scriptSequence = 0
    private var scriptFailureSeen = false
    private var finished = false

    private val targetStates = linkedMapOf<String, TargetState>()
    private val seenDiagnostics = hashSetOf<DiagnosticKey>()

    fun acceptLine(rawLine: String, isStderr: Boolean = false) {
        if (finished) return
        val trimmed = rawLine.trim()
        updateHierarchy(trimmed)

        val parentId = currentParentId
        sink.onOutput(parentId, "$rawLine\n", isStderr)
        extractDiagnostics(rawLine, trimmed, parentId)
    }

    fun finish(succeeded: Boolean) {
        if (finished) return
        finished = true

        closeActiveScript(succeeded && !scriptFailureSeen)
        if (prepareStarted && !prepareFinished) {
            prepareFinished = true
            sink.onFinishNode(PREPARE_NODE_ID, PREPARE_TITLE, succeeded)
        }

        val noTargetRecordedError = targetStates.values.none { it.hasErrors }
        val lastTargetId = activeTarget?.id ?: targetStates.values.lastOrNull()?.id
        for (target in targetStates.values) {
            val targetFailed = target.hasErrors || (!succeeded && noTargetRecordedError && target.id == lastTargetId)
            sink.onFinishNode(target.id, target.title, !targetFailed)
        }
        activeTarget = null
        currentParentId = rootId
    }

    private fun updateHierarchy(trimmed: String) {
        if (trimmed.isEmpty()) return

        if (!prepareFinished && activeTarget == null && trimmed in PREPARE_MARKERS) {
            ensurePrepareStarted()
            currentParentId = PREPARE_NODE_ID
            return
        }

        val targetMatch = TARGET_SUFFIX_REGEX.find(trimmed)
        if (targetMatch != null) {
            val targetName = targetMatch.groupValues[1]
            val projectName = targetMatch.groupValues[2]
            val targetId = "target:$projectName:$targetName"
            val targetTitle = "Target '$targetName' ($projectName)"

            if (prepareStarted && !prepareFinished) {
                prepareFinished = true
                sink.onFinishNode(PREPARE_NODE_ID, PREPARE_TITLE, true)
            }

            val target = targetStates.getOrPut(targetId) {
                sink.onStartNode(targetId, rootId, targetTitle)
                TargetState(targetId, targetTitle)
            }
            if (activeTarget?.id != target.id) {
                closeActiveScript(true)
                activeTarget = target
            }

            if (trimmed.startsWith("PhaseScriptExecution ")) {
                closeActiveScript(true)
                val scriptName = parseScriptPhaseName(trimmed)
                val scriptId = "script:$targetId:${++scriptSequence}"
                val scriptTitle = "Script: $scriptName"
                sink.onStartNode(scriptId, target.id, scriptTitle)
                val script = ScriptState(scriptId, target.id, scriptTitle)
                activeScript = script
                currentParentId = scriptId
            } else {
                if (activeScript != null && isTopLevelTargetCommand(trimmed)) {
                    closeActiveScript(true)
                }
                currentParentId = activeScript?.id ?: target.id
            }
            return
        }

        if (trimmed.startsWith("** BUILD SUCCEEDED **") ||
            trimmed.startsWith("** ARCHIVE SUCCEEDED **") ||
            trimmed.startsWith("** BUILD FAILED **") ||
            trimmed.startsWith("** ARCHIVE FAILED **")
        ) {
            closeActiveScript(!trimmed.contains("FAILED"))
            currentParentId = rootId
        }
    }

    private fun ensurePrepareStarted() {
        if (!prepareStarted) {
            prepareStarted = true
            sink.onStartNode(PREPARE_NODE_ID, rootId, PREPARE_TITLE)
        }
    }

    private fun closeActiveScript(defaultSuccess: Boolean) {
        val script = activeScript ?: return
        val ok = defaultSuccess && !script.hasErrors
        if (ok && script.gradleTasks.isNotEmpty()) {
            // Emit one summary INFO node so clean Gradle/KMP phases stay visible in the Build tree.
            val summaryTasks = script.gradleTasks.takeLast(3).joinToString(", ")
            val suffix = if (script.gradleTasks.size > 3) ", ..." else ""
            emitMessage(
                parentId = script.id,
                kind = DiagnosticKind.INFO,
                group = "Gradle",
                message = "Gradle executed ${script.gradleTasks.size} task(s): $summaryTasks$suffix",
                detail = script.gradleTasks.joinToString("\n")
            )
        }
        sink.onFinishNode(script.id, script.title, ok)
        activeScript = null
        currentParentId = activeTarget?.id ?: rootId
    }

    private fun extractDiagnostics(rawLine: String, trimmed: String, parentId: String) {
        val gradleMatch = GRADLE_TASK_REGEX.find(trimmed)
        if (gradleMatch != null) {
            val taskName = gradleMatch.groupValues[1]
            val status = gradleMatch.groupValues[2].trim()
            activeScript?.gradleTasks?.let { tasks ->
                if (taskName !in tasks) tasks.add(taskName)
            }
            if (status.equals("FAILED", ignoreCase = true)) {
                markCurrentFailure()
                emitMessage(parentId, DiagnosticKind.ERROR, "Gradle", "Gradle task failed: $taskName", rawLine)
            }
            return
        }

        val clangColMatch = FILE_LINE_COL_REGEX.find(trimmed)
        if (clangColMatch != null) {
            val filePath = clangColMatch.groupValues[1]
            val line0 = ((clangColMatch.groupValues[2].toIntOrNull() ?: 1) - 1).coerceAtLeast(0)
            val col0 = ((clangColMatch.groupValues[3].toIntOrNull() ?: 1) - 1).coerceAtLeast(0)
            val severity = clangColMatch.groupValues[4].lowercase()
            val message = clangColMatch.groupValues[5].trim()
            val kind = when (severity) {
                "error" -> DiagnosticKind.ERROR
                "warning" -> DiagnosticKind.WARNING
                else -> return // Keep compiler `note:` lines in console output without cluttering the tree.
            }
            emitFileMessage(parentId, kind, "Compiler", message, rawLine, filePath, line0, col0)
            return
        }

        val kotlinMatch = KOTLIN_COMPILER_REGEX.find(trimmed)
        if (kotlinMatch != null) {
            val kind = if (kotlinMatch.groupValues[1] == "e") DiagnosticKind.ERROR else DiagnosticKind.WARNING
            val filePath = kotlinMatch.groupValues[2]
            val line0 = ((kotlinMatch.groupValues[3].toIntOrNull() ?: 1) - 1).coerceAtLeast(0)
            val col0 = ((kotlinMatch.groupValues[4].toIntOrNull() ?: 1) - 1).coerceAtLeast(0)
            val message = kotlinMatch.groupValues[5].trim()
            emitFileMessage(parentId, kind, "Kotlin Compiler", message, rawLine, filePath, line0, col0)
            return
        }

        val fileLineMatch = FILE_LINE_REGEX.find(trimmed)
        if (fileLineMatch != null) {
            val filePath = fileLineMatch.groupValues[1]
            val line0 = ((fileLineMatch.groupValues[2].toIntOrNull() ?: 1) - 1).coerceAtLeast(0)
            val kind = if (fileLineMatch.groupValues[3].equals("error", ignoreCase = true)) {
                DiagnosticKind.ERROR
            } else {
                DiagnosticKind.WARNING
            }
            val message = fileLineMatch.groupValues[4].trim()
            emitFileMessage(parentId, kind, "Compiler", message, rawLine, filePath, line0, 0)
            return
        }

        val projMatch = XCODEPROJ_DIAG_REGEX.find(trimmed)
        if (projMatch != null) {
            val projPath = projMatch.groupValues[1]
            val kind = if (projMatch.groupValues[2].equals("error", ignoreCase = true)) {
                DiagnosticKind.ERROR
            } else {
                DiagnosticKind.WARNING
            }
            val message = projMatch.groupValues[3].trim()
            emitFileMessage(parentId, kind, "Xcode Project", message, rawLine, projPath, 0, 0)
            return
        }

        val xcodebuildErr = XCODEBUILD_ERROR_REGEX.find(trimmed)
        if (xcodebuildErr != null) {
            emitMessage(parentId, DiagnosticKind.ERROR, "Xcode Build", xcodebuildErr.groupValues[1].trim(), rawLine)
            return
        }

        val ldMatch = LD_DIAG_REGEX.find(trimmed)
        if (ldMatch != null) {
            val kind = if (ldMatch.groupValues[1].equals("error", ignoreCase = true)) {
                DiagnosticKind.ERROR
            } else {
                DiagnosticKind.WARNING
            }
            emitMessage(parentId, kind, "Linker", ldMatch.groupValues[2].trim(), rawLine)
            return
        }

        val undefMatch = UNDEFINED_SYMBOLS_REGEX.find(trimmed)
        if (undefMatch != null) {
            emitMessage(parentId, DiagnosticKind.ERROR, "Linker", trimmed, rawLine)
        }
    }

    private fun emitFileMessage(
        parentId: String,
        kind: DiagnosticKind,
        group: String,
        message: String,
        detail: String,
        filePath: String,
        line0: Int,
        col0: Int
    ) {
        val key = DiagnosticKey(kind, filePath, line0, col0, message)
        if (!seenDiagnostics.add(key)) return
        recordSeverity(kind)
        sink.onFileMessage(parentId, kind, group, message, detail, Path.of(filePath), line0, col0)
    }

    private fun emitMessage(
        parentId: String,
        kind: DiagnosticKind,
        group: String,
        message: String,
        detail: String
    ) {
        val key = DiagnosticKey(kind, "", -1, -1, message)
        if (!seenDiagnostics.add(key)) return
        recordSeverity(kind)
        sink.onMessage(parentId, kind, group, message, detail)
    }

    private fun recordSeverity(kind: DiagnosticKind) {
        when (kind) {
            DiagnosticKind.ERROR -> {
                errorCount++
                markCurrentFailure()
            }
            DiagnosticKind.WARNING -> warningCount++
            DiagnosticKind.INFO -> Unit
        }
    }

    private fun markCurrentFailure() {
        activeTarget?.hasErrors = true
        activeScript?.let {
            it.hasErrors = true
            scriptFailureSeen = true
        }
    }

    companion object {
        const val DEFAULT_ROOT_ID = "root"
        const val PREPARE_NODE_ID = "phase:prepare"
        private const val PREPARE_TITLE = "Prepare build"

        private val PREPARE_MARKERS = setOf(
            "ComputePackagePrebuildTargetDependencyGraph",
            "Prepare packages",
            "CreateBuildRequest",
            "SendProjectDescription",
            "CreateBuildOperation",
            "ComputeTargetDependencyGraph",
            "GatherProvisioningInputs",
            "CreateBuildDescription"
        )

        private val TARGET_COMMAND_PREFIXES = listOf(
            "CompileSwift ",
            "CompileSwiftSources ",
            "SwiftCompile ",
            "SwiftDriver ",
            "SwiftMergeGeneratedHeaders ",
            "SwiftEmitModule ",
            "CompileC ",
            "CompileObjC ",
            "Ld ",
            "Libtool ",
            "CodeSign ",
            "ProcessInfoPlistFile ",
            "CopySwiftLibs ",
            "CompileAssetCatalog",
            "LinkStoryboards ",
            "CompileStoryboard ",
            "CopyPlistFile ",
            "CpResource ",
            "Touch ",
            "Validate ",
            "MkDir ",
            "Ditto ",
            "CreateBuildDirectory ",
            "WriteAuxiliaryFile ",
            "RegisterExecutionPolicyException "
        )

        private val TARGET_SUFFIX_REGEX = Regex("\\(in target '([^']+)' from project '([^']+)'\\)\\s*$")
        private val GRADLE_TASK_REGEX = Regex("^> Task (:\\S+)(?:\\s+(.*))?$")
        private val FILE_LINE_COL_REGEX = Regex("^(/[^:\\n]+):(\\d+):(\\d+):\\s+(error|warning|note):\\s+(.+)$")
        private val FILE_LINE_REGEX = Regex("^(/[^:\\n]+):(\\d+):\\s+(error|warning):\\s+(.+)$")
        private val KOTLIN_COMPILER_REGEX = Regex("^([ew]):\\s+file://(/[^:\\n]+):(\\d+):(\\d+)\\s+(.+)$")
        private val XCODEPROJ_DIAG_REGEX = Regex("^(/[^:\\n]+\\.xcodeproj):\\s+(error|warning):\\s+(.+)$")
        private val XCODEBUILD_ERROR_REGEX = Regex("^(?:xcodebuild:\\s+)?error:\\s+(.+)$")
        private val LD_DIAG_REGEX = Regex("^ld:\\s+(error|warning):\\s+(.+)$")
        private val UNDEFINED_SYMBOLS_REGEX = Regex("^Undefined symbols for architecture\\s+(.+)$")

        internal fun parseScriptPhaseName(trimmedLine: String): String {
            val rest = trimmedLine.removePrefix("PhaseScriptExecution ").trimStart()
            val sb = StringBuilder()
            var i = 0
            while (i < rest.length) {
                val ch = rest[i]
                if (ch == '\\' && i + 1 < rest.length) {
                    sb.append(rest[i + 1])
                    i += 2
                    continue
                }
                if (ch == ' ') {
                    val after = rest.substring(i + 1).trimStart()
                    if (after.startsWith("/") || after.startsWith("(in target ")) {
                        break
                    }
                }
                sb.append(ch)
                i++
            }
            return sb.toString().trim().ifEmpty { "Run Script" }
        }

        private fun isTopLevelTargetCommand(trimmed: String): Boolean =
            TARGET_COMMAND_PREFIXES.any { trimmed.startsWith(it) }
    }
}
