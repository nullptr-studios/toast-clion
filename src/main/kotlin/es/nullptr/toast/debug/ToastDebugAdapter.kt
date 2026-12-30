package es.nullptr.toast.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.platform.dap.*
import com.intellij.platform.dap.connection.CommandLineDebugAdapterHandle
import com.intellij.platform.dap.connection.DebugAdapterHandle
import com.intellij.util.system.CpuArch
import es.nullptr.toast.sdk.ToastSdk
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

object ToastAdapterId : DebugAdapterId("toast", "Toast Engine")

class ToastLaunchArguments : DapLaunchArgumentsProvider {
	override fun isApplicable(executorId: String, profile: RunProfile) =
		executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is ToastRunConfiguration

	override fun getLaunchArguments(project: Project, profile: RunProfile) =
		LaunchRequestArguments(ToastAdapterId, DapStartRequest.Attach, mapOf("project" to (profile as ToastRunConfiguration).gameFolder(), "noDebug" to false))
}

class ToastDebugAdapter : DebugAdapterSupportProvider<ToastAdapterId> {
	override val adapterId get() = ToastAdapterId
	override fun createDebugAdapterDescriptor(project: Project): DebugAdapterDescriptor<ToastAdapterId> = ToastAdapterDescriptor()
}

class ToastAdapterDescriptor : DebugAdapterDescriptor<ToastAdapterId>() {
	override val id get() = ToastAdapterId

	override val breakpointsDescription =
		DapBreakpointsDescription(LuaLineBreakpointType::class.java, LuaErrorBreakpointType::class.java, ToastFunctionBreakpointType::class.java)

	override val customization = object : DapCustomization() {
		override val breakpointsSupport = ToastBreakpointsSupport()
		override val expressionSupport = ToastExpressionSupport()
	}

	override suspend fun launchDebugAdapter(environment: ExecutionEnvironment, executionResult: ExecutionResult?, sessionId: String): DebugAdapterHandle {
		val configuration = environment.runProfile as ToastRunConfiguration
		val adapter = configuration.adapter() ?: throw ExecutionException(ToastSdk.missing("toast-dap", configuration.sdk))
		return CommandLineDebugAdapterHandle(debugAdapterCommand(adapter, Path.of(PathManager.getHomePath())))
	}
}

fun debugAdapterCommand(adapter: Path, ide: Path): GeneralCommandLine {
	val command = GeneralCommandLine(adapter.toString()).withWorkingDirectory(adapter.parent)
	val python = ide.resolve("bin/lldb/win/${if (CpuArch.isArm64()) "aarch64" else "x64"}/bin")
	if (SystemInfo.isWindows && Files.isRegularFile(python.resolve("python3.dll"))) {
		val path = PathEnvironmentVariableUtil.getPathVariableValue().orEmpty()
		command.withEnvironment("PATH", listOf(path, python.toString()).filter(String::isNotEmpty).joinToString(File.pathSeparator))
	}
	return command
}
