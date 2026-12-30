package es.nullptr.toast.logs

import com.intellij.execution.filters.Filter
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.concurrency.AppExecutorUtil
import es.nullptr.toast.project.ToastProject

object LogLinks {
	private val PLACE = Regex("((?:[A-Za-z_][\\w-]*://|[A-Za-z]:[\\\\/]|/)?[\\w./\\\\+-]+\\.(?:lua|cpp|cc|cxx|hpp|hh|h|inl|cs|tnode))[:(](\\d+)")

	fun find(project: Project, path: String): VirtualFile? {
		if ("://" in path) return ToastProject.of(project).fileOf(path)
		val normal = path.replace('\\', '/')
		if (normal.startsWith("//")) return null
		if ('/' in normal) LocalFileSystem.getInstance().findFileByPath(normal)?.takeIf { it.isInLocalFileSystem && !it.isDirectory }?.let { return it }
		if (DumbService.isDumb(project)) return null
		val found = FilenameIndex.getVirtualFilesByName(normal.substringAfterLast('/'), GlobalSearchScope.projectScope(project))
		return found.sortedBy { it.path }.maxByOrNull { it.path.commonSuffixWith(normal).length }
	}

	fun open(project: Project, path: String, line: Int): OpenFileDescriptor? = find(project, path)?.let { OpenFileDescriptor(project, it, maxOf(line - 1, 0), 0) }

	fun navigate(project: Project, path: String, line: Int, parent: Disposable? = null, onMissing: () -> Unit = {}) {
		ReadAction.nonBlocking<OpenFileDescriptor?> { open(project, path, line) }.let { if (parent != null) it.expireWith(parent) else it.expireWhen { project.isDisposed } }
			.finishOnUiThread(ModalityState.nonModal()) { if (it != null) it.navigate(true) else onMissing() }
			.submit(AppExecutorUtil.getAppExecutorService())
	}

	class ConsoleFilter(private val project: Project) : Filter {
		override fun applyFilter(line: String, entireLength: Int): Filter.Result? {
			val start = entireLength - line.length
			val items = PLACE.findAll(line).mapNotNull { match ->
				val (path, number) = match.destructured
				if (find(project, path) == null) return@mapNotNull null
				Filter.ResultItem(start + match.range.first, start + match.groups[2]!!.range.last + 1, HyperlinkInfo { navigate(it, path, number.toIntOrNull() ?: 1) })
			}.toList()
			return if (items.isEmpty()) null else Filter.Result(items)
		}
	}
}
