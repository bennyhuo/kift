package com.bennyhuo.kift.run

import com.intellij.execution.testframework.sm.ServiceMessageBuilder
import kotlin.math.roundToLong

/**
 * Pure line-by-line parser translating `xcodebuild test` output (both classic `XCTest` and
 * Swift Testing) into IntelliJ TeamCity service messages consumed by `SMTRunnerConsoleView`.
 */
class XcodeTestOutputParser(
    private val emitMessage: (String) -> Unit
) {
    private val openSuites = ArrayDeque<String>()
    private var activeTestSuite: String? = null
    private var activeTestName: String? = null
    private val failureMessages = ArrayList<String>()
    private val failureDetails = StringBuilder()

    var passedCount: Int = 0
        private set
    var failedCount: Int = 0
        private set
    var skippedCount: Int = 0
        private set

    fun acceptLine(rawLine: String) {
        val line = rawLine.trimEnd('\r', '\n')
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return

        // 1. Classic XCTest Suite start/finish.
        XCTEST_SUITE_STARTED.matchEntire(trimmed)?.let { m ->
            val suiteName = m.groupValues[1]
            if (!isOuterWrapperSuite(suiteName)) {
                openSuites.addLast(suiteName)
                emit(
                    ServiceMessageBuilder.testSuiteStarted(suiteName)
                        .addAttribute("locationHint", "kift-xctest://$suiteName")
                )
            }
            return
        }

        XCTEST_SUITE_FINISHED.matchEntire(trimmed)?.let { m ->
            val suiteName = m.groupValues[1]
            if (!isOuterWrapperSuite(suiteName) && openSuites.isNotEmpty()) {
                closeSuiteUpTo(suiteName)
            }
            return
        }

        // 2. Classic XCTest Test Case start / pass / fail / skip.
        XCTEST_CASE_STARTED.matchEntire(trimmed)?.let { m ->
            val (suiteName, testName) = splitXctestCase(m.groupValues[1], m.groupValues[2])
            ensureSuiteOpen(suiteName)
            startTest(suiteName, testName)
            return
        }

        XCTEST_CASE_RESULT.matchEntire(trimmed)?.let { m ->
            val (suiteName, testName) = splitXctestCase(m.groupValues[1], m.groupValues[2])
            val status = m.groupValues[3].lowercase()
            val seconds = m.groupValues[4].toDoubleOrNull() ?: 0.0
            val durationMs = (seconds * 1000.0).roundToLong().coerceAtLeast(0L)
            finishTest(suiteName, testName, status, durationMs)
            return
        }

        // 3. XCTest failure assertion line: `/path/File.swift:42: error: -[Suite testMethod] : message`.
        XCTEST_FAILURE_LINE.matchEntire(trimmed)?.let { m ->
            val filePath = m.groupValues[1]
            val lineNum = m.groupValues[2]
            val message = m.groupValues[4].trim()
            failureMessages.add(message)
            if (failureDetails.isNotEmpty()) failureDetails.append('\n')
            failureDetails.append("$filePath:$lineNum: $message")
            return
        }

        // 4. Swift Testing output (`◇ Test ... started.`, `✔ Test ... passed ...`, `✘ Test ... failed ...`).
        SWIFT_TESTING_STARTED.matchEntire(trimmed)?.let { m ->
            val name = m.groupValues[1]
            val suite = openSuites.lastOrNull() ?: "SwiftTests"
            ensureSuiteOpen(suite)
            startTest(suite, name)
            return
        }

        SWIFT_TESTING_RESULT.matchEntire(trimmed)?.let { m ->
            val symbol = m.groupValues[1]
            val name = m.groupValues[2]
            val seconds = m.groupValues[4].toDoubleOrNull() ?: 0.0
            val durationMs = (seconds * 1000.0).roundToLong().coerceAtLeast(0L)
            val suite = activeTestSuite ?: openSuites.lastOrNull() ?: "SwiftTests"
            val status = when (symbol) {
                "✔" -> "passed"
                "✘" -> "failed"
                else -> "skipped"
            }
            finishTest(suite, name, status, durationMs)
            return
        }

        SWIFT_TESTING_ISSUE.matchEntire(trimmed)?.let { m ->
            val message = m.groupValues[1].trim()
            if (activeTestName != null) {
                failureMessages.add(message)
                if (failureDetails.isNotEmpty()) failureDetails.append('\n')
                failureDetails.append(trimmed)
            }
            return
        }

        // 5. Capture stdout/stderr belonging to the currently active test.
        if (activeTestName != null) {
            emit(
                ServiceMessageBuilder.testStdOut(activeTestName!!)
                    .addAttribute("out", "$line\n")
            )
        }
    }

    fun finish() {
        val danglingTest = activeTestName
        val danglingSuite = activeTestSuite
        if (danglingTest != null && danglingSuite != null) {
            finishTest(danglingSuite, danglingTest, "failed", 0L)
        }
        while (openSuites.isNotEmpty()) {
            val suite = openSuites.removeLast()
            emit(ServiceMessageBuilder.testSuiteFinished(suite))
        }
    }

    private fun startTest(suiteName: String, testName: String) {
        activeTestSuite = suiteName
        activeTestName = testName
        failureMessages.clear()
        failureDetails.setLength(0)
        emit(
            ServiceMessageBuilder.testStarted(testName)
                .addAttribute("locationHint", "kift-xctest://$suiteName/$testName")
        )
    }

    private fun finishTest(suiteName: String, testName: String, status: String, durationMs: Long) {
        if (activeTestName != testName) {
            ensureSuiteOpen(suiteName)
            startTest(suiteName, testName)
        }
        when (status) {
            "passed" -> passedCount++
            "skipped" -> {
                skippedCount++
                emit(
                    ServiceMessageBuilder.testIgnored(testName)
                        .addAttribute("message", failureMessages.firstOrNull() ?: "Skipped")
                )
            }
            else -> {
                failedCount++
                val msg = failureMessages.firstOrNull() ?: "Test failed"
                val builder = ServiceMessageBuilder.testFailed(testName)
                    .addAttribute("message", msg)
                if (failureDetails.isNotEmpty()) {
                    builder.addAttribute("details", failureDetails.toString())
                }
                emit(builder)
            }
        }
        emit(
            ServiceMessageBuilder.testFinished(testName)
                .addAttribute("duration", durationMs.toString())
        )
        activeTestName = null
        activeTestSuite = null
        failureMessages.clear()
        failureDetails.setLength(0)
    }

    private fun ensureSuiteOpen(suiteName: String) {
        if (openSuites.lastOrNull() == suiteName) return
        if (suiteName in openSuites) return
        openSuites.addLast(suiteName)
        emit(
            ServiceMessageBuilder.testSuiteStarted(suiteName)
                .addAttribute("locationHint", "kift-xctest://$suiteName")
        )
    }

    private fun closeSuiteUpTo(suiteName: String) {
        if (suiteName !in openSuites) return
        while (openSuites.isNotEmpty()) {
            val popped = openSuites.removeLast()
            emit(ServiceMessageBuilder.testSuiteFinished(popped))
            if (popped == suiteName) break
        }
    }

    private fun splitXctestCase(rawClass: String, rawMethod: String): Pair<String, String> {
        val suite = rawClass.substringAfterLast('.').ifBlank { rawClass }
        return suite to rawMethod
    }

    private fun isOuterWrapperSuite(suiteName: String): Boolean =
        suiteName.equals("All tests", ignoreCase = true) ||
            suiteName.equals("Selected tests", ignoreCase = true) ||
            suiteName.endsWith(".xctest", ignoreCase = true)

    private fun emit(builder: ServiceMessageBuilder) {
        emitMessage("${builder}\n")
    }

    companion object {
        private val XCTEST_SUITE_STARTED = Regex("^Test Suite '([^']+)' started at .+$")
        private val XCTEST_SUITE_FINISHED = Regex("^Test Suite '([^']+)' (?:passed|failed) at .+$")
        private val XCTEST_CASE_STARTED = Regex("^Test Case '-\\[([^\\s\\]]+)\\s+([^\\]]+)]' started\\.$")
        private val XCTEST_CASE_RESULT = Regex(
            "^Test Case '-\\[([^\\s\\]]+)\\s+([^\\]]+)]' (passed|failed|skipped) \\(([0-9.]+) seconds\\)\\.$"
        )
        private val XCTEST_FAILURE_LINE = Regex(
            "^(.+):(\\d+): error: (-\\[[^\\]]+]|\\S+)\\s*:\\s*(.+)$"
        )
        private val SWIFT_TESTING_STARTED = Regex("^◇ Test \"([^\"]+)\" started\\.$")
        private val SWIFT_TESTING_RESULT = Regex(
            "^([✔✘◇]) Test \"([^\"]+)\" (passed|failed|skipped) after ([0-9.]+) seconds\\.$"
        )
        private val SWIFT_TESTING_ISSUE = Regex("^✘ Test \"[^\"]+\" recorded an issue(?: at [^:]+)?:\\s*(.+)$")
    }
}
