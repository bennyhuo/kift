package com.bennyhuo.kift.console

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Streams Apple Unified Logging (`os.Logger` / `os_log`) structured NDJSON records from a running
 * iOS Simulator via `xcrun simctl spawn <udid> log stream --style ndjson`.
 */
class AppleUnifiedLogStreamer(
    private val simulatorUdid: String,
    initialPid: Int? = null,
    private val processName: String? = null,
    private val onEntry: (AppleLogEntry) -> Unit
) {
    private val expectedPid = AtomicInteger(initialPid ?: 0)
    private val stopped = AtomicBoolean(false)
    private val processRef = AtomicReference<Process?>()

    fun updateExpectedPid(pid: Int) {
        if (pid > 0) {
            expectedPid.set(pid)
        }
    }

    fun start() {
        val pid = expectedPid.get().takeIf { it > 0 }
        val command = buildLogStreamArgs(simulatorUdid, pid, processName) ?: return
        val proc = try {
            ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (_: Throwable) {
            return
        }
        if (stopped.get()) {
            destroyProcess(proc)
            return
        }
        processRef.set(proc)

        Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (!stopped.get()) {
                        val line = reader.readLine() ?: break
                        val entry = AppleLogParser.parseUnifiedLogJson(line) ?: continue
                        val targetPid = expectedPid.get()
                        if (targetPid > 0 && entry.pid != null && entry.pid != targetPid) {
                            continue
                        }
                        onEntry(entry)
                    }
                }
            } catch (_: Throwable) {
                // Stream terminates normally when `stop()` destroys the subprocess.
            } finally {
                destroyProcess(proc)
            }
        }, "kift-oslog-${simulatorUdid.take(8)}").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        processRef.getAndSet(null)?.let(::destroyProcess)
    }

    private fun destroyProcess(proc: Process) {
        try {
            proc.destroy()
            if (!proc.waitFor(500L, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
            }
        } catch (_: Throwable) {
            try {
                proc.destroyForcibly()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        internal fun buildLogStreamArgs(
            simulatorUdid: String,
            pid: Int?,
            processName: String?
        ): List<String>? {
            if (simulatorUdid.isBlank()) return null
            val predicate = when {
                pid != null && pid > 0 -> "processID == $pid"
                !processName.isNullOrBlank() -> "process == \"${escapePredicateString(processName)}\""
                else -> return null
            }
            return listOf(
                "/usr/bin/xcrun",
                "simctl",
                "spawn",
                simulatorUdid,
                "log",
                "stream",
                "--style",
                "ndjson",
                "--level",
                "info",
                "--type",
                "log",
                "--predicate",
                predicate
            )
        }

        private fun escapePredicateString(raw: String): String =
            raw.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}
