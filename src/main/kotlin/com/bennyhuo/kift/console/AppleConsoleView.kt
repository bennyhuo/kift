package com.bennyhuo.kift.console

import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Font
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/**
 * Optional capability implemented by Apple process handlers that also emit structured
 * [AppleLogEntry] records (such as Simulator Unified Logging `log stream --style ndjson`).
 */
interface AppleLogSourceProcessHandler {
    fun addStructuredLogListener(listener: (AppleLogEntry) -> Unit)
    fun removeStructuredLogListener(listener: (AppleLogEntry) -> Unit)
}

/**
 * Unified Xcode 15+-style console shared across Run and Debug sessions for iOS apps.
 *
 * Features live metadata visibility toggles (Timestamp, Process, PID:TID, Level, Subsystem/Category,
 * Library, Source, Hide Apple System Logs) with instant in-place re-rendering, include/`-exclude`
 * and field-aware filtering, color-coded levels, and clickable `file:line` source navigation.
 */
class AppleConsoleView(private val project: Project) : ConsoleView {
    private data class LevelChoice(val label: String, val minLevel: AppleLogLevel?) {
        override fun toString(): String = label
    }

    private val innerConsole: ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
    private val sequenceGen = AtomicLong(0L)
    private val deduplicator = AppleLogDeduplicator()
    private val disposed = AtomicBoolean(false)

    private val bufferLock = Any()
    private val buffer = ArrayDeque<AppleLogEntry>(256)
    private val pendingRender = ArrayDeque<AppleLogEntry>(64)
    private val renderScheduled = AtomicBoolean(false)

    private val streamLock = Any()
    private val stdoutBuffer = StringBuilder()
    private val stderrBuffer = StringBuilder()
    private val systemBuffer = StringBuilder()
    private val partialFlushFuture = AtomicReference<ScheduledFuture<*>?>()

    @Volatile
    private var settings: AppleConsoleSettings = AppleConsoleSettings.load()

    @Volatile
    private var filter: AppleLogFilter = AppleLogFilter()

    private val attachedStructuredSource = AtomicReference<AppleLogSourceProcessHandler?>()
    private val structuredListener: (AppleLogEntry) -> Unit = { entry -> appendEntry(entry) }

    private val searchField = SearchTextField(true).apply {
        textEditor.emptyText.text = "Filter logs (text, -exclude, subsystem:name)"
    }
    private val levelCombo = ComboBox(LEVEL_CHOICES).apply {
        toolTipText = "Minimum log level"
    }
    private val filterDebounceTimer = Timer(FILTER_DEBOUNCE_MS) {
        updateFilter(query = searchField.text)
    }.apply {
        isRepeats = false
    }

    private val rootPanel: JPanel = JPanel(BorderLayout())

    init {
        Disposer.register(this, innerConsole)

        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                filterDebounceTimer.restart()
            }
        })
        levelCombo.addActionListener {
            val selected = levelCombo.selectedItem as? LevelChoice
            updateFilter(minLevel = selected?.minLevel, updateMinLevel = true)
        }

        val optionsGroup = buildMetadataOptionsGroup()
        val toolbarGroup = DefaultActionGroup().apply { add(optionsGroup) }
        val optionsToolbar = ActionManager.getInstance()
            .createActionToolbar("KiftAppleConsoleOptions", toolbarGroup, true)
        optionsToolbar.targetComponent = rootPanel

        val rightControls = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply {
            isOpaque = false
            add(levelCombo)
            add(optionsToolbar.component)
        }

        val headerBar = JPanel(BorderLayout(6, 0)).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLineBottom(JBColor.border()),
                JBUI.Borders.empty(2, 6)
            )
            add(searchField, BorderLayout.CENTER)
            add(rightControls, BorderLayout.EAST)
        }

        rootPanel.add(headerBar, BorderLayout.NORTH)
        rootPanel.add(innerConsole.component, BorderLayout.CENTER)
    }

    override fun getComponent(): JComponent = rootPanel

    override fun getPreferredFocusableComponent(): JComponent = innerConsole.preferredFocusableComponent

    override fun print(text: String, contentType: ConsoleViewContentType) {
        if (disposed.get() || text.isEmpty()) return
        when (contentType) {
            ConsoleViewContentType.ERROR_OUTPUT -> acceptRawChunk(text, isError = true, isSystem = false)
            ConsoleViewContentType.SYSTEM_OUTPUT -> acceptRawChunk(text, isError = false, isSystem = true)
            else -> acceptRawChunk(text, isError = false, isSystem = false)
        }
    }

    fun appendEntry(entry: AppleLogEntry) {
        if (disposed.get()) return
        if (deduplicator.shouldDrop(entry)) return

        val numbered = if (entry.sequence == 0L) {
            entry.copy(sequence = sequenceGen.incrementAndGet())
        } else {
            entry
        }

        val shouldDisplay: Boolean
        synchronized(bufferLock) {
            if (buffer.size >= MAX_BUFFERED_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(numbered)
            shouldDisplay = filter.matches(numbered, settings)
            if (shouldDisplay) {
                pendingRender.addLast(numbered)
            }
        }

        if (shouldDisplay && renderScheduled.compareAndSet(false, true)) {
            ApplicationManager.getApplication().invokeLater {
                drainPendingRender()
            }
        }
    }

    override fun attachToProcess(processHandler: ProcessHandler) {
        detachStructuredSource()
        processHandler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                val text = event.text ?: return
                when (outputType) {
                    ProcessOutputTypes.STDERR -> acceptRawChunk(text, isError = true, isSystem = false)
                    ProcessOutputTypes.SYSTEM -> acceptRawChunk(text, isError = false, isSystem = true)
                    else -> acceptRawChunk(text, isError = false, isSystem = false)
                }
            }

            override fun processWillTerminate(event: ProcessEvent, willBeDestroyed: Boolean) {
                flushAllPartialLines()
            }

            override fun processTerminated(event: ProcessEvent) {
                flushAllPartialLines()
            }
        }, this)

        if (processHandler is AppleLogSourceProcessHandler) {
            attachedStructuredSource.set(processHandler)
            processHandler.addStructuredLogListener(structuredListener)
        }
    }

    override fun clear() {
        synchronized(bufferLock) {
            buffer.clear()
            pendingRender.clear()
        }
        synchronized(streamLock) {
            stdoutBuffer.clear()
            stderrBuffer.clear()
            systemBuffer.clear()
        }
        deduplicator.clear()
        innerConsole.clear()
    }

    override fun scrollTo(offset: Int) = innerConsole.scrollTo(offset)

    override fun setOutputPaused(value: Boolean) {
        innerConsole.isOutputPaused = value
    }

    override fun isOutputPaused(): Boolean = innerConsole.isOutputPaused

    override fun hasDeferredOutput(): Boolean = innerConsole.hasDeferredOutput()

    override fun performWhenNoDeferredOutput(runnable: Runnable) =
        innerConsole.performWhenNoDeferredOutput(runnable)

    override fun setHelpId(helpId: String) = innerConsole.setHelpId(helpId)

    override fun addMessageFilter(filter: Filter) = innerConsole.addMessageFilter(filter)

    override fun printHyperlink(hyperlinkText: String, info: HyperlinkInfo?) =
        innerConsole.printHyperlink(hyperlinkText, info)

    override fun getContentSize(): Int = innerConsole.contentSize

    override fun canPause(): Boolean = innerConsole.canPause()

    override fun createConsoleActions(): Array<AnAction> = innerConsole.createConsoleActions()

    override fun allowHeavyFilters() = innerConsole.allowHeavyFilters()

    override fun dispose() {
        disposed.set(true)
        filterDebounceTimer.stop()
        partialFlushFuture.getAndSet(null)?.cancel(false)
        detachStructuredSource()
    }

    private fun detachStructuredSource() {
        attachedStructuredSource.getAndSet(null)?.removeStructuredLogListener(structuredListener)
    }

    private fun acceptRawChunk(chunk: String, isError: Boolean, isSystem: Boolean) {
        val completedLines = ArrayList<String>()
        var hasPartial = false
        synchronized(streamLock) {
            val target = when {
                isSystem -> systemBuffer
                isError -> stderrBuffer
                else -> stdoutBuffer
            }
            target.append(chunk)
            var idx = target.indexOf("\n")
            while (idx >= 0) {
                completedLines.add(target.substring(0, idx))
                target.delete(0, idx + 1)
                idx = target.indexOf("\n")
            }
            hasPartial = target.isNotEmpty()
        }

        for (line in completedLines) {
            if (line.isEmpty() && !isSystem) continue
            val entry = AppleLogParser.parseStdioLine(
                rawLine = line,
                isErrorStream = isError,
                isSystem = isSystem,
                sequence = sequenceGen.incrementAndGet()
            )
            appendEntry(entry)
        }

        if (hasPartial) {
            schedulePartialFlush()
        }
    }

    private fun schedulePartialFlush() {
        if (disposed.get()) return
        partialFlushFuture.getAndSet(null)?.cancel(false)
        val future = AppExecutorUtil.getAppScheduledExecutorService().schedule(
            ::flushAllPartialLines,
            PARTIAL_LINE_FLUSH_MS,
            TimeUnit.MILLISECONDS
        )
        partialFlushFuture.set(future)
    }

    private fun flushAllPartialLines() {
        if (disposed.get()) return
        val pending = ArrayList<Triple<String, Boolean, Boolean>>()
        synchronized(streamLock) {
            if (stdoutBuffer.isNotEmpty()) {
                pending.add(Triple(stdoutBuffer.toString(), false, false))
                stdoutBuffer.clear()
            }
            if (stderrBuffer.isNotEmpty()) {
                pending.add(Triple(stderrBuffer.toString(), true, false))
                stderrBuffer.clear()
            }
            if (systemBuffer.isNotEmpty()) {
                pending.add(Triple(systemBuffer.toString(), false, true))
                systemBuffer.clear()
            }
        }
        for ((line, isError, isSystem) in pending) {
            val entry = AppleLogParser.parseStdioLine(
                rawLine = line,
                isErrorStream = isError,
                isSystem = isSystem,
                sequence = sequenceGen.incrementAndGet()
            )
            appendEntry(entry)
        }
    }

    private fun drainPendingRender() {
        renderScheduled.set(false)
        if (disposed.get() || project.isDisposed) return

        val batch: List<AppleLogEntry>
        val currentSettings: AppleConsoleSettings
        val currentFilter: AppleLogFilter
        synchronized(bufferLock) {
            if (pendingRender.isEmpty()) return
            batch = ArrayList(pendingRender)
            pendingRender.clear()
            currentSettings = settings
            currentFilter = filter
        }

        for (entry in batch) {
            if (currentFilter.matches(entry, currentSettings)) {
                renderEntry(entry, currentSettings)
            }
        }
    }

    private fun updateSettings(transform: (AppleConsoleSettings) -> AppleConsoleSettings) {
        val updated = transform(settings)
        if (updated == settings) return
        settings = updated
        updated.save()
        rerender()
    }

    private fun updateFilter(
        minLevel: AppleLogLevel? = filter.minLevel,
        updateMinLevel: Boolean = false,
        query: String = filter.query
    ) {
        val next = AppleLogFilter(
            minLevel = if (updateMinLevel) minLevel else filter.minLevel,
            query = query
        )
        if (next == filter) return
        filter = next
        rerender()
    }

    private fun rerender() {
        if (disposed.get() || project.isDisposed) return
        val app = ApplicationManager.getApplication()
        if (!app.isDispatchThread) {
            app.invokeLater { rerender() }
            return
        }

        val snapshot: List<AppleLogEntry>
        val currentSettings: AppleConsoleSettings
        val currentFilter: AppleLogFilter
        synchronized(bufferLock) {
            pendingRender.clear()
            snapshot = ArrayList(buffer)
            currentSettings = settings
            currentFilter = filter
        }

        innerConsole.clear()
        for (entry in snapshot) {
            if (currentFilter.matches(entry, currentSettings)) {
                renderEntry(entry, currentSettings)
            }
        }
        innerConsole.requestScrollingToEnd()
    }

    private fun renderEntry(entry: AppleLogEntry, currentSettings: AppleConsoleSettings) {
        val segments = AppleLogFormatter.format(entry, currentSettings)
        for (seg in segments) {
            if (seg.sourceLink != null) {
                val src = seg.sourceLink
                innerConsole.printHyperlink(seg.text) { targetProject ->
                    openSourceLocation(targetProject, src.fileName, src.line)
                }
            } else {
                innerConsole.print(seg.text, contentTypeFor(seg.style))
            }
        }
    }

    private fun buildMetadataOptionsGroup(): DefaultActionGroup {
        val group = DefaultActionGroup("Console Display Options", true)
        group.templatePresentation.icon = AllIcons.General.GearPlain
        group.templatePresentation.description = "Configure displayed log metadata (Timestamp, Process, PID/TID, Level, Subsystem, Source)"

        for (mode in AppleTimestampMode.entries) {
            group.add(object : ToggleAction("Timestamp: ${mode.label}") {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = settings.timestampMode == mode
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state) updateSettings { it.copy(timestampMode = mode) }
                }
            })
        }
        group.add(Separator.getInstance())
        group.add(settingToggle("Show Process Name", { it.showProcess }) { s, v -> s.copy(showProcess = v) })
        group.add(settingToggle("Show PID : TID", { it.showPidTid }) { s, v -> s.copy(showPidTid = v) })
        group.add(settingToggle("Show Log Level", { it.showLevel }) { s, v -> s.copy(showLevel = v) })
        group.add(settingToggle("Show Subsystem & Category", { it.showSubsystemCategory }) { s, v -> s.copy(showSubsystemCategory = v) })
        group.add(settingToggle("Show Library (Sender)", { it.showLibrary }) { s, v -> s.copy(showLibrary = v) })
        group.add(settingToggle("Show Source (File:Line)", { it.showSource }) { s, v -> s.copy(showSource = v) })
        group.add(settingToggle("Show Source Symbol", { it.showSourceSymbol }) { s, v -> s.copy(showSourceSymbol = v) })
        group.add(Separator.getInstance())
        group.add(settingToggle("Hide Apple System Logs (com.apple.*)", { it.hideAppleSystemLogs }) { s, v -> s.copy(hideAppleSystemLogs = v) })
        return group
    }

    private fun settingToggle(
        title: String,
        getter: (AppleConsoleSettings) -> Boolean,
        setter: (AppleConsoleSettings, Boolean) -> AppleConsoleSettings
    ): ToggleAction = object : ToggleAction(title) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent): Boolean = getter(settings)
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            updateSettings { setter(it, state) }
        }
    }

    companion object {
        private const val MAX_BUFFERED_ENTRIES = 10_000
        private const val FILTER_DEBOUNCE_MS = 120
        private const val PARTIAL_LINE_FLUSH_MS = 80L

        private val LEVEL_CHOICES = arrayOf(
            LevelChoice("All Levels", null),
            LevelChoice("Debug+", AppleLogLevel.DEBUG),
            LevelChoice("Info+", AppleLogLevel.INFO),
            LevelChoice("Default+", AppleLogLevel.DEFAULT),
            LevelChoice("Warning+", AppleLogLevel.WARNING),
            LevelChoice("Error+", AppleLogLevel.ERROR),
            LevelChoice("Fault", AppleLogLevel.FAULT)
        )

        private val TYPE_META_DIM = ConsoleViewContentType(
            "KIFT_APPLE_META_DIM",
            TextAttributes(JBColor(Color(0x6E7781), Color(0x8B949E)), null, null, null, Font.PLAIN)
        )
        private val TYPE_LEVEL_DEBUG = ConsoleViewContentType(
            "KIFT_APPLE_LEVEL_DEBUG",
            TextAttributes(JBColor(Color(0x6E7781), Color(0x8B949E)), null, null, null, Font.BOLD)
        )
        private val TYPE_LEVEL_INFO = ConsoleViewContentType(
            "KIFT_APPLE_LEVEL_INFO",
            TextAttributes(JBColor(Color(0x0969DA), Color(0x58A6FF)), null, null, null, Font.BOLD)
        )
        private val TYPE_LEVEL_WARNING = ConsoleViewContentType(
            "KIFT_APPLE_LEVEL_WARNING",
            TextAttributes(JBColor(Color(0x9A6700), Color(0xE3B341)), null, null, null, Font.BOLD)
        )
        private val TYPE_LEVEL_ERROR = ConsoleViewContentType(
            "KIFT_APPLE_LEVEL_ERROR",
            TextAttributes(JBColor(Color(0xCF222E), Color(0xF85149)), null, null, null, Font.BOLD)
        )
        private val TYPE_LEVEL_FAULT = ConsoleViewContentType(
            "KIFT_APPLE_LEVEL_FAULT",
            TextAttributes(JBColor(Color(0xA40E26), Color(0xFF6B6B)), null, null, null, Font.BOLD)
        )
        private val TYPE_SUBSYSTEM = ConsoleViewContentType(
            "KIFT_APPLE_SUBSYSTEM",
            TextAttributes(JBColor(Color(0x6639BA), Color(0xBC8CFF)), null, null, null, Font.PLAIN)
        )
        private val TYPE_MESSAGE_WARNING = ConsoleViewContentType(
            "KIFT_APPLE_MSG_WARNING",
            TextAttributes(JBColor(Color(0x9A6700), Color(0xE3B341)), null, null, null, Font.PLAIN)
        )

        private fun contentTypeFor(style: AppleLogFormatter.SegmentStyle): ConsoleViewContentType = when (style) {
            AppleLogFormatter.SegmentStyle.META_DIM,
            AppleLogFormatter.SegmentStyle.MESSAGE_DEBUG -> TYPE_META_DIM
            AppleLogFormatter.SegmentStyle.LEVEL_DEBUG -> TYPE_LEVEL_DEBUG
            AppleLogFormatter.SegmentStyle.LEVEL_INFO -> TYPE_LEVEL_INFO
            AppleLogFormatter.SegmentStyle.LEVEL_DEFAULT,
            AppleLogFormatter.SegmentStyle.MESSAGE_NORMAL,
            AppleLogFormatter.SegmentStyle.SOURCE_LINK -> ConsoleViewContentType.NORMAL_OUTPUT
            AppleLogFormatter.SegmentStyle.LEVEL_WARNING -> TYPE_LEVEL_WARNING
            AppleLogFormatter.SegmentStyle.MESSAGE_WARNING -> TYPE_MESSAGE_WARNING
            AppleLogFormatter.SegmentStyle.LEVEL_ERROR -> TYPE_LEVEL_ERROR
            AppleLogFormatter.SegmentStyle.LEVEL_FAULT -> TYPE_LEVEL_FAULT
            AppleLogFormatter.SegmentStyle.MESSAGE_ERROR -> ConsoleViewContentType.ERROR_OUTPUT
            AppleLogFormatter.SegmentStyle.SUBSYSTEM -> TYPE_SUBSYSTEM
            AppleLogFormatter.SegmentStyle.MESSAGE_SYSTEM -> ConsoleViewContentType.SYSTEM_OUTPUT
        }

        private fun openSourceLocation(project: Project, fileName: String, line: Int?) {
            if (project.isDisposed) return
            val matches = LinkedHashSet<VirtualFile>()
            val fs = LocalFileSystem.getInstance()

            // 1. Search imported Apple workspace files first (covers Pods and external Xcode projects).
            val service = project.getService(AppleWorkspaceService::class.java)
            if (service != null) {
                for (snapshot in service.snapshots()) {
                    for (proj in snapshot.projects) {
                        for (target in proj.targets) {
                            for (p in target.swiftFiles) {
                                if (p.fileName?.toString() == fileName) {
                                    fs.findFileByNioFile(p)?.let { matches.add(it) }
                                }
                            }
                            for (p in target.cLikeFiles) {
                                if (p.fileName?.toString() == fileName) {
                                    fs.findFileByNioFile(p)?.let { matches.add(it) }
                                }
                            }
                        }
                    }
                }
            }

            // 2. Fall back to IntelliJ filename index (covers Kotlin and workspace source files).
            if (matches.isEmpty()) {
                ApplicationManager.getApplication().runReadAction {
                    val found = FilenameIndex.getVirtualFilesByName(fileName, GlobalSearchScope.allScope(project))
                    for (vf in found) {
                        if (vf.isValid && vf.isInLocalFileSystem) {
                            matches.add(vf)
                        }
                    }
                }
            }

            if (matches.isEmpty()) return
            val ordered = matches.sortedWith(
                compareBy<VirtualFile> { it.path.contains("/DerivedData/") || it.path.contains("/Pods/Headers/") }
                    .thenBy { it.path }
            )
            val zeroBasedLine = maxOf(0, (line ?: 1) - 1)
            if (ordered.size == 1) {
                OpenFileDescriptor(project, ordered.first(), zeroBasedLine, 0).navigate(true)
                return
            }

            JBPopupFactory.getInstance()
                .createPopupChooserBuilder(ordered)
                .setTitle("Open $fileName:${line ?: 1}")
                .setRenderer(object : SimpleListCellRenderer<VirtualFile>() {
                    override fun customize(
                        list: JList<out VirtualFile>,
                        value: VirtualFile,
                        index: Int,
                        selected: Boolean,
                        hasFocus: Boolean
                    ) {
                        text = value.name
                        icon = value.fileType.icon
                        toolTipText = value.path
                    }
                })
                .setItemChosenCallback { chosen ->
                    OpenFileDescriptor(project, chosen, zeroBasedLine, 0).navigate(true)
                }
                .createPopup()
                .showCenteredInCurrentWindow(project)
        }
    }
}
