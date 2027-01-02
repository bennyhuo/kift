package com.bennyhuo.kift.debug

import com.bennyhuo.kift.console.AppleConsoleView
import com.bennyhuo.kift.console.AppleUnifiedLogStreamer
import com.bennyhuo.kift.run.AppleDeviceService
import com.google.gson.JsonObject
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.execution.ui.RunnerLayoutUi
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.util.Disposer
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.ui.XDebugTabLayouter
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Process handler bridging IntelliJ's Debug tool window stop/detach buttons to [LldbDapDebugProcess].
 */
internal class LldbDapProcessHandler(
    private val onDestroy: () -> Unit,
    private val onDetach: () -> Unit
) : ProcessHandler() {
    private val terminated = AtomicBoolean(false)

    override fun destroyProcessImpl() {
        onDestroy()
    }

    override fun detachProcessImpl() {
        onDetach()
    }

    override fun detachIsDefault(): Boolean = false

    override fun getProcessInput(): OutputStream? = null

    fun notifySessionTerminated(exitCode: Int = 0) {
        if (terminated.compareAndSet(false, true)) {
            if (!isStartNotified) {
                startNotify()
            }
            notifyProcessTerminated(exitCode)
        }
    }
}

/**
 * Resolved debug target produced once the build, install, and paused-launch pipeline completes.
 */
data class PreparedDebugTarget(
    val device: AppleDeviceService.AppleDevice,
    val pid: Int,
    val appPath: Path,
    val executablePath: String?
)

/**
 * Standalone iOS debugger backed by Xcode's official `lldb-dap` server and public IntelliJ
 * Platform `XDebugProcess` APIs.
 *
 * Requires neither JetBrains' official KMP plugin (`com.jetbrains.kmm`) nor any CIDR/AppCode
 * internal APIs. Supports both iOS Simulators (direct PID attach) and iOS 17+ physical devices
 * (CoreDevice `device select` + `device process attach`).
 */
class LldbDapDebugProcess(
    session: XDebugSession,
    private val lldbDapPath: Path,
    initialStateMessage: String,
    private val prepareTarget: (
        isCancelled: () -> Boolean,
        onStatus: (String) -> Unit,
        onConsole: (String, ConsoleViewContentType) -> Unit,
        onRegisterCancel: (() -> Unit) -> Unit
    ) -> PreparedDebugTarget?
) : XDebugProcess(session) {

    constructor(
        session: XDebugSession,
        device: AppleDeviceService.AppleDevice,
        pid: Int,
        appPath: Path,
        executablePath: String?,
        lldbDapPath: Path
    ) : this(
        session = session,
        lldbDapPath = lldbDapPath,
        initialStateMessage = "Attaching lldb-dap to PID $pid...",
        prepareTarget = { _, _, _, _ ->
            PreparedDebugTarget(device, pid, appPath, executablePath)
        }
    )

    private val processHandler = LldbDapProcessHandler(
        onDestroy = { disconnectAsync(terminateDebuggee = true) },
        onDetach = { disconnectAsync(terminateDebuggee = false) }
    )
    private val dapProcessRef = AtomicReference<Process?>()
    private val dapClientRef = AtomicReference<DapClient?>()
    private val cancelPrepareRef = AtomicReference<(() -> Unit)?>()
    private val stopping = AtomicBoolean(false)
    private val activeThreadId = AtomicInteger(0)
    private val currentStateMessage = AtomicReference(initialStateMessage)
    private val lldbConsoleRef = AtomicReference<LldbDapConsolePanel?>()
    private val appleConsoleRef = AtomicReference<AppleConsoleView?>()
    private val unifiedLogStreamerRef = AtomicReference<AppleUnifiedLogStreamer?>()

    private val breakpointManager = LldbDapBreakpointManager(
        dapClientProvider = { dapClientRef.get() },
        onVerified = { bp ->
            ApplicationManager.getApplication().invokeLater {
                if (!session.project.isDisposed && !stopping.get()) {
                    session.setBreakpointVerified(bp)
                }
            }
        },
        onInvalid = { bp, message ->
            ApplicationManager.getApplication().invokeLater {
                if (!session.project.isDisposed && !stopping.get()) {
                    session.setBreakpointInvalid(bp, message)
                }
            }
        }
    )

    private val cachedBreakpointHandlers: Array<XBreakpointHandler<*>> by lazy {
        buildBreakpointHandlers()
    }

    override fun checkCanInitBreakpoints(): Boolean = false

    override fun createConsole(): ExecutionConsole {
        val console = AppleConsoleView(session.project)
        appleConsoleRef.set(console)
        return console
    }

    override fun getEditorsProvider(): XDebuggerEditorsProvider = LldbDapEditorsProvider

    override fun doGetProcessHandler(): ProcessHandler = processHandler

    override fun getBreakpointHandlers(): Array<XBreakpointHandler<*>> = cachedBreakpointHandlers

    override fun getCurrentStateMessage(): String = currentStateMessage.get()

    override fun isLibraryFrameFilterSupported(): Boolean = true

    internal fun isShowObjectAddresses(): Boolean = LldbDapValue.isShowObjectAddresses()

    override fun registerAdditionalActions(
        leftToolbar: DefaultActionGroup,
        topToolbar: DefaultActionGroup,
        settings: DefaultActionGroup
    ) {
        settings.add(object : ToggleAction(
            "Show Object Addresses",
            "Show compact object memory addresses after values",
            null
        ) {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

            override fun isSelected(e: AnActionEvent): Boolean = LldbDapValue.isShowObjectAddresses()

            override fun setSelected(e: AnActionEvent, state: Boolean) {
                LldbDapValue.setShowObjectAddresses(state)
                ApplicationManager.getApplication().invokeLater {
                    if (!session.project.isDisposed) {
                        session.rebuildViews()
                    }
                }
            }
        })
    }

    override fun createTabLayouter(): XDebugTabLayouter = object : XDebugTabLayouter() {
        override fun registerAdditionalContent(ui: RunnerLayoutUi) {
            val panel = LldbDapConsolePanel(session.project) { command ->
                evaluateReplOutput(command, currentFrameIdOrNull())
            }
            lldbConsoleRef.set(panel)
            val content = ui.createContent(
                "KiftLldbConsole",
                panel.component,
                "LLDB",
                AllIcons.Debugger.Console,
                panel.inputField
            )
            Disposer.register(content, panel)
            content.isCloseable = false
            ui.addContent(content)
        }
    }

    override fun sessionInitialized() {
        super.sessionInitialized()
        ApplicationManager.getApplication().executeOnPooledThread {
            startDapSession()
        }
    }

    private fun startDapSession() {
        try {
            val target = prepareTarget(
                { stopping.get() },
                { status -> currentStateMessage.set(status) },
                { text, type -> printConsole(text, type) },
                { cancelHook ->
                    cancelPrepareRef.set(cancelHook)
                    if (stopping.get()) {
                        cancelPrepareRef.getAndSet(null)?.invoke()
                    }
                }
            )
            cancelPrepareRef.set(null)

            if (target == null || stopping.get()) {
                if (stopping.get()) {
                    currentStateMessage.set("Cancelled")
                    processHandler.notifySessionTerminated(130)
                } else {
                    currentStateMessage.set("Launch failed")
                    processHandler.notifySessionTerminated(1)
                }
                return
            }

            val device = target.device
            val pid = target.pid
            val appPath = target.appPath
            val executablePath = target.executablePath
            currentStateMessage.set("Attaching lldb-dap to PID $pid...")

            val process = ProcessBuilder(lldbDapPath.toString(), "--repl-mode", "auto").start()
            dapProcessRef.set(process)
            if (stopping.get()) {
                cleanupResources()
                processHandler.notifySessionTerminated(130)
                return
            }
            startStderrPump(process)

            val client = DapClient(
                input = process.inputStream,
                output = process.outputStream,
                onEvent = ::handleDapEvent,
                onClosed = { failure ->
                    if (!stopping.get()) {
                        if (failure != null) {
                            printConsole("lldb-dap connection closed: ${failure.message}\n", ConsoleViewContentType.ERROR_OUTPUT)
                        }
                        currentStateMessage.set("Disconnected")
                        processHandler.notifySessionTerminated(0)
                    }
                }
            )
            dapClientRef.set(client)

            // 1. DAP initialize handshake.
            val initArgs = mapOf(
                "clientID" to "kift",
                "adapterID" to "lldb-dap",
                "linesStartAt1" to true,
                "columnsStartAt1" to true,
                "pathFormat" to "path",
                "supportsVariableType" to true
            )
            client.sendRequest("initialize", initArgs).get(15L, TimeUnit.SECONDS)

            // 2. Resolve Kotlin/Native formatter (bundled fast zero-JIT script with ~/.konan fallback)
            //    and discover .dSYM symbol bundles.
            val (konanScript, isBundledFormatter) = LldbDapConfigBuilder.resolveKotlinLldbScript()
            val dsymPairs = LldbDapConfigBuilder.discoverDsymSymbolPairs(appPath)
            val attachArgs = LldbDapConfigBuilder.buildAttachArguments(
                device = device,
                pid = pid,
                executablePath = executablePath,
                konanLldbScript = konanScript,
                dsymPairs = dsymPairs
            )

            // 3. Attach to the paused Simulator or iOS 17+ CoreDevice process.
            client.sendRequest("attach", attachArgs).get(45L, TimeUnit.SECONDS)

            val konanNote = when {
                konanScript != null && isBundledFormatter -> "with bundled kmp_kotlin_lldb.py"
                konanScript != null -> "with fallback ${konanScript.parent?.parent?.fileName}/tools/konan_lldb.py"
                else -> "without Kotlin LLDB formatter"
            }
            printConsole(
                "Attached lldb-dap to PID $pid on ${device.name} ($konanNote, ${dsymPairs.size} dSYM(s)).\n",
                ConsoleViewContentType.SYSTEM_OUTPUT
            )
            currentStateMessage.set("Attached to PID $pid (${device.name})")

            // 4. Queue all IDE breakpoints before enabling live sync so each file is sent once,
            //    then flush all files before resuming the paused target via configurationDone.
            session.initBreakpoints()
            breakpointManager.dapReady = true
            breakpointManager.syncAllAndAwait(timeoutSeconds = 10L)

            // 5. Start Simulator Unified Logging sidecar (for os.Logger / os_log metadata) and
            //    resume execution via configurationDone.
            if (!device.isPhysical && !stopping.get()) {
                val execName = executablePath?.let { Path.of(it).fileName?.toString() }
                val streamer = AppleUnifiedLogStreamer(
                    simulatorUdid = device.udid,
                    initialPid = pid,
                    processName = execName
                ) { entry ->
                    appleConsoleRef.get()?.appendEntry(entry)
                }
                unifiedLogStreamerRef.set(streamer)
                streamer.start()
            }

            client.sendRequest("configurationDone").get(15L, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            val root = t.cause ?: t
            val msg = root.message ?: root.javaClass.simpleName
            printConsole("Failed to start lldb-dap session: $msg\n", ConsoleViewContentType.ERROR_OUTPUT)
            currentStateMessage.set("Attach failed")
            if (!stopping.get()) {
                session.reportError("lldb-dap attach failed: $msg")
            }
            cleanupResources()
            processHandler.notifySessionTerminated(1)
        }
    }

    private fun startStderrPump(process: Process) {
        Thread({
            try {
                process.errorStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        printConsole("[lldb-dap] $line\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                    }
                }
            } catch (_: Throwable) {
            }
        }, "kift-dap-stderr").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleDapEvent(eventName: String, body: JsonObject) {
        when (eventName) {
            "output" -> handleOutputEvent(body)
            "stopped" -> handleStoppedEvent(body)
            "continued" -> {
                currentStateMessage.set("Running")
                session.sessionResumed()
            }
            "breakpoint" -> breakpointManager.handleBreakpointEvent(body)
            "terminated", "exited" -> {
                currentStateMessage.set("Terminated")
                cleanupResources()
                processHandler.notifySessionTerminated(0)
            }
        }
    }

    private fun handleOutputEvent(body: JsonObject) {
        val category = body.get("category")?.takeIf { it.isJsonPrimitive }?.asString ?: "console"
        if (category == "telemetry") return
        val output = body.get("output")?.takeIf { it.isJsonPrimitive }?.asString ?: return
        val contentType = when (category) {
            "stdout" -> ConsoleViewContentType.NORMAL_OUTPUT
            "stderr" -> ConsoleViewContentType.ERROR_OUTPUT
            else -> ConsoleViewContentType.SYSTEM_OUTPUT
        }
        printConsole(output, contentType)
        if (category == "console" || category == "stderr") {
            ApplicationManager.getApplication().invokeLater {
                lldbConsoleRef.get()?.print(output, contentType)
            }
        }
    }

    private fun handleStoppedEvent(body: JsonObject) {
        val reason = body.get("reason")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val description = body.get("description")?.takeIf { it.isJsonPrimitive }?.asString
        val threadId = body.get("threadId")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
        if (threadId != 0) {
            activeThreadId.set(threadId)
        }

        // Pre-fetch threads and top frames on the event worker before notifying IntelliJ so
        // topFrame.sourcePosition is immediately available for editor highlighting.
        val threads = try {
            fetchThreads().get(5L, TimeUnit.SECONDS)
        } catch (_: Exception) {
            emptyList()
        }
        val effectiveThreadId = if (threadId != 0) threadId else threads.firstOrNull()?.id ?: 0
        if (effectiveThreadId != 0) {
            activeThreadId.set(effectiveThreadId)
        }

        val topFrames = if (effectiveThreadId != 0) {
            try {
                fetchStackFrames(effectiveThreadId, 0, INITIAL_STACK_FRAME_COUNT).get(5L, TimeUnit.SECONDS)
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }

        val suspendContext = LldbDapSuspendContext(this, effectiveThreadId, threads, topFrames)
        currentStateMessage.set(
            description?.takeIf { it.isNotBlank() }
                ?: if (reason.isNotBlank()) "Paused ($reason)" else "Paused"
        )

        if (reason == "breakpoint") {
            val hitIds = body.getAsJsonArray("hitBreakpointIds")
            val hitBp = hitIds?.asSequence()
                ?.mapNotNull { it.takeIf { p -> p.isJsonPrimitive }?.asInt }
                ?.mapNotNull { breakpointManager.findBreakpointByDapId(it) }
                ?.firstOrNull()
                ?: topFrames.firstOrNull()?.let { frame ->
                    val path = frame.sourcePath ?: return@let null
                    breakpointManager.findBreakpointByLocation(path, frame.line)
                }
            if (hitBp != null) {
                markBreakpointVerified(hitBp)
                val shouldSuspend = session.breakpointReached(hitBp, null, suspendContext)
                if (!shouldSuspend) {
                    resume(suspendContext)
                }
                return
            }
        }

        session.positionReached(suspendContext)
        if (reason == "exception" && !description.isNullOrBlank()) {
            session.reportMessage(description, MessageType.WARNING)
        }
    }

    override fun resume(context: XSuspendContext?) {
        val client = dapClientRef.get() ?: return
        val threadId = activeThreadId.get()
        client.sendRequest("continue", mapOf("threadId" to threadId))
        currentStateMessage.set("Running")
    }

    override fun startPausing() {
        val client = dapClientRef.get() ?: return
        client.sendRequest("pause", mapOf("threadId" to activeThreadId.get()))
    }

    override fun startStepOver(context: XSuspendContext?) {
        val client = dapClientRef.get() ?: return
        val threadId = resolveThreadId(context)
        client.sendRequest("next", mapOf("threadId" to threadId))
    }

    override fun startStepInto(context: XSuspendContext?) {
        val client = dapClientRef.get() ?: return
        val threadId = resolveThreadId(context)
        client.sendRequest("stepIn", mapOf("threadId" to threadId))
    }

    override fun startStepOut(context: XSuspendContext?) {
        val client = dapClientRef.get() ?: return
        val threadId = resolveThreadId(context)
        client.sendRequest("stepOut", mapOf("threadId" to threadId))
    }

    override fun runToPosition(position: XSourcePosition, context: XSuspendContext?) {
        val client = dapClientRef.get() ?: return
        val filePath = position.file.path
        val oneBasedLine = position.line + 1
        val quotedPath = LldbDapConfigBuilder.formatLldbQuotedPath(Path.of(filePath))
        val setOneShot = "breakpoint set --one-shot true --file $quotedPath --line $oneBasedLine"
        evaluateReplOutput(setOneShot, currentFrameIdOrNull()).whenComplete { _, _ ->
            client.sendRequest("continue", mapOf("threadId" to resolveThreadId(context)))
        }
    }

    override fun stop() {
        disconnectAsync(terminateDebuggee = true)
    }

    private fun disconnectAsync(terminateDebuggee: Boolean) {
        if (!stopping.compareAndSet(false, true)) return
        currentStateMessage.set("Stopping...")
        val cancelPrepare = cancelPrepareRef.getAndSet(null)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                cancelPrepare?.invoke()
                val client = dapClientRef.get()
                if (client != null) {
                    client
                        .sendRequest("disconnect", mapOf("terminateDebuggee" to terminateDebuggee))
                        .get(2L, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
            } finally {
                cleanupResources()
                processHandler.notifySessionTerminated(if (cancelPrepare != null) 130 else 0)
            }
        }
    }

    private fun cleanupResources() {
        unifiedLogStreamerRef.getAndSet(null)?.stop()
        breakpointManager.dispose()
        dapClientRef.getAndSet(null)?.close()
        dapProcessRef.getAndSet(null)?.let { proc ->
            try {
                proc.destroy()
                if (!proc.waitFor(1L, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            } catch (_: Throwable) {
            }
        }
    }

    internal fun fetchThreads(): CompletableFuture<List<DapThreadInfo>> {
        val client = dapClientRef.get() ?: return CompletableFuture.completedFuture(emptyList())
        return client.sendRequest("threads").thenApply { body ->
            val arr = body.getAsJsonArray("threads") ?: return@thenApply emptyList()
            arr.mapNotNull { elem ->
                val obj = elem.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asInt ?: return@mapNotNull null
                val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                DapThreadInfo(id, name)
            }
        }
    }

    internal fun fetchStackFrames(
        threadId: Int,
        startFrame: Int,
        levels: Int
    ): CompletableFuture<List<DapFrameInfo>> {
        val client = dapClientRef.get() ?: return CompletableFuture.completedFuture(emptyList())
        val args = mapOf(
            "threadId" to threadId,
            "startFrame" to startFrame,
            "levels" to levels
        )
        return client.sendRequest("stackTrace", args).thenApply { body ->
            val arr = body.getAsJsonArray("stackFrames") ?: return@thenApply emptyList()
            arr.mapNotNull { elem ->
                val obj = elem.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asInt ?: return@mapNotNull null
                val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val sourcePath = obj.getAsJsonObject("source")
                    ?.get("path")?.takeIf { it.isJsonPrimitive }?.asString
                val line = obj.get("line")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                val column = obj.get("column")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                val hint = obj.get("presentationHint")?.takeIf { it.isJsonPrimitive }?.asString
                DapFrameInfo(id, name, sourcePath, line, column, hint)
            }
        }
    }

    internal fun fetchScopes(frameId: Int): CompletableFuture<List<DapScopeInfo>> {
        val client = dapClientRef.get() ?: return CompletableFuture.completedFuture(emptyList())
        return client.sendRequest("scopes", mapOf("frameId" to frameId)).thenApply { body ->
            val arr = body.getAsJsonArray("scopes") ?: return@thenApply emptyList()
            arr.mapNotNull { elem ->
                val obj = elem.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val ref = obj.get("variablesReference")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                val expensive = obj.get("expensive")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                val hint = obj.get("presentationHint")?.takeIf { it.isJsonPrimitive }?.asString
                DapScopeInfo(name, ref, expensive, hint)
            }
        }
    }

    internal fun fetchVariables(variablesReference: Int): CompletableFuture<List<LldbDapValue>> {
        val client = dapClientRef.get() ?: return CompletableFuture.completedFuture(emptyList())
        return client.sendRequest("variables", mapOf("variablesReference" to variablesReference)).thenApply { body ->
            val arr = body.getAsJsonArray("variables") ?: return@thenApply emptyList()
            arr.mapNotNull { elem ->
                val obj = elem.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                LldbDapValue.fromVariableJson(this, obj)
            }
        }
    }

    internal fun evaluateExpression(
        expression: String,
        frameId: Int?,
        context: String
    ): CompletableFuture<LldbDapValue> {
        val client = dapClientRef.get()
            ?: return CompletableFuture.failedFuture(IllegalStateException("Debugger is disconnected."))
        val args = buildMap<String, Any?> {
            put("expression", expression)
            put("context", context)
            if (frameId != null) {
                put("frameId", frameId)
            }
        }
        return client.sendRequest("evaluate", args).thenApply { body ->
            val result = body.get("result")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val type = body.get("type")?.takeIf { it.isJsonPrimitive }?.asString
            val ref = body.get("variablesReference")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            LldbDapValue(this, expression, result, type, ref, expression)
        }
    }

    internal fun evaluateReplOutput(expression: String, frameId: Int?): CompletableFuture<String> =
        evaluateExpression(expression, frameId, context = "repl").thenApply { value ->
            value.valueText
        }

    internal fun inspectKotlinMemoryLayout(targetAddrOrExpr: String): CompletableFuture<Result<KotlinMemoryLayoutReport>> {
        val sanitized = targetAddrOrExpr.trim()
        if (sanitized.isEmpty()) {
            return CompletableFuture.completedFuture(Result.failure(IllegalArgumentException("Empty target.")))
        }
        // Prefix with backtick so `lldb-dap --repl-mode auto` always routes to LLDB's command
        // interpreter rather than parsing `kift-layout` as an expression.
        return evaluateReplOutput("`kift-layout $sanitized", currentFrameIdOrNull()).thenApply { raw ->
            KotlinMemoryLayoutReport.parseFromLldbOutput(raw)
        }
    }

    private fun currentFrameIdOrNull(): Int? =
        (session.currentStackFrame as? LldbDapStackFrame)?.frameInfo?.id

    private fun resolveThreadId(context: XSuspendContext?): Int {
        val fromContext = (context?.activeExecutionStack as? LldbDapExecutionStack)?.threadId
        if (fromContext != null && fromContext != 0) return fromContext
        return activeThreadId.get()
    }

    private fun markBreakpointVerified(bp: XLineBreakpoint<*>) {
        ApplicationManager.getApplication().invokeLater {
            if (!session.project.isDisposed && !stopping.get()) {
                session.setBreakpointVerified(bp)
            }
        }
    }

    private fun printConsole(text: String, contentType: ConsoleViewContentType) {
        ApplicationManager.getApplication().invokeLater {
            if (!session.project.isDisposed) {
                session.consoleView?.print(text, contentType)
            }
        }
    }

    private fun buildBreakpointHandlers(): Array<XBreakpointHandler<*>> {
        val seenTypes = Collections.newSetFromMap(IdentityHashMap<Class<*>, Boolean>())
        val handlers = ArrayList<XBreakpointHandler<*>>()

        // 1. Always handle our own Swift / ObjC / C / C++ breakpoint type.
        if (seenTypes.add(AppleLineBreakpointType::class.java)) {
            handlers.add(createLineBreakpointHandler(AppleLineBreakpointType::class.java))
        }

        // 2. Discover Kotlin and any native C/C++/Swift/ObjC line breakpoint types installed in
        //    the host IDE without adding compile-time dependencies on CIDR or KMM plugins.
        for (bpType in XBreakpointType.EXTENSION_POINT_NAME.extensionList) {
            if (bpType !is XLineBreakpointType<*>) continue
            val cls = bpType.javaClass
            if (!isSupportedLineBreakpointType(cls.name)) continue
            if (seenTypes.add(cls)) {
                handlers.add(createLineBreakpointHandler(cls))
            }
        }
        return handlers.toTypedArray()
    }

    @Suppress("UNCHECKED_CAST")
    private fun createLineBreakpointHandler(typeClass: Class<*>): XBreakpointHandler<*> {
        val typedClass = typeClass as Class<out XLineBreakpointType<*>>
        return object : XBreakpointHandler<XLineBreakpoint<*>>(
            typedClass as Class<out XBreakpointType<XLineBreakpoint<*>, *>>
        ) {
            override fun registerBreakpoint(breakpoint: XLineBreakpoint<*>) {
                breakpointManager.registerBreakpoint(breakpoint)
            }

            override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<*>, temporary: Boolean) {
                breakpointManager.unregisterBreakpoint(breakpoint)
            }
        }
    }

    companion object {
        internal const val INITIAL_STACK_FRAME_COUNT = 25

        internal fun isSupportedLineBreakpointType(className: String): Boolean {
            if (className.contains("Java", ignoreCase = true) && !className.contains("Kotlin", ignoreCase = true)) {
                return false
            }
            return className == "org.jetbrains.kotlin.idea.debugger.breakpoints.KotlinLineBreakpointType" ||
                className.contains("CidrLineBreakpointType") ||
                className.contains("SwiftLineBreakpointType") ||
                className.contains("OCLineBreakpointType") ||
                className.contains("KonanLineBreakpointType")
        }
    }
}
