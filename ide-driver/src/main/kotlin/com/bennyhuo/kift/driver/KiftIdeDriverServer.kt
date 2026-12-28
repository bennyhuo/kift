package com.bennyhuo.kift.driver

import com.bennyhuo.kift.bridge.KmpCallHierarchyProvider
import com.bennyhuo.kift.bridge.KmpExportedApiFinder
import com.bennyhuo.kift.console.AppleConsoleView
import com.bennyhuo.kift.debug.AppleLineBreakpointType
import com.bennyhuo.kift.debug.KotlinMemoryLayoutReport
import com.bennyhuo.kift.debug.LldbDapDebugProcess
import com.bennyhuo.kift.explorer.AppleDeviceFileSystem
import com.bennyhuo.kift.explorer.BinaryPlistDecoder
import com.bennyhuo.kift.run.AppleDeviceService
import com.bennyhuo.kift.run.AppleExecutionTarget
import com.bennyhuo.kift.run.XcodeAppRunConfiguration
import com.bennyhuo.kift.run.XcodeIndexBuilder
import com.bennyhuo.kift.run.XcodeTestLineMarkerProvider
import com.bennyhuo.kift.run.XcodeTestRunConfiguration
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.navigation.actions.GotoDeclarationAction
import com.intellij.diagnostic.MessagePool
import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.execution.ui.RunContentManager
import com.intellij.ide.DataManager
import com.intellij.ide.hierarchy.CallHierarchyBrowserBase
import com.intellij.model.psi.ImplicitReferenceProvider
import com.intellij.model.psi.PsiSymbolReferenceHints
import com.intellij.model.psi.PsiSymbolReferenceService
import com.intellij.navigation.NavigatableSymbol
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.WindowManager
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Window
import java.awt.image.BufferedImage
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.Icon
import javax.swing.JDialog
import javax.swing.SwingUtilities

/**
 * Localhost JSON-RPC server running inside the sandbox Android Studio / IDEA instance for
 * deterministic, zero-focus-stealing AI End-to-End verification and HiDPI Swing screenshot capture.
 */
object KiftIdeDriverServer {
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val started = AtomicBoolean(false)
    private val serverRef = AtomicReference<HttpServer?>()
    private val tokenRef = AtomicReference<String>("")
    private val readyFileRef = AtomicReference<Path?>()
    private val openedProjects = ConcurrentHashMap.newKeySet<String>()
    private val activeDialogRef = AtomicReference<DialogWrapper?>()

    fun ensureStarted(readyFile: Path) {
        if (!started.compareAndSet(false, true)) return
        val token = UUID.randomUUID().toString()
        tokenRef.set(token)
        readyFileRef.set(readyFile)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r ->
            Thread(r, "kift-e2e-http").apply { isDaemon = true }
        }
        server.createContext("/") { exchange -> handleExchange(exchange) }
        server.start()
        serverRef.set(server)

        val info = ApplicationInfo.getInstance()
        val payload = mapOf(
            "port" to server.address.port,
            "token" to token,
            "pid" to ProcessHandle.current().pid(),
            "ideVersion" to info.fullVersion,
            "build" to info.build.asString()
        )
        Files.createDirectories(readyFile.parent)
        Files.writeString(readyFile, gson.toJson(payload), StandardCharsets.UTF_8)
    }

    fun registerProject(project: Project) {
        project.basePath?.let { openedProjects.add(it) }
    }

    fun stop() {
        serverRef.getAndSet(null)?.stop(0)
    }

    private fun handleExchange(exchange: HttpExchange) {
        try {
            val auth = exchange.requestHeaders.getFirst("X-Kift-Token")
            if (auth != tokenRef.get()) {
                respond(exchange, 401, mapOf("ok" to false, "error" to "Unauthorized"))
                return
            }

            val path = exchange.requestURI.path.trimEnd('/').ifEmpty { "/" }
            val bodyText = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val body = if (bodyText.isBlank()) JsonObject() else JsonParser.parseString(bodyText).asJsonObject

            val result: Any = when (path) {
                "/health" -> handleHealth()
                "/errors" -> handleErrors()
                "/errors/clear" -> handleErrorsClear()
                "/workspace/state" -> handleWorkspaceState(body)
                "/workspace/import" -> handleWorkspaceImport(body)
                "/workspace/activate" -> handleWorkspaceActivate(body)
                "/workspace/deactivate" -> handleWorkspaceDeactivate(body)
                "/workspace/refresh" -> handleWorkspaceRefresh(body)
                "/workspace/buildIndex" -> handleWorkspaceBuildIndex(body)
                "/run/configs" -> handleRunConfigs(body)
                "/editor/open" -> handleEditorOpen(body)
                "/editor/gotoDeclaration" -> handleGotoDeclaration(body)
                "/editor/callHierarchy" -> handleCallHierarchy(body)
                "/editor/lineMarkers" -> handleLineMarkers(body)
                "/editor/previewExportedApi" -> handlePreviewExportedApi(body)
                "/explorer/state" -> handleExplorerState(body)
                "/explorer/openPlist" -> handleExplorerOpenPlist(body)
                "/debug/breakpoint" -> handleDebugBreakpoint(body)
                "/debug/start" -> handleDebugStart(body)
                "/debug/state" -> handleDebugState(body)
                "/debug/resume" -> handleDebugResume(body)
                "/debug/memoryLayout" -> handleDebugMemoryLayout(body)
                "/debug/stop" -> handleDebugStop(body)
                "/test/run" -> handleTestRun(body)
                "/ui/capture" -> handleUiCapture(body)
                "/ui/prepareCapture" -> handleUiPrepareCapture(body)
                "/ui/closeDialog" -> handleCloseDialog()
                "/ui/dismissModals" -> handleDismissModals()
                "/ide/shutdown" -> handleShutdown()
                else -> {
                    respond(exchange, 404, mapOf("ok" to false, "error" to "Unknown endpoint: $path"))
                    return
                }
            }
            respond(exchange, 200, mapOf("ok" to true, "data" to result))
        } catch (t: Throwable) {
            val trace = t.stackTraceToString().take(4000)
            respond(exchange, 500, mapOf("ok" to false, "error" to (t.message ?: t.javaClass.simpleName), "trace" to trace))
        }
    }

    private fun respond(exchange: HttpExchange, status: Int, payload: Any) {
        val bytes = gson.toJson(payload).toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun resolveProject(body: JsonObject): Project {
        val requestedPath = body.str("projectPath")
        val projects = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
        if (!requestedPath.isNullOrBlank()) {
            val normalized = Path.of(requestedPath).toAbsolutePath().normalize().toString()
            projects.firstOrNull { it.basePath?.let { p -> Path.of(p).toAbsolutePath().normalize().toString() } == normalized }
                ?.let { return it }
        }
        return projects.firstOrNull() ?: throw IllegalStateException("No open project in IDE yet.")
    }

    // ---- Health & Error Gate ----

    private fun handleHealth(): Map<String, Any?> {
        val info = ApplicationInfo.getInstance()
        val projects = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }.map { project ->
            var lspError: String? = null
            val lspServers = try {
                LspClientManager.getInstance(project).getClients(
                    com.bennyhuo.kift.lsp.SourceKitLspServerSupportProvider::class.java
                ).map { srv ->
                    mapOf("state" to srv.state.name, "name" to srv.descriptor.presentableName)
                }
            } catch (t: Throwable) {
                lspError = "${t.javaClass.simpleName}: ${t.message}"
                emptyList()
            }

            val trusted = runCatching {
                com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project)
            }.getOrNull()

            val moduleNames = runCatching {
                com.intellij.openapi.module.ModuleManager.getInstance(project).modules.map { m ->
                    val roots = com.intellij.openapi.roots.ModuleRootManager.getInstance(m).contentRootUrls.toList()
                    val excludes = com.intellij.openapi.roots.ModuleRootManager.getInstance(m).excludeRootUrls.toList()
                    "${m.name}(roots=$roots, excludes=$excludes)"
                }
            }.getOrDefault(emptyList())

            val gradleSyncing = runCatching {
                val mgr = com.intellij.openapi.externalSystem.service.internal.ExternalSystemProcessingManager.getInstance()
                val methods = mgr.javaClass.methods.filter { it.name == "hasTaskOfTypeInProgress" }
                val projectTaskType = com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskType.RESOLVE_PROJECT
                val m2 = methods.firstOrNull { it.parameterCount == 2 }
                if (m2 != null) (m2.invoke(mgr, projectTaskType, project) as? Boolean) == true else false
            }.getOrDefault(false)

            mapOf(
                "name" to project.name,
                "basePath" to project.basePath,
                "dumb" to DumbService.isDumb(project),
                "trusted" to trusted,
                "gradleSyncing" to gradleSyncing,
                "moduleCount" to moduleNames.size,
                "modules" to moduleNames.take(20),
                "lspServers" to lspServers,
                "lspError" to lspError
            )
        }
        val fatalErrors = collectFatalErrors()
        return mapOf(
            "ideVersion" to info.fullVersion,
            "build" to info.build.asString(),
            "projects" to projects,
            "errorCount" to fatalErrors.size
        )
    }

    private fun handleErrors(): Map<String, Any?> {
        val errors = collectFatalErrors()
        return mapOf("count" to errors.size, "errors" to errors)
    }

    private fun handleErrorsClear(): Map<String, Any?> {
        runCatching { MessagePool.getInstance().clearErrors() }
        return mapOf("cleared" to true)
    }

    private fun collectFatalErrors(): List<Map<String, Any?>> {
        val pool = runCatching { MessagePool.getInstance() }.getOrNull() ?: return emptyList()
        val msgs = runCatching { pool.getFatalErrors(true, true) }.getOrDefault(emptyList())
        return msgs.map { m ->
            mapOf(
                "message" to m.message,
                "throwable" to m.throwableText.take(2000),
                "date" to m.date.time
            )
        }
    }

    // ---- Apple Workspace ----

    private fun handleWorkspaceState(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val service = AppleWorkspaceService.getInstance(project)
        val workspaces = service.configuredWorkspaces().map { ws ->
            val snap = ws.state?.snapshot
            mapOf(
                "entry" to ws.entry.toString(),
                "displayName" to ws.displayName,
                "active" to ws.active,
                "kind" to snap?.kind?.name,
                "targets" to snap?.projects?.flatMap { it.targets }?.map { it.name }.orEmpty(),
                "indexStorePath" to snap?.projects?.firstNotNullOfOrNull { it.indexStorePath }?.toString()
            )
        }
        return mapOf("workspaces" to workspaces)
    }

    private fun handleWorkspaceImport(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val pathStr = body.requireStr("path")
        val service = AppleWorkspaceService.getInstance(project)
        service.importEntry(Path.of(pathStr).toAbsolutePath().normalize())
        return handleWorkspaceState(body)
    }

    private fun handleWorkspaceActivate(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val pathStr = body.requireStr("path")
        AppleWorkspaceService.getInstance(project).activateEntry(Path.of(pathStr).toAbsolutePath().normalize())
        return handleWorkspaceState(body)
    }

    private fun handleWorkspaceDeactivate(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val pathStr = body.requireStr("path")
        AppleWorkspaceService.getInstance(project).deactivateEntry(Path.of(pathStr).toAbsolutePath().normalize())
        return handleWorkspaceState(body)
    }

    private fun handleWorkspaceRefresh(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        AppleWorkspaceService.getInstance(project).refreshAll()
        return handleWorkspaceState(body)
    }

    private fun handleWorkspaceBuildIndex(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val pathStr = body.requireStr("path")
        XcodeIndexBuilder.buildIndex(project, Path.of(pathStr).toAbsolutePath().normalize())
        return mapOf("triggered" to true)
    }

    // ---- Run Configurations & Devices ----

    private fun handleRunConfigs(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val runManager = RunManager.getInstance(project)
        val configs = runManager.allSettings.map { s ->
            val cfg = s.configuration
            buildMap<String, Any?> {
                put("name", s.name)
                put("typeId", s.type.id)
                if (cfg is XcodeAppRunConfiguration) {
                    put("scheme", cfg.scheme)
                    put("workspacePath", cfg.workspacePath)
                    put("configuration", cfg.configuration)
                } else if (cfg is XcodeTestRunConfiguration) {
                    put("scheme", cfg.scheme)
                    put("workspacePath", cfg.workspacePath)
                    put("testPlan", cfg.testPlan)
                    put("onlyTesting", cfg.onlyTesting)
                }
            }
        }
        val devices = AppleDeviceService.getInstance().listDevicesBlocking().map { d ->
            mapOf(
                "name" to d.name,
                "udid" to d.udid,
                "platform" to d.platform,
                "osVersion" to d.osVersion,
                "state" to d.state,
                "physical" to d.isPhysical
            )
        }
        val activeTarget = ExecutionTargetManager.getInstance(project).activeTarget
        return mapOf(
            "configurations" to configs,
            "devices" to devices,
            "activeTarget" to mapOf("id" to activeTarget.id, "displayName" to activeTarget.displayName)
        )
    }

    // ---- Editor, Navigation, Bridge, Call Hierarchy, Line Markers, Exported API ----

    private fun handleEditorOpen(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val path = Path.of(body.requireStr("path")).toAbsolutePath().normalize()
        val line = (body.intOrNull("line") ?: 1) - 1
        val col = (body.intOrNull("column") ?: 1) - 1
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            ?: throw IllegalArgumentException("VirtualFile not found: $path")
        return onEdt {
            val fem = FileEditorManager.getInstance(project)
            val editors = fem.openFile(vf, true)
            val textEditor = fem.openTextEditor(OpenFileDescriptor(project, vf, line.coerceAtLeast(0), col.coerceAtLeast(0)), true)
            val isApple = vf.extension?.lowercase() in setOf("swift", "m", "mm", "h", "c", "cpp", "swiftinterface")
            val lspMgr = LspClientManager.getInstance(project)
            if (isApple && lspMgr.getClients(com.bennyhuo.kift.lsp.SourceKitLspServerSupportProvider::class.java).isEmpty()) {
                lspMgr.stopAndRestartClientsIfNeeded(
                    com.bennyhuo.kift.lsp.SourceKitLspServerSupportProvider::class.java
                )
            }
            val owner = AppleWorkspaceService.getInstance(project).findOwner(vf)
            val inContent = com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).isInContent(vf)
            val openFilePaths = fem.openFiles.map { it.path }
            val providers = com.intellij.platform.lsp.api.LspIntegrationProvider.Companion.getAllExtensions()
                .map { it.javaClass.name }.toList()
            mapOf(
                "path" to path.toString(),
                "fileType" to vf.fileType.name,
                "inContent" to inContent,
                "openFiles" to openFilePaths,
                "providers" to providers,
                "editorClasses" to editors.map { it.javaClass.name },
                "textEditorOpened" to (textEditor != null),
                "appleOwner" to owner?.snapshot?.displayName,
                "lspTool" to com.bennyhuo.kift.lsp.CompileCommandsGenerator.findTool("sourcekit-lsp"),
                "lspMgrClass" to lspMgr.javaClass.name,
                "trusted" to runCatching { com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project) }.getOrNull()
            )
        }
    }

    private fun handleGotoDeclaration(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val path = Path.of(body.requireStr("path")).toAbsolutePath().normalize()
        val needle = body.str("needle")
        val occurrence = body.intOrNull("occurrence") ?: 1
        val lineOpt = body.intOrNull("line")
        val colOpt = body.intOrNull("column")

        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            ?: throw IllegalArgumentException("VirtualFile not found: $path")
        val (editor, offset) = onEdt {
            val ed = FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, vf, 0), true)
                ?: throw IllegalStateException("Could not open text editor for $path")
            val off = resolveOffset(ed, needle, occurrence, lineOpt, colOpt)
            ed.caretModel.moveToOffset(off)
            ed to off
        }

        // Commit documents on EDT, then resolve declaration targets in a background ReadAction
        // (matching IntelliJ's real BGT navigation thread; SourceKitLspNavigation rejects EDT).
        onEdt {
            PsiDocumentManager.getInstance(project).commitAllDocuments()
        }

        val providerErrors = ArrayList<String>()
        val mapped = ReadAction.compute<List<Map<String, Any?>>, Throwable> {
            val out = ArrayList<Map<String, Any?>>()
            val seenKeys = LinkedHashSet<String>()

            // 1. Modern IntelliJ Symbol Navigation API (PsiSymbolReferenceService + ImplicitReferenceProvider,
            //    used by real Cmd-click / Cmd-B for Kift's SourceKitLspImplicitReferenceProvider).
            val vf = LocalFileSystem.getInstance().findFileByNioFile(path)
            val psiFile = vf?.let { PsiManager.getInstance(project).findFile(it) }
            if (psiFile != null) {
                val refs = buildList {
                    addAll(PsiSymbolReferenceService.getService().getReferences(psiFile, PsiSymbolReferenceHints.offsetHint(offset)))
                    @Suppress("UnstableApiUsage")
                    for (provider in ImplicitReferenceProvider.EP_NAME.extensionList) {
                        runCatching { provider.getImplicitReference(psiFile, offset) }
                            .onFailure { providerErrors.add("${provider.javaClass.simpleName}: ${it.javaClass.simpleName}: ${it.message}") }
                            .getOrNull()?.let { add(it) }
                    }
                }
                for (ref in refs) {
                    val symbols = runCatching { ref.resolveReference() }
                        .onFailure { providerErrors.add("resolveReference: ${it.javaClass.simpleName}: ${it.message}") }
                        .getOrDefault(emptyList())
                    for (sym in symbols) {
                        if (sym is NavigatableSymbol) {
                            val navTargets = runCatching { sym.getNavigationTargets(project) }
                                .onFailure { providerErrors.add("getNavigationTargets: ${it.javaClass.simpleName}: ${it.message}") }
                                .getOrDefault(emptyList())
                            for (nt in navTargets) {
                                val serialized = serializeNavigationTarget(nt)
                                if (serialized != null) {
                                    val key = "${serialized["file"]}:${serialized["line"]}:${serialized["text"]}"
                                    if (seenKeys.add(key)) out.add(serialized)
                                }
                            }
                        }
                    }
                }
            }

            // 2. Legacy GotoDeclarationAction / GotoDeclarationHandler (used by Kotlin KmpBridgeNavigation).
            //    Skip for Apple source extensions where Kift uses ImplicitReferenceProvider (avoids NDK CIDR OCGotoDeclarationHandler).
            val isAppleSource = vf?.extension?.lowercase() in setOf("swift", "m", "mm", "h", "c", "cpp", "swiftinterface")
            if (out.isEmpty() && !isAppleSource) {
                val targets = runCatching {
                    com.intellij.openapi.progress.ProgressManager.getInstance().runProcess(
                        com.intellij.openapi.util.Computable {
                            GotoDeclarationAction.findAllTargetElements(project, editor, offset)
                        },
                        com.intellij.openapi.progress.EmptyProgressIndicator()
                    )
                }.getOrDefault(emptyArray())
                for (elem in targets) {
                    val serialized = serializePsiTarget(elem)
                    val key = "${serialized["file"]}:${serialized["line"]}:${serialized["text"]}"
                    if (seenKeys.add(key)) out.add(serialized)
                }
            }
            out
        }
        return mapOf(
            "source" to path.toString(),
            "offset" to offset,
            "targets" to mapped,
            "providerErrors" to providerErrors
        )
    }

    @Suppress("UnstableApiUsage")
    private fun serializeNavigationTarget(target: com.intellij.platform.backend.navigation.NavigationTarget): Map<String, Any?>? {
        val pres = runCatching { target.computePresentation() }.getOrNull()
        val req = runCatching { target.navigationRequest() }.getOrNull()
        if (req != null) {
            val vf = runCatching {
                req.javaClass.methods.firstOrNull { it.name == "getFile" && it.parameterCount == 0 }?.invoke(req) as? VirtualFile
            }.getOrNull()
            if (vf != null) {
                val offset = runCatching {
                    val marker = (req.javaClass.methods.firstOrNull { it.name == "getOffsetMarker" && it.parameterCount == 0 }?.invoke(req)
                        ?: req.javaClass.methods.firstOrNull { it.name == "getElementRangeMarker" && it.parameterCount == 0 }?.invoke(req)) as? RangeMarker
                    marker?.startOffset
                }.getOrNull()
                val line = if (offset != null) {
                    FileDocumentManager.getInstance().getDocument(vf)?.let { doc ->
                        doc.getLineNumber(offset.coerceIn(0, doc.textLength)) + 1
                    }
                } else {
                    null
                }
                return mapOf(
                    "file" to vf.path,
                    "line" to line,
                    "elementClass" to target.javaClass.simpleName,
                    "text" to pres?.presentableText?.take(160),
                    "location" to pres?.locationText
                )
            }
            val navigatable = runCatching {
                req.javaClass.methods.firstOrNull { it.name == "getNavigatable" && it.parameterCount == 0 }?.invoke(req)
            }.getOrNull()
            when (navigatable) {
                is PsiElement -> return serializePsiTarget(navigatable)
                is OpenFileDescriptor -> {
                    val doc = FileDocumentManager.getInstance().getDocument(navigatable.file)
                    val line = doc?.let { it.getLineNumber(navigatable.offset.coerceIn(0, it.textLength)) + 1 }
                    return mapOf(
                        "file" to navigatable.file.path,
                        "line" to line,
                        "elementClass" to target.javaClass.simpleName,
                        "text" to pres?.presentableText?.take(160),
                        "location" to pres?.locationText
                    )
                }
            }
        }
        return if (pres != null) {
            mapOf(
                "file" to null,
                "line" to null,
                "elementClass" to target.javaClass.simpleName,
                "reqClass" to req?.javaClass?.name,
                "text" to pres.presentableText.take(160),
                "location" to pres.locationText
            )
        } else {
            null
        }
    }

    private fun handleCallHierarchy(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val path = Path.of(body.requireStr("path")).toAbsolutePath().normalize()
        val needle = body.str("needle")
        val occurrence = body.intOrNull("occurrence") ?: 1
        val lineOpt = body.intOrNull("line")
        val colOpt = body.intOrNull("column")

        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            ?: throw IllegalArgumentException("VirtualFile not found: $path")
        val (editor, offset) = onEdt {
            val ed = FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, vf, 0), true)
                ?: throw IllegalStateException("Could not open text editor for $path")
            val off = resolveOffset(ed, needle, occurrence, lineOpt, colOpt)
            ed.caretModel.moveToOffset(off)
            ed to off
        }

        val result = ReadAction.compute<Map<String, Any?>, Throwable> {
            val vf = LocalFileSystem.getInstance().findFileByNioFile(path)!!
            val psiFile = PsiManager.getInstance(project).findFile(vf)!!
            val elem = psiFile.findElementAt(offset)
            val dataContext = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.EDITOR, editor)
                .add(CommonDataKeys.PSI_FILE, psiFile)
                .add(CommonDataKeys.PSI_ELEMENT, elem)
                .build()
            val provider = KmpCallHierarchyProvider()
            val target = provider.getTarget(dataContext)
            if (target == null) {
                mapOf("target" to null, "callers" to emptyList<Any>())
            } else {
                val browser = provider.createHierarchyBrowser(target)
                // Reflectively build caller tree elements via browser's CallerTreeStructure if available.
                val callers = extractCallerDescriptors(browser)
                mapOf(
                    "target" to serializePsiTarget(target),
                    "browserClass" to browser.javaClass.name,
                    "callers" to callers
                )
            }
        }
        return result
    }

    private fun extractCallerDescriptors(browser: Any): List<Map<String, Any?>> {
        val createTree = browser.javaClass.declaredMethods.firstOrNull {
            it.name == "createHierarchyTreeStructure" && it.parameterCount == 2
        } ?: return emptyList()
        createTree.isAccessible = true
        val element = runCatching {
            val getBase = browser.javaClass.methods.firstOrNull { it.name == "getHierarchyBase" && it.parameterCount == 0 }
            getBase?.invoke(browser)
        }.getOrNull() ?: return emptyList()
        val structure = runCatching {
            createTree.invoke(browser, CallHierarchyBrowserBase.getCallerType(), element)
        }.getOrNull() ?: return emptyList()
        val rootDesc = runCatching {
            structure.javaClass.methods.firstOrNull { it.name == "getRootElement" && it.parameterCount == 0 }?.invoke(structure)
        }.getOrNull() ?: return emptyList()
        val getChildren = structure.javaClass.methods.firstOrNull { it.name == "getChildElements" && it.parameterCount == 1 }
            ?: return emptyList()
        val children: Array<*> = (runCatching { getChildren.invoke(structure, rootDesc) }.getOrNull() as? Array<*>) ?: emptyArray<Any?>()
        return children.mapNotNull { child ->
            if (child == null) return@mapNotNull null
            val psi = runCatching {
                child.javaClass.methods.firstOrNull { it.name == "getPsiElement" && it.parameterCount == 0 }?.invoke(child) as? PsiElement
            }.getOrNull()
            mapOf(
                "text" to child.toString(),
                "file" to psi?.containingFile?.virtualFile?.path,
                "line" to psi?.let { psiLineOneBased(it) }
            )
        }
    }

    private fun handleLineMarkers(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val path = Path.of(body.requireStr("path")).toAbsolutePath().normalize()
        val markers = ReadAction.compute<List<Map<String, Any?>>, Throwable> {
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                ?: throw IllegalArgumentException("VirtualFile not found: $path")
            val psiFile = PsiManager.getInstance(project).findFile(vf)
                ?: throw IllegalStateException("PsiFile not found: $path")
            val leaves = PsiTreeUtil.collectElements(psiFile) { it.firstChild == null }.toMutableList()
            val out = mutableListOf<LineMarkerInfo<*>>()
            XcodeTestLineMarkerProvider().collectSlowLineMarkers(leaves, out)
            val doc = FileDocumentManager.getInstance().getDocument(vf)
            out.map { info ->
                val line = doc?.let { it.getLineNumber(info.startOffset) + 1 } ?: -1
                mapOf(
                    "line" to line,
                    "tooltip" to info.lineMarkerTooltip
                )
            }
        }
        return mapOf("path" to path.toString(), "markers" to markers)
    }

    private fun handlePreviewExportedApi(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val path = Path.of(body.requireStr("path")).toAbsolutePath().normalize()
        val needle = body.str("needle")
        val occurrence = body.intOrNull("occurrence") ?: 1

        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            ?: throw IllegalArgumentException("VirtualFile not found: $path")
        val (_, offset) = onEdt {
            val ed = FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, vf, 0), true)
                ?: throw IllegalStateException("Could not open text editor for $path")
            val off = resolveOffset(ed, needle, occurrence, body.intOrNull("line"), body.intOrNull("column"))
            ed.caretModel.moveToOffset(off)
            ed to off
        }

        val headers = KmpExportedApiFinder.discoverKmpHeaders(project)
        val resolved = ReadAction.compute<Map<String, Any?>, Throwable> {
            val vf = LocalFileSystem.getInstance().findFileByNioFile(path)!!
            val ktFile = PsiManager.getInstance(project).findFile(vf) as? KtFile
                ?: throw IllegalArgumentException("Expected Kotlin file at $path")
            val elem = ktFile.findElementAt(offset)
            val decl = PsiTreeUtil.getParentOfType(elem, KtDeclaration::class.java, false)
            val ownerName = when (decl) {
                is org.jetbrains.kotlin.psi.KtClassOrObject -> decl.name
                else -> PsiTreeUtil.getParentOfType(decl, org.jetbrains.kotlin.psi.KtClassOrObject::class.java, true)?.name
                    ?: (ktFile.name.removeSuffix(".kt") + "Kt")
            } ?: (ktFile.name.removeSuffix(".kt") + "Kt")
            val memberName = if (decl is org.jetbrains.kotlin.psi.KtClassOrObject) null else decl?.name

            val match = headers.firstNotNullOfOrNull { (headerFile, info) ->
                KmpExportedApiFinder.findInHeader(headerFile, info, ownerName, memberName)
            }
            mapOf(
                "discoveredHeaderCount" to headers.size,
                "ownerKotlinName" to ownerName,
                "memberName" to memberName,
                "matched" to (match != null),
                "frameworkName" to match?.frameworkName,
                "headerFile" to match?.headerFile?.toString(),
                "line" to match?.zeroBasedLine?.plus(1),
                "swiftNameHint" to match?.swiftNameHint,
                "objcSnippet" to match?.objcSnippet
            )
        }
        return resolved
    }

    // ---- Apple Device Explorer & Binary Plist ----

    private fun handleExplorerState(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        onEdt {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("Apple Device Explorer")
            tw?.show(null)
        }
        val devices = AppleDeviceService.getInstance().listDevicesBlocking()
        val targetDevice = body.str("deviceUdid")?.let { udid -> devices.firstOrNull { it.udid == udid } }
            ?: devices.firstOrNull { !it.isPhysical && it.isBooted }
            ?: devices.firstOrNull { !it.isPhysical }
        val apps = targetDevice?.let { AppleDeviceFileSystem.listInstalledApps(it).getOrDefault(emptyList()) }.orEmpty()
        return mapOf(
            "selectedDevice" to targetDevice?.let { mapOf("name" to it.name, "udid" to it.udid, "state" to it.state) },
            "appCount" to apps.size,
            "apps" to apps.filter { !it.isSystemApp }.map { a ->
                mapOf("bundleId" to a.bundleId, "displayName" to a.displayName, "dataContainer" to a.dataContainerPath?.toString())
            }
        )
    }

    private fun handleExplorerOpenPlist(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val bundleId = body.requireStr("bundleId")
        val relPath = body.requireStr("relativePath")
        val devices = AppleDeviceService.getInstance().listDevicesBlocking()
        val device = body.str("deviceUdid")?.let { udid -> devices.firstOrNull { it.udid == udid } }
            ?: devices.firstOrNull { !it.isPhysical && it.isBooted }
            ?: throw IllegalStateException("No booted simulator found.")
        val app = AppleDeviceFileSystem.listInstalledApps(device).getOrThrow()
            .firstOrNull { it.bundleId == bundleId }
            ?: throw IllegalStateException("App $bundleId not installed on ${device.name}.")

        val parentRel = relPath.substringBeforeLast('/', "")
        val fileName = relPath.substringAfterLast('/')
        val entry = AppleDeviceFileSystem.listDirectory(device, app, parentRel).getOrThrow()
            .firstOrNull { it.name == fileName }
            ?: throw IllegalStateException("Entry $relPath not found in $bundleId sandbox.")
        val localPath = AppleDeviceFileSystem.materializeToLocal(
            device, app, entry, Files.createTempDirectory("kift-e2e-plist-")
        ).getOrThrow()
        val isBinary = BinaryPlistDecoder.isBinaryPlist(localPath)
        val decodedXml = BinaryPlistDecoder.decodeToXml(localPath).getOrThrow()

        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(localPath)
            ?: throw IllegalStateException("VFS could not find $localPath")
        val editorClasses = onEdt {
            val editors = FileEditorManager.getInstance(project).openFile(vf, true)
            editors.map { it.javaClass.name }
        }
        return mapOf(
            "localPath" to localPath.toString(),
            "isBinaryPlist" to isBinary,
            "editorClasses" to editorClasses,
            "decodedXmlSnippet" to decodedXml.take(1200)
        )
    }

    // ---- Breakpoints, Real Debugger, Memory Layout ----

    private fun handleDebugBreakpoint(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val action = body.str("action") ?: "add"
        val bpManager = XDebuggerManager.getInstance(project).breakpointManager

        if (action == "clearAll") {
            onEdt {
                ApplicationManager.getApplication().runWriteAction {
                    bpManager.allBreakpoints.filterIsInstance<com.intellij.xdebugger.breakpoints.XLineBreakpoint<*>>()
                        .forEach { bpManager.removeBreakpoint(it) }
                }
            }
            return mapOf("cleared" to true)
        }

        val path = Path.of(body.requireStr("path")).toAbsolutePath().normalize()
        val lineOneBased = body.intOrNull("line") ?: run {
            val needle = body.requireStr("needle")
            val idx = Files.readAllLines(path).indexOfFirst { needle in it }
            if (idx < 0) throw IllegalArgumentException("Marker `$needle` not found in $path")
            idx + 1
        }
        val lineZero = lineOneBased - 1

        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            ?: throw IllegalArgumentException("VirtualFile not found: $path")
        val addedType = onEdt {
            val lineTypes = XDebuggerUtil.getInstance().lineBreakpointTypes
            val chosenType: XLineBreakpointType<*> = if (path.toString().endsWith(".kt")) {
                lineTypes.firstOrNull { it.id.contains("kotlin", ignoreCase = true) && it.canPutAt(vf, lineZero, project) }
                    ?: lineTypes.firstOrNull { it.canPutAt(vf, lineZero, project) }
                    ?: throw IllegalStateException("No XLineBreakpointType accepted $path:$lineOneBased")
            } else {
                lineTypes.firstOrNull { it is AppleLineBreakpointType }
                    ?: lineTypes.firstOrNull { it.canPutAt(vf, lineZero, project) }
                    ?: throw IllegalStateException("No AppleLineBreakpointType found for $path:$lineOneBased")
            }
            @Suppress("UNCHECKED_CAST")
            val typed = chosenType as XLineBreakpointType<com.intellij.xdebugger.breakpoints.XBreakpointProperties<*>>
            ApplicationManager.getApplication().runWriteAction {
                val props = typed.createBreakpointProperties(vf, lineZero)
                bpManager.addLineBreakpoint(typed, vf.url, lineZero, props)
            }
            chosenType.javaClass.name
        }
        return mapOf("path" to path.toString(), "line" to lineOneBased, "breakpointType" to addedType)
    }

    private fun handleDebugStart(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val configName = body.str("configName") ?: "KiftShowcase"
        val deviceUdid = body.str("deviceUdid")

        val runManager = RunManager.getInstance(project)
        val settings = runManager.allSettings.firstOrNull {
            it.configuration is XcodeAppRunConfiguration && it.name == configName
        } ?: runManager.allSettings.firstOrNull {
            it.configuration is XcodeAppRunConfiguration
        } ?: throw IllegalStateException("No XcodeAppRunConfiguration found (requested=$configName)")

        selectTargetDeviceIfNeeded(project, deviceUdid)

        onEdt {
            runManager.selectedConfiguration = settings
            ProgramRunnerUtil.executeConfiguration(settings, DefaultDebugExecutor.getDebugExecutorInstance())
        }
        return mapOf("started" to true, "configName" to settings.name)
    }

    private fun handleDebugState(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val session = XDebuggerManager.getInstance(project).currentSession
            ?: return mapOf("active" to false)
        val paused = session.isPaused
        val pos = session.currentPosition
        val frame = session.currentStackFrame
        val variables = if (paused && frame != null) collectFrameVariables(frame) else emptyList()

        val consoleText = onEdt {
            val console = session.consoleView
            extractConsoleText(console)
        }

        return mapOf(
            "active" to true,
            "sessionName" to session.sessionName,
            "paused" to paused,
            "stopped" to session.isStopped,
            "file" to pos?.file?.path,
            "line" to pos?.line?.plus(1),
            "processClass" to session.debugProcess.javaClass.name,
            "variables" to variables,
            "consoleText" to consoleText.takeLast(4000)
        )
    }

    private fun collectFrameVariables(frame: com.intellij.xdebugger.frame.XStackFrame): List<Map<String, Any?>> {
        val future = CompletableFuture<List<Map<String, Any?>>>()
        val collected = mutableListOf<XNamedValue>()
        val node = object : XCompositeNode {
            override fun addChildren(children: XValueChildrenList, last: Boolean) {
                for (i in 0 until children.size()) {
                    val v = children.getValue(i)
                    if (v is XNamedValue) collected.add(v)
                }
                if (last) {
                    future.complete(collected.map { readXValueSummary(it) })
                }
            }
            override fun tooManyChildren(remaining: Int) {
                future.complete(collected.map { readXValueSummary(it) })
            }
            override fun setAlreadySorted(alreadySorted: Boolean) {}
            override fun setErrorMessage(errorMessage: String) {
                future.complete(emptyList())
            }
            override fun setErrorMessage(errorMessage: String, link: com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink?) {
                future.complete(emptyList())
            }
            override fun setMessage(message: String, icon: Icon?, attributes: com.intellij.ui.SimpleTextAttributes, link: com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink?) {}
            override fun isObsolete(): Boolean = false
        }
        frame.computeChildren(node)
        return runCatching { future.get(10, TimeUnit.SECONDS) }.getOrDefault(emptyList())
    }

    private fun readXValueSummary(value: XNamedValue): Map<String, Any?> {
        val presFuture = CompletableFuture<Map<String, Any?>>()
        val node = object : com.intellij.xdebugger.frame.XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, valueText: String, hasChildren: Boolean) {
                presFuture.complete(mapOf("name" to value.name, "type" to type, "value" to valueText, "hasChildren" to hasChildren))
            }
            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
                val sb = StringBuilder()
                presentation.renderValue(object : XValuePresentation.XValueTextRenderer {
                    override fun renderValue(v: String) { sb.append(v) }
                    override fun renderStringValue(v: String) { sb.append("\"").append(v).append("\"") }
                    override fun renderNumericValue(v: String) { sb.append(v) }
                    override fun renderKeywordValue(v: String) { sb.append(v) }
                    override fun renderValue(v: String, key: com.intellij.openapi.editor.colors.TextAttributesKey) { sb.append(v) }
                    override fun renderStringValue(v: String, additionalSpecialCharsToHighlight: String?, maxLength: Int) { sb.append("\"").append(v).append("\"") }
                    override fun renderComment(comment: String) { sb.append(comment) }
                    override fun renderSpecialSymbol(symbol: String) { sb.append(symbol) }
                    override fun renderError(error: String) { sb.append(error) }
                })
                presFuture.complete(mapOf("name" to value.name, "type" to presentation.type, "value" to sb.toString(), "hasChildren" to hasChildren))
            }
            override fun setFullValueEvaluator(fullValueEvaluator: com.intellij.xdebugger.frame.XFullValueEvaluator) {}
            override fun isObsolete(): Boolean = false
        }
        value.computePresentation(node, com.intellij.xdebugger.frame.XValuePlace.TREE)
        return runCatching { presFuture.get(5, TimeUnit.SECONDS) }
            .getOrDefault(mapOf("name" to value.name, "type" to null, "value" to "<timeout>"))
    }

    private fun handleDebugMemoryLayout(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val expr = body.str("expression") ?: "snapshot"
        val openDialog = body.boolOrNull("openDialog") ?: false

        val session = XDebuggerManager.getInstance(project).currentSession
            ?: throw IllegalStateException("No active debug session.")
        val process = session.debugProcess as? LldbDapDebugProcess
            ?: throw IllegalStateException("Active debug process is not LldbDapDebugProcess: ${session.debugProcess.javaClass.name}")

        // Invoke internal `inspectKotlinMemoryLayout$kift` cleanly via reflection (zero production API changes).
        val inspectMethod = process.javaClass.declaredMethods.firstOrNull {
            it.name.startsWith("inspectKotlinMemoryLayout") &&
                !it.name.contains("lambda") &&
                it.parameterCount == 1 &&
                CompletableFuture::class.java.isAssignableFrom(it.returnType)
        } ?: throw IllegalStateException("inspectKotlinMemoryLayout method not found on LldbDapDebugProcess")
        inspectMethod.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val future = inspectMethod.invoke(process, expr) as CompletableFuture<Result<KotlinMemoryLayoutReport>>
        val report = future.get(20, TimeUnit.SECONDS).getOrThrow()

        if (openDialog) {
            onEdt {
                activeDialogRef.getAndSet(null)?.close(DialogWrapper.CANCEL_EXIT_CODE)
                val dlgClass = Class.forName("com.bennyhuo.kift.debug.KotlinMemoryLayoutDialog", true, process.javaClass.classLoader)
                val ctor = dlgClass.declaredConstructors.first { it.parameterCount == 4 }
                ctor.isAccessible = true
                val dlg = ctor.newInstance(project, process, expr, expr) as DialogWrapper
                dlg.isModal = false
                activeDialogRef.set(dlg)
                dlg.show()
            }
        }

        return mapOf(
            "qualifiedName" to report.qualifiedName,
            "superTypeName" to report.superTypeName,
            "totalSize" to report.totalSize,
            "headerSize" to report.headerSize,
            "payloadSize" to report.payloadSize,
            "paddingSize" to report.paddingSize,
            "hasExtraObjectData" to report.hasExtraObjectData,
            "associatedObjC" to report.associatedObjC?.let {
                mapOf("className" to it.className, "address" to it.address, "description" to it.description, "ivarCount" to it.ivars.size)
            },
            "containerStats" to report.containerStats?.let {
                mapOf("kind" to it.kind, "usedCount" to it.usedCount, "capacity" to it.capacity, "wastedBytes" to it.wastedBytes)
            },
            "segmentCount" to report.segments.size
        )
    }

    private fun handleDebugResume(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val session = XDebuggerManager.getInstance(project).currentSession
            ?: throw IllegalStateException("No active debug session to resume.")
        onEdt {
            session.resume()
        }
        return mapOf("resumed" to true, "sessionName" to session.sessionName)
    }

    private fun handleDebugStop(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val session = XDebuggerManager.getInstance(project).currentSession
        onEdt {
            activeDialogRef.getAndSet(null)?.close(DialogWrapper.CANCEL_EXIT_CODE)
            session?.stop()
        }
        return mapOf("stopped" to (session != null))
    }

    // ---- XCTest Run via SMTRunner ----

    private fun handleTestRun(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val testPlan = body.str("testPlan")
        val onlyTesting = body.str("onlyTesting")
        val deviceUdid = body.str("deviceUdid")
        val timeoutSec = (body.intOrNull("timeoutSec") ?: 180).toLong()

        val runManager = RunManager.getInstance(project)
        val settings = runManager.allSettings.firstOrNull {
            it.configuration is XcodeTestRunConfiguration
        } ?: throw IllegalStateException("No XcodeTestRunConfiguration found in RunManager.")

        val cfg = settings.configuration as XcodeTestRunConfiguration
        if (testPlan != null) cfg.testPlan = testPlan
        if (onlyTesting != null) cfg.onlyTesting = onlyTesting

        selectTargetDeviceIfNeeded(project, deviceUdid)

        val beforeDescriptors = onEdt {
            RunContentManager.getInstance(project).allDescriptors.toSet()
        }

        onEdt {
            runManager.selectedConfiguration = settings
            ProgramRunnerUtil.executeConfiguration(settings, DefaultRunExecutor.getRunExecutorInstance())
        }

        // Wait for the new RunContentDescriptor and process termination.
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        var newDesc: com.intellij.execution.ui.RunContentDescriptor? = null
        while (System.currentTimeMillis() < deadline) {
            val current = onEdt { RunContentManager.getInstance(project).allDescriptors }
            val candidate = current.firstOrNull { it !in beforeDescriptors }
            if (candidate != null) {
                newDesc = candidate
                val ph = candidate.processHandler
                if (ph != null && ph.isProcessTerminated) break
            }
            Thread.sleep(500L)
        }
        val desc = newDesc ?: throw IllegalStateException("Timed out waiting for XcodeTestRunConfiguration to start.")
        val ph = desc.processHandler
        if (ph != null && !ph.isProcessTerminated) {
            throw IllegalStateException("Timed out waiting for XCTest run to finish after ${timeoutSec}s.")
        }

        // Allow SMTRunner EDT flush.
        Thread.sleep(500L)

        val tests = onEdt {
            val smConsole = desc.executionConsole as? SMTRunnerConsoleView
            val rootProxy = smConsole?.resultsViewer?.testsRootNode as? SMTestProxy.SMRootTestProxy
            val leaves = mutableListOf<Map<String, Any?>>()
            fun walk(proxy: SMTestProxy) {
                if (proxy.isLeaf) {
                    leaves.add(
                        mapOf(
                            "name" to proxy.name,
                            "passed" to proxy.isPassed,
                            "defect" to proxy.isDefect,
                            "ignored" to proxy.isIgnored,
                            "locationUrl" to proxy.locationUrl
                        )
                    )
                } else {
                    for (child in proxy.children) walk(child)
                }
            }
            if (rootProxy != null) walk(rootProxy)
            leaves
        }

        return mapOf(
            "configName" to settings.name,
            "exitCode" to ph?.exitCode,
            "passedCount" to tests.count { it["passed"] == true },
            "failedCount" to tests.count { it["defect"] == true },
            "tests" to tests
        )
    }

    // ---- Offscreen HiDPI Swing Screenshot Capture (Zero Focus Stealing, Zero macOS Permissions) ----

    private fun handleUiCapture(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val target = body.str("target") ?: "ideFrame"
        val outputPath = Path.of(body.requireStr("outputPath")).toAbsolutePath().normalize()
        val scale = (body.intOrNull("scale") ?: 2).coerceIn(1, 3)
        Files.createDirectories(outputPath.parent)

        // Small pause if requested so async UI updates settle.
        val delayMs = (body.intOrNull("delayMs") ?: 250).toLong()
        if (delayMs > 0) Thread.sleep(delayMs)

        return onEdt {
            val comp: Component = when {
                target == "ideFrame" -> {
                    WindowManager.getInstance().getFrame(project)
                        ?: throw IllegalStateException("IDE frame not available.")
                }
                target == "activeDialog" -> {
                    val dlg = activeDialogRef.get()?.window
                        ?: Window.getWindows().lastOrNull { it is JDialog && it.isShowing }
                        ?: throw IllegalStateException("No active dialog window found.")
                    dlg
                }
                target.startsWith("toolWindow:") -> {
                    val twId = target.removePrefix("toolWindow:")
                    val tw = ToolWindowManager.getInstance(project).getToolWindow(twId)
                        ?: throw IllegalStateException("ToolWindow `$twId` not found.")
                    tw.show(null)
                    tw.component
                }
                else -> throw IllegalArgumentException("Unsupported capture target: $target")
            }

            if (comp.width <= 0 || comp.height <= 0) {
                val pref = comp.preferredSize ?: Dimension(900, 620)
                comp.setSize(pref.width.coerceAtLeast(600), pref.height.coerceAtLeast(400))
                comp.doLayout()
            }

            val w = comp.width.coerceAtLeast(1)
            val h = comp.height.coerceAtLeast(1)
            val image = BufferedImage(w * scale, h * scale, BufferedImage.TYPE_INT_ARGB)
            val g2 = image.createGraphics()
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB)
                g2.scale(scale.toDouble(), scale.toDouble())
                if (comp is Window) {
                    comp.paintAll(g2)
                } else {
                    comp.paint(g2)
                }
            } finally {
                g2.dispose()
            }
            ImageIO.write(image, "PNG", outputPath.toFile())
            mapOf(
                "path" to outputPath.toString(),
                "width" to image.width,
                "height" to image.height,
                "target" to target
            )
        }
    }

    private fun handleUiPrepareCapture(body: JsonObject): Map<String, Any?> {
        val project = resolveProject(body)
        val width = body.intOrNull("width")
        val height = body.intOrNull("height")
        val expandToolWindow = body.str("expandToolWindow")
        val maxDepth = (body.intOrNull("maxDepth") ?: 2).coerceIn(1, 5)
        val expandNames = body.getAsJsonArray("expandNames")?.map { it.asString }?.toSet().orEmpty()
        val showPassedTests = body.boolOrNull("showPassedTests") ?: false
        val hideToolWindows = body.getAsJsonArray("hideToolWindows")?.map { it.asString }.orEmpty()

        return onEdt {
            val frame = WindowManager.getInstance().getFrame(project)
            if (frame != null && width != null && height != null) {
                frame.setSize(width, height)
                frame.validate()
            }

            // Dismiss any visible notification balloons for crisp screenshots.
            runCatching {
                com.intellij.notification.NotificationsManager.getNotificationsManager()
                val balloonMgr = com.intellij.openapi.wm.WindowManager.getInstance().getIdeFrame(project)?.balloonLayout
                balloonMgr?.javaClass?.methods?.firstOrNull { it.name == "closeAll" && it.parameterCount == 0 }
                    ?.invoke(balloonMgr)
            }

            val twm = ToolWindowManager.getInstance(project)
            for (hideId in hideToolWindows) {
                twm.getToolWindow(hideId)?.hide(null)
            }

            var expandedRows = 0
            if (!expandToolWindow.isNullOrBlank()) {
                val tw = twm.getToolWindow(expandToolWindow)
                if (tw != null) {
                    tw.show(null)
                    if (showPassedTests && expandToolWindow == "Run") {
                        enableShowPassedInRunToolWindow(project)
                    }
                    val trees = collectJTrees(tw.component)
                    for (tree in trees) {
                        expandedRows += if (expandNames.isNotEmpty()) {
                            expandTreeMatchingNames(tree, expandNames)
                        } else {
                            expandTreeToDepth(tree, maxDepth)
                        }
                    }
                }
            }
            mapOf("prepared" to true, "expandedRows" to expandedRows)
        }
    }

    private fun enableShowPassedInRunToolWindow(project: Project) {
        val descriptors = RunContentManager.getInstance(project).allDescriptors
        for (desc in descriptors) {
            val sm = desc.executionConsole as? SMTRunnerConsoleView ?: continue
            val props = sm.properties
            runCatching {
                com.intellij.execution.testframework.TestConsoleProperties.HIDE_PASSED_TESTS.set(props, false)
            }
            runCatching {
                val viewer = sm.resultsViewer
                viewer.javaClass.methods.firstOrNull { it.name == "updateStatus" && it.parameterCount == 0 }?.invoke(viewer)
                val treeView = viewer.treeView
                if (treeView != null) {
                    expandTreeToDepth(treeView, 4)
                }
            }
        }
    }

    private fun collectJTrees(root: Component): List<javax.swing.JTree> {
        val out = ArrayList<javax.swing.JTree>()
        fun walk(c: Component) {
            if (c is javax.swing.JTree) out.add(c)
            if (c is java.awt.Container) {
                for (child in c.components) walk(child)
            }
        }
        walk(root)
        return out
    }

    private fun expandTreeMatchingNames(tree: javax.swing.JTree, names: Set<String>): Int {
        var expanded = 0
        var row = 0
        while (row < tree.rowCount && expanded < 20) {
            val path = tree.getPathForRow(row)
            val label = path?.lastPathComponent?.toString().orEmpty()
            if (names.any { name -> label == name || label.startsWith("$name ") || label.startsWith("$name:") || label.startsWith("$name =") }) {
                if (!tree.isExpanded(row)) {
                    runCatching { tree.expandRow(row) }
                    expanded++
                }
            }
            row++
        }
        return expanded
    }

    private fun expandTreeToDepth(tree: javax.swing.JTree, maxDepth: Int): Int {
        var expanded = 0
        repeat(maxDepth) {
            var row = 0
            while (row < tree.rowCount && expanded < 40) {
                val path = tree.getPathForRow(row)
                if (path != null && path.pathCount <= maxDepth + 1 && !tree.isExpanded(row)) {
                    runCatching { tree.expandRow(row) }
                    expanded++
                }
                row++
            }
        }
        return expanded
    }

    private fun handleCloseDialog(): Map<String, Any?> {
        onEdt {
            activeDialogRef.getAndSet(null)?.close(DialogWrapper.CANCEL_EXIT_CODE)
        }
        return mapOf("closed" to true)
    }

    private fun handleDismissModals(): Map<String, Any?> {
        val dismissed = mutableListOf<String>()
        val ownWindow = activeDialogRef.get()?.window
        onEdtAnyModality {
            for (win in Window.getWindows()) {
                if (win !is JDialog || !win.isShowing || win === ownWindow) continue
                val title = win.title.orEmpty().ifBlank { win.javaClass.simpleName }
                val wrapper = runCatching { DialogWrapper.findInstance(win.rootPane) }.getOrNull()
                if (wrapper != null) {
                    runCatching { wrapper.close(DialogWrapper.CANCEL_EXIT_CODE) }
                } else {
                    runCatching { win.dispose() }
                }
                dismissed.add(title)
            }
        }
        return mapOf("dismissed" to dismissed)
    }

    private fun handleShutdown(): Map<String, Any?> {
        ApplicationManager.getApplication().invokeLater {
            ApplicationManager.getApplication().exit(true, true, false)
        }
        return mapOf("shuttingDown" to true)
    }

    // ---- Utilities ----

    private fun selectTargetDeviceIfNeeded(project: Project, deviceUdid: String?) {
        val devices = AppleDeviceService.getInstance().listDevicesBlocking()
        val chosen = if (!deviceUdid.isNullOrBlank()) {
            devices.firstOrNull { it.udid == deviceUdid }
        } else {
            devices.firstOrNull { !it.isPhysical && it.isBooted }
                ?: devices.firstOrNull { !it.isPhysical }
        } ?: return

        onEdt {
            val targetManager = ExecutionTargetManager.getInstance(project)
            ExecutionTargetManager.update(project)
            val match = targetManager.getTargetsFor(RunManager.getInstance(project).selectedConfiguration?.configuration)
                .filterIsInstance<AppleExecutionTarget.DeviceTarget>()
                .firstOrNull { it.device.udid == chosen.udid }
                ?: AppleExecutionTarget.DeviceTarget(chosen)
            targetManager.activeTarget = match
        }
    }

    private fun extractConsoleText(console: Any?): String {
        if (console == null) return ""
        if (console is AppleConsoleView) {
            // Read inner ConsoleViewImpl editor document text.
            val innerField = console.javaClass.declaredFields.firstOrNull { it.name == "innerConsole" }
            if (innerField != null) {
                innerField.isAccessible = true
                return extractConsoleText(innerField.get(console))
            }
        }
        val getEditor = console.javaClass.methods.firstOrNull { it.name == "getEditor" && it.parameterCount == 0 }
        val editor = runCatching { getEditor?.invoke(console) as? Editor }.getOrNull()
        return editor?.document?.text.orEmpty()
    }

    private fun resolveOffset(
        editor: Editor,
        needle: String?,
        occurrence: Int,
        lineOpt: Int?,
        colOpt: Int?
    ): Int {
        val doc = editor.document
        if (!needle.isNullOrEmpty()) {
            val text = doc.text
            var searchFrom = 0
            var found = -1
            repeat(occurrence.coerceAtLeast(1)) {
                found = text.indexOf(needle, searchFrom)
                if (found < 0) throw IllegalArgumentException("Needle `$needle` (occurrence #$occurrence) not found.")
                searchFrom = found + 1
            }
            return found + (needle.length / 2).coerceAtMost(needle.length - 1)
        }
        val line = ((lineOpt ?: 1) - 1).coerceIn(0, (doc.lineCount - 1).coerceAtLeast(0))
        val col = ((colOpt ?: 1) - 1).coerceAtLeast(0)
        return (doc.getLineStartOffset(line) + col).coerceAtMost(doc.textLength)
    }

    private fun serializePsiTarget(elem: PsiElement): Map<String, Any?> {
        val file = elem.containingFile?.virtualFile?.path
        val line = psiLineOneBased(elem)
        return mapOf(
            "file" to file,
            "line" to line,
            "elementClass" to elem.javaClass.simpleName,
            "text" to elem.text?.lines()?.firstOrNull()?.take(160)
        )
    }

    private fun psiLineOneBased(elem: PsiElement): Int? {
        val vf = elem.containingFile?.virtualFile ?: return null
        val doc = FileDocumentManager.getInstance().getDocument(vf) ?: return null
        val off = elem.textOffset.coerceIn(0, doc.textLength)
        return doc.getLineNumber(off) + 1
    }

    private fun <T> onEdt(block: () -> T): T = onEdtWithModality(ModalityState.nonModal(), block)

    private fun <T> onEdtAnyModality(block: () -> T): T = onEdtWithModality(ModalityState.any(), block)

    private fun <T> onEdtWithModality(modality: ModalityState, block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        val future = CompletableFuture<T>()
        ApplicationManager.getApplication().invokeLater({
            try {
                future.complete(block())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }, modality)
        return future.get(60, TimeUnit.SECONDS)
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.requireStr(key: String): String =
        str(key)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing required field: $key")

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asInt

    private fun JsonObject.boolOrNull(key: String): Boolean? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean
}
