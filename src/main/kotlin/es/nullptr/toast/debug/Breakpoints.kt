package es.nullptr.toast.debug

import com.intellij.icons.AllIcons
import com.intellij.lua.debugger.LuaDebuggerEditorsProvider
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dap.DapBreakpointsSupport
import com.intellij.platform.dap.DapDebugSession
import com.intellij.platform.dap.DapExceptionBreakpoint
import com.intellij.platform.dap.DapSourceBreakpoint
import com.intellij.platform.dap.SourcePosition
import com.intellij.platform.dap.TextPosition
import com.intellij.platform.dap.xdebugger.DapFunctionBreakpointType
import com.intellij.platform.dap.xdebugger.DapLineBreakpointTypeBase
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.jetbrains.dap.protocol.Breakpoint
import es.nullptr.toast.project.ToastProject
import java.util.concurrent.ConcurrentHashMap

class LuaLineBreakpointType : DapLineBreakpointTypeBase("toast-lua-line", "Toast Lua Line Breakpoints", LuaDebuggerEditorsProvider()) {
	override fun canPutAt(file: VirtualFile, line: Int, project: Project) =
		file.extension.equals("lua", ignoreCase = true) && runReadActionBlocking { ToastProject.of(project).manifest != null }

	override fun getPriority() = 200
}

class ToastFunctionBreakpointType : DapFunctionBreakpointType("toast-function", "Toast Function Breakpoints") {
	override fun addBreakpointTitle() = "Add Function Breakpoint"
	override fun addBreakpointPrompt() = "A C++ function (pong::Ball::serve) or a script's (assets://scripts/paddle.lua::tick):"
}

class LuaErrorBreakpointType : XBreakpointType<XBreakpoint<XBreakpointProperties<*>>, XBreakpointProperties<*>>("toast-lua-error", "Toast Lua Errors") {
	override fun getDisplayText(breakpoint: XBreakpoint<XBreakpointProperties<*>>) = "Any Lua error"
	override fun getEnabledIcon() = AllIcons.Debugger.Db_exception_breakpoint
	override fun getDisabledIcon() = AllIcons.Debugger.Db_disabled_exception_breakpoint

	override fun createDefaultBreakpoint(creator: XBreakpointCreator<XBreakpointProperties<*>>): XBreakpoint<XBreakpointProperties<*>> =
		creator.createBreakpoint(null)
}

private class SourceBreakpointHandler(type: Class<out XLineBreakpointType<*>>, private val dap: DapDebugSession, private val session: XDebugSession) :
	XBreakpointHandler<XLineBreakpoint<*>>(type.asSubclass(XBreakpointType::class.java) as Class<out XBreakpointType<XLineBreakpoint<*>, *>>) {
	private val sent = ConcurrentHashMap<XLineBreakpoint<*>, DapSourceBreakpoint>()

	override fun registerBreakpoint(breakpoint: XLineBreakpoint<*>) = dap.post {
		val at = breakpoint.sourcePosition ?: return@post
		val made = DapSourceBreakpoint.create(session, SourcePosition(at.file, TextPosition(breakpoint.line + 1, 0)), breakpoint.conditionExpression?.expression, breakpoint)
		sent[breakpoint] = made
		with(dap.breakpointManager) { addSourceBreakpoint(made) }
	}

	override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<*>, temporary: Boolean) = dap.post {
		sent.remove(breakpoint)?.let { made -> with(dap.breakpointManager) { removeSourceBreakpoint(made) } }
	}
}

private class ErrorBreakpointHandler(private val dap: DapDebugSession) :
	XBreakpointHandler<XBreakpoint<XBreakpointProperties<*>>>(LuaErrorBreakpointType::class.java) {
	private class LuaErrors(override val ideBreakpoint: XBreakpoint<*>) : DapExceptionBreakpoint {
		override val filter get() = "lua_error"
		override val condition: String? get() = null
		override var dapBreakpoint: Breakpoint? = null
	}

	@Volatile private var sent: LuaErrors? = null

	override fun registerBreakpoint(breakpoint: XBreakpoint<XBreakpointProperties<*>>) = dap.post {
		val made = LuaErrors(breakpoint)
		sent = made
		with(dap.breakpointManager) { addExceptionBreakpoint(made) }
	}

	override fun unregisterBreakpoint(breakpoint: XBreakpoint<XBreakpointProperties<*>>, temporary: Boolean) = dap.post {
		sent?.let { with(dap.breakpointManager) { removeExceptionBreakpoint(it) } }
		sent = null
	}
}

class ToastBreakpointsSupport : DapBreakpointsSupport() {
	override fun createAdditionalBreakpointHandlers(dapSession: DapDebugSession, session: XDebugSession): List<XBreakpointHandler<*>> =
		NativeBreakpoints.types().map { SourceBreakpointHandler(it.javaClass, dapSession, session) } + ErrorBreakpointHandler(dapSession)
}

object NativeBreakpoints {
	private val names = setOf("CidrLineBreakpointType", "CMakeLineBreakpointType")

	fun types(): List<XLineBreakpointType<*>> =
		XBreakpointType.EXTENSION_POINT_NAME.extensionList.filterIsInstance<XLineBreakpointType<*>>().filter { it.javaClass.simpleName in names }
}
