package com.bennyhuo.kift.debug

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exception raised when a DAP server returns `success: false` for a request.
 */
class DapException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Lightweight, thread-safe Debug Adapter Protocol (DAP) JSON-RPC client operating over raw byte
 * streams (for example, `lldb-dap` stdio).
 *
 * Content-Length framing is computed strictly in UTF-8 bytes and read with byte-level header
 * parsing so multibyte characters never desynchronize the stream. Incoming events are dispatched
 * on a dedicated single-threaded executor so handlers can safely issue follow-up requests without
 * deadlocking the reader thread.
 */
class DapClient(
    private val input: InputStream,
    private val output: OutputStream,
    private val onEvent: (event: String, body: JsonObject) -> Unit = { _, _ -> },
    private val onClosed: (Throwable?) -> Unit = {}
) : Closeable {
    private val gson = Gson()
    private val bufferedInput = BufferedInputStream(input)
    private val seqCounter = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
    private val writeLock = Any()
    private val closed = AtomicBoolean(false)

    private val eventExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kift-dap-events").apply { isDaemon = true }
    }

    private val readerThread = Thread(::readLoop, "kift-dap-reader").apply {
        isDaemon = true
        start()
    }

    val isClosed: Boolean
        get() = closed.get()

    /**
     * Sends a DAP request and returns a future resolving to the response `body` object.
     */
    fun sendRequest(command: String, arguments: Map<String, Any?> = emptyMap()): CompletableFuture<JsonObject> {
        val future = CompletableFuture<JsonObject>()
        if (closed.get()) {
            future.completeExceptionally(IOException("DAP client is closed (command: $command)."))
            return future
        }

        val seq = seqCounter.getAndIncrement()
        val envelope = LinkedHashMap<String, Any?>(4)
        envelope["seq"] = seq
        envelope["type"] = "request"
        envelope["command"] = command
        if (arguments.isNotEmpty()) {
            envelope["arguments"] = arguments
        }

        pending[seq] = future
        try {
            writeFrame(gson.toJson(envelope))
        } catch (t: Throwable) {
            pending.remove(seq)
            future.completeExceptionally(t)
            closeWithCause(t)
        }
        return future
    }

    /**
     * Writes a single DAP framed message using UTF-8 byte length for `Content-Length`.
     */
    private fun writeFrame(json: String) {
        val bodyBytes = json.toByteArray(StandardCharsets.UTF_8)
        val headerBytes = "Content-Length: ${bodyBytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        synchronized(writeLock) {
            if (closed.get()) {
                throw IOException("DAP client is closed.")
            }
            output.write(headerBytes)
            output.write(bodyBytes)
            output.flush()
        }
    }

    private fun readLoop() {
        var failure: Throwable? = null
        try {
            while (!closed.get()) {
                val payload = readFrame(bufferedInput) ?: break
                handleMessage(payload)
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                failure = t
            }
        } finally {
            closeWithCause(failure)
        }
    }

    private fun handleMessage(json: String) {
        val root = try {
            JsonParser.parseString(json).takeIf { it.isJsonObject }?.asJsonObject ?: return
        } catch (_: Exception) {
            return
        }

        when (root.get("type")?.asString) {
            "response" -> handleResponse(root)
            "event" -> handleEvent(root)
        }
    }

    private fun handleResponse(root: JsonObject) {
        val requestSeq = root.get("request_seq")?.asInt ?: return
        val future = pending.remove(requestSeq) ?: return
        val success = root.get("success")?.asBoolean ?: false
        if (success) {
            val body = root.get("body")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            future.complete(body)
        } else {
            val message = extractErrorMessage(root)
            future.completeExceptionally(DapException(message))
        }
    }

    private fun handleEvent(root: JsonObject) {
        val eventName = root.get("event")?.asString ?: return
        val body = root.get("body")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        if (closed.get()) return
        try {
            eventExecutor.execute {
                try {
                    onEvent(eventName, body)
                } catch (_: Throwable) {
                    // Isolate listener failures so subsequent DAP events keep flowing.
                }
            }
        } catch (_: Throwable) {
            // Event executor may already be shutting down.
        }
    }

    override fun close() {
        closeWithCause(null)
    }

    private fun closeWithCause(cause: Throwable?) {
        if (!closed.compareAndSet(false, true)) return

        val pendingError = cause ?: CancellationException("DAP client closed.")
        val keys = pending.keys().toList()
        for (key in keys) {
            pending.remove(key)?.completeExceptionally(pendingError)
        }

        try {
            input.close()
        } catch (_: IOException) {
        }
        try {
            output.close()
        } catch (_: IOException) {
        }
        eventExecutor.shutdownNow()
        try {
            onClosed(cause)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private fun extractErrorMessage(response: JsonObject): String {
            response.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() && it != "cancelled" }
                ?.let { return it }

            val errorObj = response.get("body")
                ?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("error")
                ?.takeIf { it.isJsonObject }?.asJsonObject
            if (errorObj != null) {
                val format = errorObj.get("format")?.takeIf { it.isJsonPrimitive }?.asString
                if (!format.isNullOrBlank()) return format
            }
            val command = response.get("command")?.asString.orEmpty()
            return if (command.isNotEmpty()) "DAP request '$command' failed." else "DAP request failed."
        }

        /**
         * Reads one DAP message frame from [stream], returning `null` on clean EOF before headers.
         */
        internal fun readFrame(stream: InputStream): String? {
            var contentLength = -1
            var sawAnyHeaderLine = false

            while (true) {
                val line = readAsciiHeaderLine(stream) ?: run {
                    if (!sawAnyHeaderLine) return null
                    throw EOFException("Unexpected EOF while reading DAP headers.")
                }
                if (line.isEmpty()) break
                sawAnyHeaderLine = true
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim()
                if (name.equals("Content-Length", ignoreCase = true)) {
                    contentLength = line.substring(colon + 1).trim().toIntOrNull()
                        ?: throw IOException("Invalid Content-Length header: $line")
                }
            }

            if (contentLength < 0) {
                throw IOException("Missing Content-Length header in DAP message.")
            }
            if (contentLength == 0) return ""

            val body = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = stream.read(body, offset, contentLength - offset)
                if (read < 0) {
                    throw EOFException("Unexpected EOF while reading DAP body (expected $contentLength bytes, got $offset).")
                }
                offset += read
            }
            return String(body, StandardCharsets.UTF_8)
        }

        private fun readAsciiHeaderLine(stream: InputStream): String? {
            val sb = StringBuilder()
            var sawByte = false
            while (true) {
                val b = stream.read()
                if (b < 0) {
                    return if (!sawByte) null else sb.toString()
                }
                sawByte = true
                if (b == '\n'.code) {
                    // Strip trailing CR from CRLF header terminator.
                    if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                        sb.setLength(sb.length - 1)
                    }
                    return sb.toString()
                }
                sb.append(b.toChar())
            }
        }
    }
}
