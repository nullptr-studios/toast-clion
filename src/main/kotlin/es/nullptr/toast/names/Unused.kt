package es.nullptr.toast.names

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.psi.PsiManager
import com.intellij.usageView.UsageInfo
import com.intellij.usages.UsageInfo2UsageAdapter
import com.intellij.usages.UsageTarget
import com.intellij.usages.UsageViewManager
import com.intellij.usages.UsageViewPresentation
import com.intellij.usages.impl.rules.UsageType
import es.nullptr.toast.ToastScope
import es.nullptr.toast.assets.Asset
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.checks.Check
import es.nullptr.toast.checks.CheckedFile
import es.nullptr.toast.checks.Problem
import es.nullptr.toast.checks.Severity
import es.nullptr.toast.code.withoutComments
import es.nullptr.toast.lua.LuaScript
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.notify
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.project.isGenerated
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal fun withStrings(text: CharSequence, isLua: Boolean): String {
	val code = withoutComments(text, isLua)
	val out = StringBuilder(code)
	var at = 0
	while (at < text.length) {
		val c = code[at]
		if (c == '"' || c == '\'' && (isLua || at == 0 || !text[at - 1].isLetterOrDigit())) {
			var end = at + 1
			while (end < text.length && code[end] != c && text[end] != '\n') out[end] = text[end++]
			at = end + 1
		} else if (c != text[at]) {
			val long = LONG_STRING.matchAt(text, at)
			val comment = COMMENT.matchAt(text, at)
			val end = (long ?: comment)?.range?.last?.plus(1) ?: (at + 1)
			if (long != null || comment == null) for (i in at until end) out[i] = text[i]
			at = end
		} else at++
	}
	return out.toString()
}

private val LONG_STRING = Regex("\\[(=*)\\[[\\s\\S]*?(?:]\\1]|\\z)|R\"([^(\\s]*)\\([\\s\\S]*?(?:\\)\\2\"|\\z)")
private val COMMENT = Regex("--\\[(=*)\\[[\\s\\S]*?(?:]\\1]|\\z)|/\\*[\\s\\S]*?(?:\\*/|\\z)|(?://|--)[^\\n]*")

class UnusedMessages : Check {
	override fun appliesTo(extension: String) = extension == "lua" || extension in MessageScanner.CPP_FILES

	private class Declared(val name: String, val range: TextRange, val isEvent: Boolean, val body: TextRange?)

	override fun check(file: CheckedFile): List<Problem> {
		if (!ToastProject.of(file.project).isGame || isGenerated(file.project, file.file)) return emptyList()
		return declared(file).filter { !isUsed(file, it) }.map {
			Problem(it.range, if (it.isEvent) "Nothing sends or listens to the event “${it.name}”" else "Nothing listens to the signal “${it.name}”", Severity.UNUSED)
		}
	}

	private fun declared(file: CheckedFile): List<Declared> {
		if (file.extension == "lua") {
			val script = LuaScript.parse(file.text)
			return Regex("^[ \\t]*${Regex.escape(script.module)}[ \\t]*\\.[ \\t]*(\\w+)[ \\t]*=[ \\t]*Signal[ \\t]*\\.[ \\t]*create\\b", RegexOption.MULTILINE).findAll(script.code).map { it.groups[1]!! }
				.map { Declared(it.value, TextRange(it.range.first, it.range.last + 1), false, null) }.toList()
		}
		return CppCode.parse(file.text).classes.flatMap { type ->
			if (type.isEvent) listOf(Declared(type.name, type.range, true, TextRange(type.start, type.body.endOffset)))
			else if (type.isNode) type.members.filter { it.kind == MemberKind.SIGNAL }.map { Declared(it.name, it.range, false, null) }
			else emptyList()
		}
	}

	private fun isUsed(file: CheckedFile, declared: Declared): Boolean {
		if (declared.name.isEmpty()) return true
		return (WordIndex.files(file.project, listOf(declared.name)) + file.file).distinct().any { other ->
			ProgressManager.checkCanceled()
			val text = if (other == file.file) file.text else textOf(other)
			val code = when (other.extension?.lowercase()) {
				"lua" -> withStrings(text, true)
				in MessageScanner.CPP_FILES -> withStrings(text, false)
				else -> text
			}
			find(code, declared.name).any { range -> !(other == file.file && (range == declared.range || declared.body?.contains(range) == true)) && (declared.isEvent || !FIRE.matchesAt(code, range.endOffset)) }
		}
	}

	private companion object {
		val FIRE = Regex("\\s*[.:]\\s*fire\\s*\\(")
	}
}

class UnusedAssets(private val project: Project) {
	private val toast = ToastProject.of(project)

	fun find(): List<Asset> {
		val dir = toast.dir ?: return emptyList()
		val all = AssetIndex.of(project).all
		if (all.isEmpty()) return emptyList()
		val byUid = all.groupBy { it.uid }
		val byWord = all.groupBy { asset -> asset.file.nameWithoutExtension.takeWhile(WordIndex::isPart) }
		val left = all.toMutableSet()
		VfsUtilCore.visitChildrenRecursively(dir, object : VirtualFileVisitor<Unit>() {
			override fun visitFile(file: VirtualFile): Boolean {
				ProgressManager.checkCanceled()
				if (left.isEmpty() || file.name.startsWith(".git") || isGenerated(project, file)) return false
				if (file.isDirectory || file.extension?.lowercase() in MEDIA) return true
				if (file.length > LIMIT) inParts(file) { look(file, it) } else read(file)?.let { look(file, it) }
				return true
			}

			private fun look(file: VirtualFile, text: String) {
				fun use(asset: Asset) {
					if (asset.file != file && asset.meta != file) left -= asset
				}
				for (match in UID.findAll(text)) byUid[Uid.canonical(match.value)]?.forEach(::use)
				val words = HashSet<String>()
				WORD.findAll(text).mapTo(words) { it.value }
				for (word in words + "") for (asset in byWord[word].orEmpty()) if (asset in left && isNamed(asset, text)) use(asset)
				for (match in URI.findAll(text)) if (match.value.length > match.value.indexOf("://") + 3) left.filter { it.uri.startsWith(match.value) }.forEach(::use)
			}
		})
		return all.filter { it in left }
	}

	private fun isNamed(asset: Asset, text: String): Boolean {
		val name = asset.file.name
		val stem = asset.file.nameWithoutExtension
		return name in text || "/$stem" in text || "\"$stem\"" in text || "'$stem'" in text || "Schemas.$stem" in text
	}

	private fun inParts(file: VirtualFile, look: (String) -> Unit) = try {
		file.inputStream.use { stream ->
			var end = ByteArray(0)
			while (true) {
				ProgressManager.checkCanceled()
				val part = stream.readNBytes(PART)
				if (part.isEmpty()) break
				look(String(end + part, Charsets.ISO_8859_1))
				end = part.copyOfRange(maxOf(0, part.size - OVERLAP), part.size)
			}
		}
	} catch (_: IOException) {
	}

	private fun read(file: VirtualFile): String? = try {
		when (file.extension?.lowercase()) {
			"lua" -> withStrings(textOf(file), true)
			in MessageScanner.CPP_FILES -> withStrings(textOf(file), false)
			else -> if (file.fileType.isBinary) String(file.contentsToByteArray(), Charsets.ISO_8859_1) else textOf(file).toString()
		}
	} catch (_: IOException) {
		null
	}

	private companion object {
		const val LIMIT = 20_000_000L
		const val PART = 4_000_000
		const val OVERLAP = 1000
		val MEDIA = setOf("png", "jpg", "jpeg", "tga", "dds", "ktx", "ktx2", "hdr", "exr", "bmp", "wav", "ogg", "mp3", "flac", "ttf", "otf", "dll", "so", "exe", "pdb", "lib", "a", "o", "obj")
		val UID = Regex("(?<![\\w-])[\\w-]{${Uid.LENGTH}}(?![\\w-])")
		val WORD = Regex("\\w+")
		val URI = Regex("\\w+://[^\"'\\s\\])},;]*")
	}
}

class FindUnusedAssetsAction : DumbAwareAction() {
	override fun getActionUpdateThread() = ActionUpdateThread.BGT

	override fun update(event: AnActionEvent) {
		event.presentation.isEnabledAndVisible = event.project?.let { ToastProject.of(it).manifest } != null
	}

	override fun actionPerformed(event: AnActionEvent) {
		val project = event.project ?: return
		ToastScope.of(project).launch {
			val usages = withBackgroundProgress(project, "Finding unused assets") {
				smartReadAction(project) { UnusedAssets(project).find().mapNotNull { asset -> PsiManager.getInstance(project).findFile(asset.file)?.let { Unused(it, asset.type) } } }
			}
			withContext(Dispatchers.EDT) {
				if (usages.isEmpty()) return@withContext notify(project, "No unused assets", "Something uses every asset of this project.", NotificationType.INFORMATION)
				UsageViewManager.getInstance(project).showUsages(UsageTarget.EMPTY_ARRAY, usages.toTypedArray(), UsageViewPresentation().apply {
					tabText = "Unused Assets"
					targetsNodeText = "Assets"
					codeUsagesString = "Nothing in this project uses these by uid, URI or name"
					isCodeUsages = false
				})
			}
		}
	}

	private class Unused(file: com.intellij.psi.PsiFile, private val type: String) : UsageInfo2UsageAdapter(UsageInfo(file)) {
		override fun getUsageType() = UsageType { type.replaceFirstChar(Char::uppercase) }
	}
}
