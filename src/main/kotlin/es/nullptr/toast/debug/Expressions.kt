package es.nullptr.toast.debug

import com.intellij.lua.debugger.LuaDebuggerEditorsProvider
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.platform.dap.DapExpressionSupport
import com.intellij.platform.dap.xdebugger.DefaultDapEditorsProvider
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.EvaluationMode
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider

class ToastExpressionSupport : DapExpressionSupport() {
	override fun createEditorsProvider(session: XDebugSession): XDebuggerEditorsProvider = ToastEditorsProvider { session.currentPosition }
}

class ToastEditorsProvider(private val stop: () -> XSourcePosition?) : XDebuggerEditorsProvider() {
	private val lua = LuaDebuggerEditorsProvider()
	private val other = DefaultDapEditorsProvider()

	private fun at(position: XSourcePosition?) = if ((position ?: stop())?.file?.extension.equals("lua", ignoreCase = true)) lua else other

	override fun getFileType(): FileType = at(null).fileType

	override fun createDocument(project: Project, expression: XExpression, sourcePosition: XSourcePosition?, mode: EvaluationMode): Document =
		at(sourcePosition).createDocument(project, expression, sourcePosition, mode)
}