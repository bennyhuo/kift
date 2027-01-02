package com.bennyhuo.kift.debug

import com.google.gson.JsonObject
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueGroup
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CompletableFuture
import javax.swing.JPanel

internal data class DapThreadInfo(
    val id: Int,
    val name: String
)

internal data class DapFrameInfo(
    val id: Int,
    val name: String,
    val sourcePath: String?,
    val line: Int,
    val column: Int,
    val presentationHint: String?
)

internal data class DapScopeInfo(
    val name: String,
    val variablesReference: Int,
    val expensive: Boolean,
    val presentationHint: String? = null
)

internal class LldbDapSuspendContext(
    private val process: LldbDapDebugProcess,
    activeThreadId: Int,
    threads: List<DapThreadInfo>,
    topFramesForActiveThread: List<DapFrameInfo>
) : XSuspendContext() {
    private val stacks: List<LldbDapExecutionStack> = if (threads.isEmpty()) {
        listOf(LldbDapExecutionStack(process, activeThreadId, "Thread #$activeThreadId", topFramesForActiveThread))
    } else {
        threads.map { info ->
            val preloaded = if (info.id == activeThreadId) topFramesForActiveThread else emptyList()
            LldbDapExecutionStack(process, info.id, info.name.ifBlank { "Thread #${info.id}" }, preloaded)
        }
    }

    private val activeStack: LldbDapExecutionStack =
        stacks.firstOrNull { it.threadId == activeThreadId } ?: stacks.first()

    override fun getActiveExecutionStack(): XExecutionStack = activeStack

    override fun getExecutionStacks(): Array<XExecutionStack> = stacks.toTypedArray()

    override fun computeExecutionStacks(container: XExecutionStackContainer) {
        container.addExecutionStack(stacks, true)
    }
}

internal class LldbDapExecutionStack(
    private val process: LldbDapDebugProcess,
    val threadId: Int,
    threadName: String,
    private val preloadedFrames: List<DapFrameInfo>
) : XExecutionStack(threadName, AllIcons.Debugger.ThreadCurrent) {
    private val preloadedXFrames: List<LldbDapStackFrame> =
        preloadedFrames.map { LldbDapStackFrame(process, it) }

    override fun getTopFrame(): XStackFrame? = preloadedXFrames.firstOrNull()

    override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
        if (firstFrameIndex == 0 && preloadedXFrames.isNotEmpty()) {
            // Serve the pre-fetched frames immediately, then indicate whether more frames may exist.
            val last = preloadedXFrames.size < LldbDapDebugProcess.INITIAL_STACK_FRAME_COUNT
            container.addStackFrames(preloadedXFrames, last)
            return
        }

        val pageSize = 50
        process.fetchStackFrames(threadId, firstFrameIndex, pageSize).whenComplete { frames, error ->
            if (error != null) {
                container.errorOccurred(error.message ?: "Failed to load stack frames.")
                return@whenComplete
            }
            val xFrames = frames.map { LldbDapStackFrame(process, it) }
            container.addStackFrames(xFrames, frames.size < pageSize)
        }
    }
}

internal class LldbDapStackFrame(
    private val process: LldbDapDebugProcess,
    val frameInfo: DapFrameInfo
) : XStackFrame() {
    private val cachedSourcePosition: XSourcePosition? by lazy {
        val path = frameInfo.sourcePath?.takeIf { it.isNotBlank() } ?: return@lazy null
        val vFile = LocalFileSystem.getInstance().findFileByPath(path) ?: return@lazy null
        XDebuggerUtil.getInstance().createPosition(vFile, (frameInfo.line - 1).coerceAtLeast(0))
    }

    override fun getEqualityObject(): Any = "${frameInfo.name}:${frameInfo.sourcePath.orEmpty()}"

    override fun getSourcePosition(): XSourcePosition? = cachedSourcePosition

    override fun customizePresentation(component: ColoredTextContainer) {
        val isSubtle = frameInfo.presentationHint.equals("subtle", ignoreCase = true)
        val hasSource = !frameInfo.sourcePath.isNullOrBlank() && frameInfo.line > 0
        val nameAttrs = if (isSubtle || !hasSource) {
            SimpleTextAttributes.GRAYED_ATTRIBUTES
        } else {
            SimpleTextAttributes.REGULAR_ATTRIBUTES
        }
        component.setIcon(AllIcons.Debugger.Frame)
        component.append(frameInfo.name.ifBlank { "<unknown>" }, nameAttrs)
        if (hasSource) {
            val fileName = try {
                Path.of(frameInfo.sourcePath).fileName?.toString().orEmpty()
            } catch (_: Exception) {
                frameInfo.sourcePath.orEmpty()
            }
            if (fileName.isNotEmpty()) {
                component.append("  $fileName:${frameInfo.line}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
    }

    override fun getEvaluator(): XDebuggerEvaluator = LldbDapEvaluator(process, frameInfo.id)

    override fun computeChildren(node: XCompositeNode) {
        process.fetchScopes(frameInfo.id).whenComplete { scopes, error ->
            if (node.isObsolete) return@whenComplete
            if (error != null) {
                node.setErrorMessage(error.message ?: "Failed to load scopes.")
                return@whenComplete
            }
            if (scopes.isEmpty()) {
                node.addChildren(XValueChildrenList.EMPTY, true)
                return@whenComplete
            }

            val nonExpensive = scopes.filter { isEagerScope(it) }
            val lazyScopes = scopes.filter { it.variablesReference > 0 && !isEagerScope(it) }

            val list = XValueChildrenList()
            for (scope in lazyScopes) {
                list.addBottomGroup(LldbDapScopeGroup(process, scope))
            }

            if (nonExpensive.isEmpty()) {
                node.addChildren(list, true)
                return@whenComplete
            }

            val varFutures = nonExpensive.map { scope ->
                process.fetchVariables(scope.variablesReference).exceptionally { emptyList() }
            }
            CompletableFuture.allOf(*varFutures.toTypedArray()).whenComplete { _, _ ->
                if (node.isObsolete) return@whenComplete
                for (future in varFutures) {
                    val vars = future.getNow(emptyList())
                    for (v in vars) {
                        list.add(v)
                    }
                }
                node.addChildren(list, true)
            }
        }
    }

    companion object {
        /**
         * Returns `true` only for local/argument scopes that should be fetched immediately on stop.
         * `lldb-dap` reports `Globals` and `Registers` with `expensive: false`, so checking
         * `presentationHint` and scope name prevents eagerly evaluating every Kotlin global/type
         * summary when stopping in a Kotlin frame.
         */
        internal fun isEagerScope(scope: DapScopeInfo): Boolean {
            if (scope.expensive || scope.variablesReference <= 0) return false
            val hint = scope.presentationHint?.trim()?.lowercase(Locale.ROOT)
            if (!hint.isNullOrEmpty()) {
                return when (hint) {
                    "locals", "arguments" -> true
                    "registers", "globals" -> false
                    else -> false
                }
            }
            return when (scope.name.trim().lowercase(Locale.ROOT)) {
                "locals", "arguments", "local" -> true
                else -> false
            }
        }
    }
}

internal class LldbDapScopeGroup(
    private val process: LldbDapDebugProcess,
    private val scope: DapScopeInfo
) : XValueGroup(scope.name) {
    override fun isAutoExpand(): Boolean = false

    override fun computeChildren(node: XCompositeNode) {
        process.fetchVariables(scope.variablesReference).whenComplete { vars, error ->
            if (node.isObsolete) return@whenComplete
            if (error != null) {
                node.setErrorMessage(error.message ?: "Failed to load ${scope.name}.")
                return@whenComplete
            }
            val list = XValueChildrenList(vars.size)
            for (v in vars) {
                list.add(v)
            }
            node.addChildren(list, true)
        }
    }
}

internal class LldbDapValue(
    internal val debugProcess: LldbDapDebugProcess,
    name: String,
    internal val valueText: String,
    private val typeName: String?,
    private val variablesReference: Int,
    private val evaluateName: String?,
    private val memoryReference: String? = null
) : XNamedValue(name) {
    private val process: LldbDapDebugProcess get() = debugProcess

    /**
     * Returns the hex address (or evaluation expression) to pass to `kift-layout` when this value
     * represents a non-null Kotlin/Native `ObjHeader *` or `ArrayHeader *`.
     */
    internal fun resolveKotlinLayoutTarget(): String? {
        val trimmedType = typeName?.trim().orEmpty()
        if (trimmedType !in KOTLIN_POINTER_TYPES) return null
        val parsed = parsePresentation(typeName, valueText, memoryReference)
        if (parsed.kind == ValueKind.NULL) return null
        extractAddressFromValueText(valueText)?.let { return it }
        if (!parsed.address.isNullOrBlank()) return parsed.address
        compactHexAddress(memoryReference)?.let { return it }
        val fallbackExpr = evaluateName?.takeIf { it.isNotBlank() } ?: name.takeIf { it.isNotBlank() } ?: return null
        return stripVariableAddressSuffix(fallbackExpr).takeIf { it.isNotBlank() }
    }
    override fun computePresentation(node: XValueNode, place: XValuePlace) {
        if (node.isObsolete) return
        val hasChildren = variablesReference > 0
        val parsed = parsePresentation(typeName, valueText, memoryReference)
        val showAddress = process.isShowObjectAddresses() && parsed.address != null
        val singleLinePreview = if (parsed.displayText.contains('\n')) {
            parsed.displayText.lineSequence().firstOrNull().orEmpty()
        } else {
            parsed.displayText
        }
        val icon = if (!hasChildren && (parsed.kind == ValueKind.NUMERIC || parsed.kind == ValueKind.KEYWORD)) {
            AllIcons.Debugger.Db_primitive
        } else {
            AllIcons.Debugger.Value
        }
        node.setPresentation(
            icon,
            object : XValuePresentation() {
                override fun getType(): String? = parsed.displayType

                override fun renderValue(renderer: XValueTextRenderer) {
                    when (parsed.kind) {
                        ValueKind.NULL -> renderer.renderKeywordValue(parsed.displayText)
                        ValueKind.STRING -> renderer.renderStringValue(singleLinePreview)
                        ValueKind.NUMERIC -> renderer.renderNumericValue(singleLinePreview)
                        ValueKind.KEYWORD -> renderer.renderKeywordValue(singleLinePreview)
                        ValueKind.STRUCTURED, ValueKind.RAW -> renderer.renderValue(singleLinePreview)
                    }
                    if (showAddress) {
                        renderer.renderComment(" @ ${parsed.address}")
                    }
                }
            },
            hasChildren
        )
        if (valueText.length > FULL_VALUE_THRESHOLD || valueText.contains('\n')) {
            node.setFullValueEvaluator(object : XFullValueEvaluator() {
                override fun startEvaluation(callback: XFullValueEvaluationCallback) {
                    callback.evaluated(valueText)
                }
            })
        }
    }

    override fun computeChildren(node: XCompositeNode) {
        if (variablesReference <= 0) {
            node.addChildren(XValueChildrenList.EMPTY, true)
            return
        }
        process.fetchVariables(variablesReference).whenComplete { vars, error ->
            if (node.isObsolete) return@whenComplete
            if (error != null) {
                node.setErrorMessage(error.message ?: "Failed to expand variable.")
                return@whenComplete
            }
            val list = XValueChildrenList(vars.size)
            for (v in vars) {
                list.add(v)
            }
            node.addChildren(list, true)
        }
    }

    override fun getEvaluationExpression(): String =
        evaluateName?.takeIf { it.isNotBlank() } ?: name

    internal enum class ValueKind {
        NULL,
        STRING,
        NUMERIC,
        KEYWORD,
        STRUCTURED,
        RAW
    }

    internal data class ParsedValuePresentation(
        val displayType: String?,
        val kind: ValueKind,
        val displayText: String,
        val address: String? = null
    )

    companion object {
        private const val FULL_VALUE_THRESHOLD = 200
        private const val SHOW_ADDRESSES_KEY = "kift.debug.showObjectAddresses"
        private val KOTLIN_POINTER_TYPES = setOf("ObjHeader *", "ObjHeader", "ArrayHeader *", "ArrayHeader")
        private val LEADING_ADDRESS_REGEX = Regex("""^(0[xX][0-9a-fA-F]+)\s+(.+)$""", RegexOption.DOT_MATCHES_ALL)
        private val COLLECTION_SUMMARY_REGEX = Regex("""^([A-Za-z_][A-Za-z0-9_$.]*)\s+\((.+)\)$""")
        private val OBJECT_SUMMARY_REGEX = Regex("""^([A-Za-z_][A-Za-z0-9_$.]*)\((.*)\)$""", RegexOption.DOT_MATCHES_ALL)
        private val NUMBER_LITERAL_REGEX = Regex("""^-?(?:\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|0[xX][0-9a-fA-F]+)$""")
        private val ZERO_ADDR_REGEX = Regex("""^0[xX]0+$""")
        private val INLINE_ADDRESS_REGEX = Regex("""@\s*0[xX][0-9a-fA-F]+""")
        private val NAME_TRAILING_ADDRESS_REGEX = Regex("""^(.+?)\s*@\s*(0[xX][0-9a-fA-F]+)$""")

        @Volatile
        private var fallbackShowAddresses: Boolean = true

        fun isShowObjectAddresses(): Boolean = try {
            PropertiesComponent.getInstance()?.getBoolean(SHOW_ADDRESSES_KEY, true) ?: fallbackShowAddresses
        } catch (_: Throwable) {
            fallbackShowAddresses
        }

        fun setShowObjectAddresses(enabled: Boolean) {
            fallbackShowAddresses = enabled
            try {
                PropertiesComponent.getInstance()?.setValue(SHOW_ADDRESSES_KEY, enabled, true)
            } catch (_: Throwable) {
            }
        }

        /**
         * Extracts a leading or bare hex pointer address from raw LLDB variable value text
         * regardless of whether the formatted summary body contains `@ 0x...`.
         */
        internal fun extractAddressFromValueText(rawValue: String): String? {
            val trimmed = rawValue.trim()
            if (trimmed.isEmpty()) return null
            compactHexAddress(trimmed)?.let { return it }
            val leadingMatch = LEADING_ADDRESS_REGEX.matchEntire(trimmed) ?: return null
            return compactHexAddress(leadingMatch.groupValues[1])
        }

        /**
         * Strips LLDB's trailing ` @ 0x...` shadowed-variable disambiguation suffix so fallback
         * expressions can be passed cleanly to `kift-layout`.
         */
        internal fun stripVariableAddressSuffix(rawName: String): String {
            val trimmed = rawName.trim()
            val match = NAME_TRAILING_ADDRESS_REGEX.matchEntire(trimmed) ?: return trimmed
            return match.groupValues[1].trim()
        }

        /**
         * Compacts leading zeros in a trailing ` @ 0x...` address suffix on shadowed variable names
         * (e.g. `$composer @ 0x000000016d171a00` -> `$composer @ 0x16d171a00`).
         */
        internal fun formatVariableName(rawName: String): String {
            val match = NAME_TRAILING_ADDRESS_REGEX.matchEntire(rawName) ?: return rawName
            val baseName = match.groupValues[1].trimEnd()
            val compact = compactHexAddress(match.groupValues[2]) ?: return rawName
            return "$baseName @ $compact"
        }

        /**
         * Strips redundant leading zeros from a hex address (e.g. `0x000000010bf173b8` ->
         * `0x10bf173b8`). Returns `null` for blank, non-hex, or zero addresses.
         */
        internal fun compactHexAddress(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.length < 3 || (!trimmed.startsWith("0x") && !trimmed.startsWith("0X"))) return null
            val digits = trimmed.substring(2)
            if (digits.isEmpty() || digits.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                return null
            }
            val stripped = digits.trimStart('0').lowercase()
            return if (stripped.isEmpty()) null else "0x$stripped"
        }

        /**
         * Parses LLDB's raw `(type, value)` strings into Xcode/Swift-aligned type labels and
         * syntax-highlighted presentation kinds. Leading hex pointer prefixes emitted by LLDB
         * (e.g. `0x000000010bf173b8 ArrayList (13 values)`) are stripped into [ParsedValuePresentation.address]
         * so real Kotlin class names and values lead the display.
         */
        internal fun parsePresentation(
            rawType: String?,
            rawValue: String,
            memoryReference: String? = null
        ): ParsedValuePresentation {
            val trimmedType = rawType?.trim().orEmpty()
            val trimmedValue = rawValue.trim()
            val isKotlinPointer = trimmedType in KOTLIN_POINTER_TYPES

            val leadingMatch = LEADING_ADDRESS_REGEX.matchEntire(trimmedValue)
            val extractedAddress = leadingMatch?.groupValues?.get(1)
            val body = leadingMatch?.groupValues?.get(2)?.trim() ?: trimmedValue
            // Avoid appending a duplicate address when the formatter (e.g. Swift) already includes `@ 0x...`.
            val compactAddress = if (INLINE_ADDRESS_REGEX.containsMatchIn(body)) {
                null
            } else {
                compactHexAddress(extractedAddress) ?: compactHexAddress(memoryReference)
            }

            if (body == "null" || body == "nil" || body == "NULL" || ZERO_ADDR_REGEX.matches(body)) {
                val typeToShow = if (isKotlinPointer || trimmedType.isEmpty()) null else trimmedType
                val label = if (!isKotlinPointer && body == "nil") "nil" else "null"
                return ParsedValuePresentation(typeToShow, ValueKind.NULL, label, address = null)
            }

            if (isKotlinPointer) {
                unquoteStringLiteral(body)?.let { unquoted ->
                    return ParsedValuePresentation("String", ValueKind.STRING, unquoted, compactAddress)
                }
                COLLECTION_SUMMARY_REGEX.matchEntire(body)?.let { match ->
                    return ParsedValuePresentation(
                        displayType = match.groupValues[1],
                        kind = ValueKind.STRUCTURED,
                        displayText = match.groupValues[2],
                        address = compactAddress
                    )
                }
                OBJECT_SUMMARY_REGEX.matchEntire(body)?.let { match ->
                    val typeName = match.groupValues[1]
                    val fields = match.groupValues[2].trim()
                    return ParsedValuePresentation(
                        displayType = typeName,
                        kind = ValueKind.STRUCTURED,
                        displayText = fields.ifEmpty { "{}" },
                        address = compactAddress
                    )
                }
                return ParsedValuePresentation(null, ValueKind.RAW, body, compactAddress)
            }

            val displayType = trimmedType.ifEmpty { null }
            if (body == "true" || body == "false" || body == "YES" || body == "NO") {
                return ParsedValuePresentation(displayType, ValueKind.KEYWORD, body, address = null)
            }
            unquoteStringLiteral(body)?.let { unquoted ->
                return ParsedValuePresentation(displayType, ValueKind.STRING, unquoted, compactAddress)
            }
            if (NUMBER_LITERAL_REGEX.matches(body)) {
                return ParsedValuePresentation(displayType, ValueKind.NUMERIC, body, address = null)
            }
            val displayRaw = if (leadingMatch != null) body else rawValue
            return ParsedValuePresentation(displayType, ValueKind.RAW, displayRaw, compactAddress)
        }

        private fun unquoteStringLiteral(text: String): String? {
            if (text.length < 2 || !text.startsWith('"') || !text.endsWith('"')) return null
            return text.substring(1, text.length - 1)
        }

        fun fromVariableJson(process: LldbDapDebugProcess, obj: JsonObject): LldbDapValue {
            val rawName = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val name = formatVariableName(rawName)
            val value = obj.get("value")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val type = obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString
            val ref = obj.get("variablesReference")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val evalName = obj.get("evaluateName")?.takeIf { it.isJsonPrimitive }?.asString
            val memRef = obj.get("memoryReference")?.takeIf { it.isJsonPrimitive }?.asString
            return LldbDapValue(process, name, value, type, ref, evalName, memRef)
        }
    }
}

internal class LldbDapEvaluator(
    private val process: LldbDapDebugProcess,
    private val frameId: Int?
) : XDebuggerEvaluator() {
    override fun evaluate(
        expression: String,
        callback: XEvaluationCallback,
        expressionPosition: XSourcePosition?
    ) {
        val trimmed = expression.trim()
        if (trimmed.isEmpty()) {
            callback.errorOccurred("Empty expression.")
            return
        }

        // Try structured `watch` evaluation first; if it fails (for example, an LLDB command such
        // as `po obj` or `frame variable`), retry once in `repl` mode.
        process.evaluateExpression(trimmed, frameId, context = "watch").whenComplete { watchResult, watchError ->
            if (watchError == null && watchResult != null) {
                callback.evaluated(watchResult)
                return@whenComplete
            }
            process.evaluateExpression(trimmed, frameId, context = "repl").whenComplete { replResult, replError ->
                if (replError == null && replResult != null) {
                    callback.evaluated(replResult)
                } else {
                    val message = (replError ?: watchError)?.message ?: "Evaluation failed."
                    callback.errorOccurred(message)
                }
            }
        }
    }
}

/**
 * Interactive LLDB command console mounted as an extra tab in the Debug tool window.
 */
internal class LldbDapConsolePanel(
    project: Project,
    private val onCommand: (String) -> CompletableFuture<String>
) : Disposable {
    private val consoleView: ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
    val inputField: JBTextField = JBTextField()
    val component: JPanel = JPanel(BorderLayout())

    private val history = ArrayList<String>()
    private var historyIndex = 0

    init {
        Disposer.register(this, consoleView)

        val inputPanel = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border = JBUI.Borders.empty(4, 8)
            add(JBLabel("(lldb)"), BorderLayout.WEST)
            add(inputField, BorderLayout.CENTER)
        }

        inputField.emptyText.text = "Type an LLDB command (e.g. po self, bt, thread list)"
        inputField.addActionListener { submitCommand() }
        inputField.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_UP -> {
                        if (history.isNotEmpty() && historyIndex > 0) {
                            historyIndex--
                            inputField.text = history[historyIndex]
                        }
                    }
                    KeyEvent.VK_DOWN -> {
                        if (historyIndex < history.size - 1) {
                            historyIndex++
                            inputField.text = history[historyIndex]
                        } else {
                            historyIndex = history.size
                            inputField.text = ""
                        }
                    }
                }
            }
        })

        component.add(consoleView.component, BorderLayout.CENTER)
        component.add(inputPanel, BorderLayout.SOUTH)
    }

    fun print(text: String, contentType: ConsoleViewContentType) {
        consoleView.print(text, contentType)
    }

    private fun submitCommand() {
        val command = inputField.text.trim()
        if (command.isEmpty()) return
        inputField.text = ""
        history.add(command)
        historyIndex = history.size
        consoleView.print("(lldb) $command\n", ConsoleViewContentType.USER_INPUT)

        onCommand(command).whenComplete { output, error ->
            ApplicationManager.getApplication().invokeLater {
                if (error != null) {
                    val msg = error.cause?.message ?: error.message ?: "Command failed."
                    consoleView.print("$msg\n", ConsoleViewContentType.ERROR_OUTPUT)
                } else if (!output.isNullOrEmpty()) {
                    val normalized = if (output.endsWith('\n')) output else "$output\n"
                    consoleView.print(normalized, ConsoleViewContentType.NORMAL_OUTPUT)
                }
            }
        }
    }

    override fun dispose() {
        // ConsoleView is registered as a child Disposable.
    }
}
