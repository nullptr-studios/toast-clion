package es.nullptr.toast.run

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.io.BaseOutputReader
import es.nullptr.toast.sdk.ToastSdk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

class Xmake(private val program: Path, private val sdk: Path, private val folder: Path) {
	suspend fun configure(onLine: (String) -> Unit): Int {
		val platform = if (SystemInfo.isWindows) arrayOf("-p", "windows", "-a", "x64") else emptyArray()
		return run(listOf("f", "-P", folder.toString(), "-y", *platform, "-m", "releasedbg", "--toast_sdk=$sdk", "--toast_deps="), onLine)
	}

	suspend fun build(target: String?, onLine: (String) -> Unit): Int = run(listOf("build", "-P", folder.toString()) + listOfNotNull(target), onLine)

	suspend fun start(target: String, onLine: (String) -> Unit): Int = run(listOf("run", "-P", folder.toString(), target), onLine)

	private suspend fun run(arguments: List<String>, onLine: (String) -> Unit): Int = withContext(Dispatchers.IO) {
		val command = GeneralCommandLine(listOf(program.toString()) + arguments).withWorkingDirectory(folder).withCharset(Charsets.UTF_8).withRedirectErrorStream(true)
			.withEnvironment(ToastSdk.environment(sdk) + mapOf("XMAKE_THEME" to "plain", "XMAKE_COLORTERM" to "nocolor"))
		val process = object : OSProcessHandler(command) {
			override fun readerOptions(): BaseOutputReader.Options = BaseOutputReader.Options.forMostlySilentProcess()
		}
		val exit = CompletableDeferred<Int>()
		process.addProcessListener(object : ProcessListener {
			private val line = StringBuilder()

			override fun onTextAvailable(event: ProcessEvent, type: Key<*>) {
				if (type === ProcessOutputTypes.SYSTEM) return
				line.append(event.text)
				while (true) {
					val end = line.indexOf("\n")
					if (end < 0) break
					onLine(line.substring(0, end))
					line.delete(0, end + 1)
				}
			}

			override fun processTerminated(event: ProcessEvent) {
				if (line.isNotEmpty()) onLine(line.toString())
				exit.complete(event.exitCode)
			}
		})
		process.startNotify()
		try {
			exit.await()
		} finally {
			if (!process.isProcessTerminated) {
				process.destroyProcess()
				withContext(NonCancellable) { withTimeoutOrNull(3.seconds) { exit.await() } }
			}
		}
	}

	companion object {
		const val NO_XMAKE = "xmake wasn't found. Install it from xmake.io and restart the IDE"
		const val NO_SDK = "The Toast Engine SDK wasn't found. Pick one in the Toast editor, or set the ${ToastSdk.VARIABLE} environment variable to its folder"

		fun find(): Path? {
			val name = ToastSdk.executable("xmake")
			PathEnvironmentVariableUtil.findInPath(name)?.let { return it.toPath() }
			val home = System.getProperty("user.home")
			val folders = if (SystemInfo.isWindows) listOfNotNull(System.getenv("ProgramFiles")?.let { "$it/xmake" }, "$home/xmake") else listOf("$home/.local/bin", "/usr/local/bin", "/opt/homebrew/bin")
			return folders.map { Path.of(it, name) }.firstOrNull(Files::isRegularFile)
		}

		fun sdk(project: Project): Path? = ToastSdk.folder(project) ?: try {
			ToastSdk.variable(ToastSdk.VARIABLE)?.let { Path.of(it) }?.takeIf { Files.isDirectory(it.resolve("xmake")) }
		} catch (_: InvalidPathException) {
			null
		}
	}
}
