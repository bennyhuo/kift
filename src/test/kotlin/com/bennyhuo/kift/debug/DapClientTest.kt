package com.bennyhuo.kift.debug

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

class DapClientTest {
    private val gson = Gson()

    private fun writeDapMessage(out: PipedOutputStream, payload: Map<String, Any?>) {
        val body = gson.toJson(payload).toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        synchronized(out) {
            out.write(header)
            out.write(body)
            out.flush()
        }
    }

    private fun newFixture(
        onEvent: (String, JsonObject) -> Unit = { _, _ -> }
    ): Triple<DapClient, PipedInputStream, PipedOutputStream> {
        val clientToServerIn = PipedInputStream(64 * 1024)
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream(64 * 1024)
        val serverToClientOut = PipedOutputStream(serverToClientIn)
        val client = DapClient(
            input = serverToClientIn,
            output = clientToServerOut,
            onEvent = onEvent
        )
        return Triple(client, clientToServerIn, serverToClientOut)
    }

    @Test
    fun framesUtf8MultibyteContentLengthAndCorrelatesOutOfOrderResponses() {
        val (client, serverIn, serverOut) = newFixture()
        try {
            val req1 = client.sendRequest("evaluate", mapOf("expression" to "你好，世界 🚀"))
            val req2 = client.sendRequest("threads")

            val msg1 = DapClient.readFrame(serverIn)!!
            val msg2 = DapClient.readFrame(serverIn)!!
            val obj1 = gson.fromJson(msg1, JsonObject::class.java)
            val obj2 = gson.fromJson(msg2, JsonObject::class.java)

            assertEquals("evaluate", obj1.get("command").asString)
            assertEquals(
                "你好，世界 🚀",
                obj1.getAsJsonObject("arguments").get("expression").asString
            )
            assertEquals("threads", obj2.get("command").asString)

            // Respond out of order (seq 2 before seq 1) with multibyte UTF-8 result.
            writeDapMessage(
                serverOut,
                mapOf(
                    "seq" to 1,
                    "type" to "response",
                    "request_seq" to obj2.get("seq").asInt,
                    "success" to true,
                    "command" to "threads",
                    "body" to mapOf("threads" to listOf(mapOf("id" to 7, "name" to "主线程")))
                )
            )
            writeDapMessage(
                serverOut,
                mapOf(
                    "seq" to 2,
                    "type" to "response",
                    "request_seq" to obj1.get("seq").asInt,
                    "success" to true,
                    "command" to "evaluate",
                    "body" to mapOf("result" to "结果: 中文 ✅")
                )
            )

            val res2 = req2.get(5, TimeUnit.SECONDS)
            val res1 = req1.get(5, TimeUnit.SECONDS)
            assertEquals("主线程", res2.getAsJsonArray("threads")[0].asJsonObject.get("name").asString)
            assertEquals("结果: 中文 ✅", res1.get("result").asString)
        } finally {
            client.close()
        }
    }

    @Test
    fun rejectsFailedResponsesAndExtractsErrorFormat() {
        val (client, serverIn, serverOut) = newFixture()
        try {
            val req = client.sendRequest("attach", mapOf("pid" to 999))
            val sent = gson.fromJson(DapClient.readFrame(serverIn)!!, JsonObject::class.java)

            writeDapMessage(
                serverOut,
                mapOf(
                    "seq" to 1,
                    "type" to "response",
                    "request_seq" to sent.get("seq").asInt,
                    "success" to false,
                    "command" to "attach",
                    "body" to mapOf("error" to mapOf("id" to 3, "format" to "attach failed for pid 999"))
                )
            )

            try {
                req.get(5, TimeUnit.SECONDS)
                fail("Expected ExecutionException wrapping DapException")
            } catch (e: ExecutionException) {
                assertTrue(e.cause is DapException)
                assertEquals("attach failed for pid 999", e.cause?.message)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun dispatchesEventsOffReaderThreadSoFollowUpRequestsDoNotDeadlock() {
        val received = CopyOnWriteArrayList<String>()
        val doneLatch = CountDownLatch(1)
        lateinit var clientRef: DapClient

        val (client, serverIn, serverOut) = newFixture { event, body ->
            received.add(event)
            if (event == "stopped") {
                val tid = body.get("threadId").asInt
                assertEquals(42, tid)
                val threadsBody = clientRef.sendRequest("threads").get(5, TimeUnit.SECONDS)
                assertEquals(1, threadsBody.getAsJsonArray("threads").size())
                doneLatch.countDown()
            }
        }
        clientRef = client

        try {
            // Fake server thread replying to the follow-up `threads` request sent inside the event handler.
            val serverThread = Thread {
                val frame = DapClient.readFrame(serverIn) ?: return@Thread
                val obj = gson.fromJson(frame, JsonObject::class.java)
                if (obj.get("command").asString == "threads") {
                    writeDapMessage(
                        serverOut,
                        mapOf(
                            "seq" to 2,
                            "type" to "response",
                            "request_seq" to obj.get("seq").asInt,
                            "success" to true,
                            "command" to "threads",
                            "body" to mapOf("threads" to listOf(mapOf("id" to 42, "name" to "main")))
                        )
                    )
                }
            }.apply {
                isDaemon = true
                start()
            }

            writeDapMessage(
                serverOut,
                mapOf(
                    "seq" to 1,
                    "type" to "event",
                    "event" to "stopped",
                    "body" to mapOf("reason" to "breakpoint", "threadId" to 42)
                )
            )

            assertTrue("Event handler follow-up request timed out", doneLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("stopped"), received)
            serverThread.join(2000)
        } finally {
            client.close()
        }
    }

    @Test
    fun closeFailsPendingRequestsPromptly() {
        val (client, _, _) = newFixture()
        val req = client.sendRequest("initialize")
        client.close()

        try {
            req.get(2, TimeUnit.SECONDS)
            fail("Expected pending future to fail when client closes")
        } catch (_: java.util.concurrent.CancellationException) {
            // Expected when close() cancels pending requests.
        } catch (e: ExecutionException) {
            assertTrue("Expected cancellation/IO error, got ${e.cause}", e.cause != null)
        }
    }
}
