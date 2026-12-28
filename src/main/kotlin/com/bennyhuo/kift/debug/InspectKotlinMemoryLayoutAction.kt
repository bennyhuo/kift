package com.bennyhuo.kift.debug

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.xdebugger.impl.ui.tree.actions.XDebuggerTreeActionBase
import com.intellij.xdebugger.impl.ui.tree.nodes.XValueNodeImpl

/**
 * Context-menu action in the Debug Variables tree (`XDebugger.ValueGroup`) that opens
 * [KotlinMemoryLayoutDialog] for any non-null Kotlin/Native object or array variable.
 */
class InspectKotlinMemoryLayoutAction : XDebuggerTreeActionBase() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun isEnabled(node: XValueNodeImpl, e: AnActionEvent): Boolean {
        val value = node.valueContainer as? LldbDapValue ?: return false
        return value.resolveKotlinLayoutTarget() != null
    }

    override fun perform(node: XValueNodeImpl, nodeName: String, e: AnActionEvent) {
        val project = e.project ?: return
        val value = node.valueContainer as? LldbDapValue ?: return
        val target = value.resolveKotlinLayoutTarget() ?: return
        KotlinMemoryLayoutDialog(project, value.debugProcess, nodeName, target).show()
    }
}
