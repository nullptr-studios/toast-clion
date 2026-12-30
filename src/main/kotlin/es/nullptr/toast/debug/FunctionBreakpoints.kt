package es.nullptr.toast.debug

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.project.Project
import com.intellij.platform.dap.DapFunctionBreakpointProperties
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XBreakpoint

object FunctionBreakpoints {
	private val type get() = XDebuggerUtil.getInstance().findBreakpointType(ToastFunctionBreakpointType::class.java)

	fun find(project: Project, symbol: String): XBreakpoint<DapFunctionBreakpointProperties>? =
		XDebuggerManager.getInstance(project).breakpointManager.getBreakpoints(type).firstOrNull { it.properties?.name == symbol }

	fun toggle(project: Project, symbol: String) {
		val manager = XDebuggerManager.getInstance(project).breakpointManager
		val old = find(project, symbol)
		WriteAction.run<RuntimeException> {
			if (old != null) manager.removeBreakpoint(old)
			else manager.addBreakpoint(type, type.createProperties()!!.apply { name = symbol })
		}
	}
}
