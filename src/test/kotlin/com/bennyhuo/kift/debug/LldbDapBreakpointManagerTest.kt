package com.bennyhuo.kift.debug

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LldbDapBreakpointManagerTest {
    private data class FakeBreakpoint(
        val filePath: String,
        val zeroBasedLine: Int,
        val condition: String? = null,
        val logMessage: String? = null
    )

    @Test
    fun queuesBreakpointsBeforeAttachThenBatchesPerFileAndClearsOnLastUnregister() {
        val sentCalls = CopyOnWriteArrayList<Pair<String, List<SourceBreakpointSpec>>>()
        val verified = CopyOnWriteArrayList<FakeBreakpoint>()
        val invalidated = CopyOnWriteArrayList<Pair<FakeBreakpoint, String>>()
        val nextId = AtomicInteger(100)

        val registry = LldbDapBreakpointRegistry<FakeBreakpoint>(
            filePathOf = { it.filePath },
            specOf = { bp ->
                SourceBreakpointSpec(
                    line = bp.zeroBasedLine + 1,
                    condition = bp.condition,
                    logMessage = bp.logMessage
                )
            },
            sendSetBreakpoints = { sourcePath, specs ->
                sentCalls.add(sourcePath to specs)
                val resolved = specs.mapIndexed { idx, _ ->
                    ResolvedBreakpoint(id = nextId.getAndIncrement(), verified = idx == 0)
                }
                CompletableFuture.completedFuture(resolved)
            },
            onVerified = { verified.add(it) },
            onInvalid = { bp, msg -> invalidated.add(bp to msg) }
        )

        try {
            val bp1 = FakeBreakpoint("/src/App.swift", zeroBasedLine = 9, condition = "x > 0")
            val bp2 = FakeBreakpoint("/src/App.swift", zeroBasedLine = 24, logMessage = "hit line 25")
            val bp3 = FakeBreakpoint("/src/Main.kt", zeroBasedLine = 41)

            // Before dapReady, registering only queues locally.
            registry.register(bp1)
            registry.register(bp2)
            registry.register(bp3)
            assertTrue(sentCalls.isEmpty())

            // Attach finished -> flush all files before configurationDone.
            registry.dapReady = true
            registry.syncAllAndAwait(5)

            assertEquals(2, sentCalls.size)
            val appCall = sentCalls.first { it.first == "/src/App.swift" }
            assertEquals(
                listOf(
                    SourceBreakpointSpec(line = 10, condition = "x > 0"),
                    SourceBreakpointSpec(line = 25, logMessage = "hit line 25")
                ),
                appCall.second
            )
            val ktCall = sentCalls.first { it.first == "/src/Main.kt" }
            assertEquals(listOf(SourceBreakpointSpec(line = 42)), ktCall.second)

            // First breakpoint in each batch was verified immediately; second can be verified later by event.
            assertEquals(setOf(bp1, bp3), verified.toSet())
            assertEquals(bp1, registry.findBreakpointByDapId(100))
            assertEquals(bp2, registry.findBreakpointByDapId(101))

            registry.handleBreakpointEvent(101, verified = true)
            assertTrue(bp2 in verified)

            registry.handleBreakpointEvent(101, verified = false, message = "not resolved")
            assertEquals(listOf(bp2 to "not resolved"), invalidated)

            // Unregistering the last breakpoint in Main.kt sends an empty list to clear it in LLDB.
            registry.unregister(bp3)
            registry.syncAllAndAwait(5)

            val lastKtCall = sentCalls.last { it.first == "/src/Main.kt" }
            assertTrue("Expected empty breakpoint list to clear file", lastKtCall.second.isEmpty())
            assertNull(registry.findBreakpointByDapId(102))
        } finally {
            registry.dispose()
        }
    }

    @Test
    fun parsesDapSetBreakpointsResponseAndSerializesSpecMap() {
        val spec = SourceBreakpointSpec(line = 12, condition = "flag == true", logMessage = "log")
        assertEquals(
            mapOf("line" to 12, "condition" to "flag == true", "logMessage" to "log"),
            spec.toDapMap()
        )

        val responseJson = JsonParser.parseString(
            """
            {
              "breakpoints": [
                { "id": 1, "verified": true, "line": 12 },
                { "id": 2, "verified": false, "message": "pending symbol" }
              ]
            }
            """.trimIndent()
        ).asJsonObject

        assertEquals(
            listOf(
                ResolvedBreakpoint(id = 1, verified = true, message = null),
                ResolvedBreakpoint(id = 2, verified = false, message = "pending symbol")
            ),
            LldbDapBreakpointManager.parseResolvedBreakpoints(responseJson)
        )
    }

    @Test
    fun serializesDynamicUnregisterAfterDapReady() {
        val registeredLatch = CountDownLatch(1)
        val clearedLatch = CountDownLatch(1)
        val sentCounts = CopyOnWriteArrayList<Int>()
        val registry = LldbDapBreakpointRegistry<FakeBreakpoint>(
            filePathOf = { it.filePath },
            specOf = { SourceBreakpointSpec(line = it.zeroBasedLine + 1) },
            sendSetBreakpoints = { _, specs ->
                sentCounts.add(specs.size)
                if (specs.size == 1) registeredLatch.countDown()
                if (specs.isEmpty()) clearedLatch.countDown()
                CompletableFuture.completedFuture(specs.map { ResolvedBreakpoint(id = 1, verified = true) })
            }
        )
        try {
            registry.dapReady = true
            val bp = FakeBreakpoint("/src/Foo.swift", 4)
            registry.register(bp)
            assertTrue("Expected register sync to send 1 breakpoint", registeredLatch.await(5, TimeUnit.SECONDS))
            registry.unregister(bp)
            assertTrue("Expected unregister sync to send empty list", clearedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(1, 0), sentCounts)
        } finally {
            registry.dispose()
        }
    }

    @Test
    fun buffersEarlyVerifiedEventUntilSetBreakpointsResponseMapsDapId() {
        val verified = CopyOnWriteArrayList<FakeBreakpoint>()
        lateinit var registry: LldbDapBreakpointRegistry<FakeBreakpoint>
        registry = LldbDapBreakpointRegistry(
            filePathOf = { it.filePath },
            specOf = { SourceBreakpointSpec(line = it.zeroBasedLine + 1) },
            sendSetBreakpoints = { _, specs ->
                // Simulate lldb-dap emitting `breakpoint(verified=true)` before returning the response.
                registry.handleBreakpointEvent(dapId = 77, verified = true)
                CompletableFuture.completedFuture(specs.map { ResolvedBreakpoint(id = 77, verified = false) })
            },
            onVerified = { verified.add(it) }
        )
        try {
            val bp = FakeBreakpoint("/src/ContentView.swift", zeroBasedLine = 19)
            registry.register(bp)
            registry.dapReady = true
            registry.syncAllAndAwait(5)

            assertEquals(listOf(bp), verified)
            assertEquals(bp, registry.findBreakpointByDapId(77))
            assertEquals(bp, registry.findBreakpointByLocation("/src/ContentView.swift", 20))
            assertEquals(bp, registry.findBreakpointByLocation("/other/prefix/ContentView.swift", 20))
            assertNull(registry.findBreakpointByLocation("/src/ContentView.swift", 21))
        } finally {
            registry.dispose()
        }
    }

    @Test
    fun marksOnlyLocalsAndArgumentsScopesAsEager() {
        assertTrue(LldbDapStackFrame.isEagerScope(DapScopeInfo("Locals", 1, expensive = false, presentationHint = "locals")))
        assertTrue(LldbDapStackFrame.isEagerScope(DapScopeInfo("Arguments", 2, expensive = false, presentationHint = "arguments")))
        assertTrue(LldbDapStackFrame.isEagerScope(DapScopeInfo("Locals", 3, expensive = false, presentationHint = null)))
        assertTrue(!LldbDapStackFrame.isEagerScope(DapScopeInfo("Globals", 4, expensive = false, presentationHint = null)))
        assertTrue(!LldbDapStackFrame.isEagerScope(DapScopeInfo("Registers", 5, expensive = false, presentationHint = "registers")))
        assertTrue(!LldbDapStackFrame.isEagerScope(DapScopeInfo("Locals", 6, expensive = true, presentationHint = "locals")))
    }
}
