package com.bennyhuo.kift.run

import com.intellij.build.BuildViewManager
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.FilePosition
import com.intellij.build.events.FinishBuildEvent
import com.intellij.build.events.FinishEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.OutputBuildEvent
import com.intellij.build.events.StartBuildEvent
import com.intellij.build.events.StartEvent
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.SuccessResultImpl
import com.intellij.build.process.BuildProcessHandler
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.project.Project
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Publishes structured Xcode build tree events and clickable compiler diagnostics into
 * Android Studio's native Build Tool Window via [BuildViewManager].
 */
class XcodeBuildReporter(
    project: Project,
    private val title: String,
    private val workingDir: Path,
    onCancel: () -> Unit
) {
    private val buildId = Any()
    private val viewManager = project.getService(BuildViewManager::class.java)
    private val processHandler = CancellableBuildProcessHandler(title, onCancel)
    private val finished = AtomicBoolean(false)
    private val nodeParents = ConcurrentHashMap<String, Any>()
    private val nodeStartTimeMs = ConcurrentHashMap<String, Long>()
    private val nodeLastTimeMs = ConcurrentHashMap<String, Long>()
    private val activeCustomPhases = ConcurrentHashMap<String, String>()

    val parser: XcodeBuildOutputParser = XcodeBuildOutputParser(
        sink = object : XcodeBuildOutputParser.EventSink {
            override fun onStartNode(nodeId: String, parentId: String, title: String) {
                val now = System.currentTimeMillis()
                val resolvedParent = resolveParentId(parentId)
                nodeParents[nodeId] = resolvedParent
                nodeStartTimeMs[nodeId] = now
                nodeLastTimeMs[nodeId] = now
                if (parentId != XcodeBuildOutputParser.DEFAULT_ROOT_ID) {
                    nodeLastTimeMs[parentId] = now
                }
                viewManager?.onEvent(
                    buildId,
                    StartEvent.builder(nodeId, title)
                        .withParentId(resolvedParent)
                        .withTime(now)
                        .build()
                )
            }

            override fun onFinishNode(nodeId: String, title: String, success: Boolean) {
                val finishTime = consumeNodeFinishTime(nodeId)
                val resolvedParent = nodeParents.remove(nodeId) ?: buildId
                viewManager?.onEvent(
                    buildId,
                    FinishEvent.builder(
                        nodeId,
                        title,
                        if (success) SuccessResultImpl() else FailureResultImpl()
                    )
                        .withParentId(resolvedParent)
                        .withTime(finishTime)
                        .build()
                )
            }

            override fun onFileMessage(
                parentId: String,
                kind: XcodeBuildOutputParser.DiagnosticKind,
                group: String,
                message: String,
                detail: String,
                file: Path,
                lineZeroBased: Int,
                columnZeroBased: Int
            ) {
                touchNodeTime(parentId)
                viewManager?.onEvent(
                    buildId,
                    MessageEvent.builder(message, toMessageKind(kind))
                        .withFilePosition(FilePosition(file, lineZeroBased, columnZeroBased))
                        .withParentId(resolveParentId(parentId))
                        .withGroup(group)
                        .withDescription(detail)
                        .build()
                )
            }

            override fun onMessage(
                parentId: String,
                kind: XcodeBuildOutputParser.DiagnosticKind,
                group: String,
                message: String,
                detail: String
            ) {
                touchNodeTime(parentId)
                viewManager?.onEvent(
                    buildId,
                    MessageEvent.builder(message, toMessageKind(kind))
                        .withParentId(resolveParentId(parentId))
                        .withGroup(group)
                        .withDescription(detail)
                        .build()
                )
            }

            override fun onOutput(parentId: String, text: String, isStderr: Boolean) {
                emitOutputToAncestors(parentId, text, isStderr)
            }
        }
    )

    fun start(initialMessage: String) {
        val descriptor = DefaultBuildDescriptor(buildId, title, workingDir.toString(), System.currentTimeMillis()).apply {
            isActivateToolWindowWhenAdded = true
            isActivateToolWindowWhenFailed = true
            isAutoFocusContent = true
            withProcessHandler(processHandler, null)
        }
        viewManager?.onEvent(buildId, StartBuildEvent.builder(initialMessage, descriptor).build())
        if (!processHandler.isStartNotified) {
            processHandler.startNotify()
        }
    }

    fun startPhase(phaseId: String, phaseTitle: String) {
        val now = System.currentTimeMillis()
        activeCustomPhases[phaseId] = phaseTitle
        nodeParents[phaseId] = buildId
        nodeStartTimeMs[phaseId] = now
        nodeLastTimeMs[phaseId] = now
        viewManager?.onEvent(
            buildId,
            StartEvent.builder(phaseId, phaseTitle)
                .withParentId(buildId)
                .withTime(now)
                .build()
        )
    }

    fun finishPhase(phaseId: String, phaseTitle: String, success: Boolean) {
        activeCustomPhases.remove(phaseId)
        val finishTime = consumeNodeFinishTime(phaseId)
        val parent = nodeParents.remove(phaseId) ?: buildId
        viewManager?.onEvent(
            buildId,
            FinishEvent.builder(phaseId, phaseTitle, if (success) SuccessResultImpl() else FailureResultImpl())
                .withParentId(parent)
                .withTime(finishTime)
                .build()
        )
    }

    fun log(parentId: String, text: String, isStderr: Boolean = false) {
        emitOutputToAncestors(parentId, text, isStderr)
    }

    fun reportError(parentId: String, group: String, message: String, detail: String = message) {
        touchNodeTime(parentId)
        viewManager?.onEvent(
            buildId,
            MessageEvent.builder(message, MessageEvent.Kind.ERROR)
                .withParentId(resolveParentId(parentId))
                .withGroup(group)
                .withDescription(detail)
                .build()
        )
    }

    fun finishBuild(success: Boolean, summaryMessage: String) {
        if (!finished.compareAndSet(false, true)) return
        parser.finish(success)
        for ((phaseId, phaseTitle) in activeCustomPhases.entries.toList()) {
            finishPhase(phaseId, phaseTitle, success)
        }
        viewManager?.onEvent(
            buildId,
            FinishBuildEvent.builder(buildId, summaryMessage, if (success) SuccessResultImpl() else FailureResultImpl())
                .withTime(System.currentTimeMillis())
                .build()
        )
        processHandler.markFinished(if (success) 0 else 1)
    }

    private fun emitOutputToAncestors(parentId: String, text: String, isStderr: Boolean) {
        touchNodeTime(parentId)
        val outputType = if (isStderr) ProcessOutputType.STDERR else ProcessOutputType.STDOUT
        for (targetParent in resolveOutputTargets(parentId, buildId, nodeParents)) {
            viewManager?.onEvent(
                buildId,
                OutputBuildEvent.builder(text)
                    .withParentId(targetParent)
                    .withOutputType(outputType)
                    .build()
            )
        }
    }

    private fun touchNodeTime(parentId: String) {
        if (parentId == XcodeBuildOutputParser.DEFAULT_ROOT_ID) return
        val now = System.currentTimeMillis()
        nodeLastTimeMs[parentId] = now
        val ancestor = nodeParents[parentId] as? String
        if (ancestor != null) {
            nodeLastTimeMs[ancestor] = now
        }
    }

    private fun consumeNodeFinishTime(nodeId: String): Long {
        val now = System.currentTimeMillis()
        val start = nodeStartTimeMs.remove(nodeId)
        val last = nodeLastTimeMs.remove(nodeId)
        return maxOf(start ?: now, last ?: now)
    }

    private fun resolveParentId(parentId: String): Any =
        if (parentId == XcodeBuildOutputParser.DEFAULT_ROOT_ID) buildId else parentId

    private fun toMessageKind(kind: XcodeBuildOutputParser.DiagnosticKind): MessageEvent.Kind = when (kind) {
        XcodeBuildOutputParser.DiagnosticKind.ERROR -> MessageEvent.Kind.ERROR
        XcodeBuildOutputParser.DiagnosticKind.WARNING -> MessageEvent.Kind.WARNING
        XcodeBuildOutputParser.DiagnosticKind.INFO -> MessageEvent.Kind.INFO
    }

    private class CancellableBuildProcessHandler(
        private val executionName: String,
        private val onCancel: () -> Unit
    ) : BuildProcessHandler() {
        override fun getExecutionName(): String = executionName

        fun markFinished(exitCode: Int) {
            if (!isStartNotified) {
                startNotify()
            }
            if (!isProcessTerminated) {
                notifyProcessTerminated(exitCode)
            }
        }

        override fun destroyProcessImpl() {
            onCancel()
        }

        override fun detachProcessImpl() {
            onCancel()
            notifyProcessDetached()
        }

        override fun detachIsDefault(): Boolean = false

        override fun getProcessInput(): OutputStream? = null
    }

    companion object {
        /**
         * Resolves all tree nodes that should receive a log line so the root build node displays the
         * complete chronological log, while child targets/scripts keep their scoped logs.
         */
        internal fun resolveOutputTargets(
            parentId: String,
            buildId: Any,
            nodeParents: Map<String, Any>
        ): List<Any> {
            val targets = LinkedHashSet<Any>(3)
            // Always mirror to the root node because BuildTreeConsoleView does not aggregate child outputs.
            targets.add(buildId)
            if (parentId != XcodeBuildOutputParser.DEFAULT_ROOT_ID) {
                targets.add(parentId)
                val parentNode = nodeParents[parentId] as? String
                if (parentNode != null) {
                    targets.add(parentNode)
                }
            }
            return targets.toList()
        }
    }
}
