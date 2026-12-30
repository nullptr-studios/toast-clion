package es.nullptr.toast.uid

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.application.QueryExecutorBase
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementResolveResult
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileSystemItem
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiPolyVariantReferenceBase
import com.intellij.psi.PsiReference
import com.intellij.psi.ResolveResult
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.MetaFile
import es.nullptr.toast.assets.Uid
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.tnode.TnodeFile
import es.nullptr.toast.tnode.TnodeNode
import es.nullptr.toast.tnode.TnodeUid

object UidNavigation {
	private val URI = Regex("[A-Za-z_][\\w.-]*://[\\w ./()+-]+")

	fun targets(project: Project, uid: String, near: PsiFile? = null): List<PsiElement> {
		val psi = PsiManager.getInstance(project)
		AssetIndex.of(project).byUid(uid)?.let { asset -> return listOfNotNull(psi.findFile(asset.file)) }
		(near as? TnodeFile)?.nodesWith(uid)?.takeIf { it.isNotEmpty() }?.let { return it }
		return NodeIndex.find(project, uid).filterValues { it.definitions.isNotEmpty() }.keys.sortedBy { it.path }
			.flatMap { (psi.findFile(it) as? TnodeFile)?.nodesWith(uid).orEmpty() }
	}

	fun tokenAt(text: CharSequence, offset: Int): String? {
		if (offset > text.length) return null
		val line = text.subSequence(text.lastIndexOf('\n', offset - 1) + 1, text.indexOf('\n', offset).let { if (it < 0) text.length else it }).toString()
		val at = offset - (text.lastIndexOf('\n', offset - 1) + 1)
		URI.findAll(line).firstOrNull { at in it.range.first..it.range.last + 1 }?.let { return it.value.trimEnd() }
		fun isPart(c: Char) = c.isLetterOrDigit() || c == '-' || c == '_'
		var from = at
		while (from > 0 && isPart(line[from - 1])) from--
		var to = at
		while (to < line.length && isPart(line[to])) to++
		return line.substring(from, to).takeIf(Uid::isValid)
	}

	fun inText(project: Project, text: String): List<PsiElement> {
		for (match in URI.findAll(text)) targetsOfUri(project, match.value).let { if (it.isNotEmpty()) return it }
		for (match in Regex("(?<![\\w-])[\\w-]{${Uid.LENGTH}}(?![\\w-])").findAll(text)) {
			if (Uid.isValid(match.value)) targets(project, match.value).let { if (it.isNotEmpty()) return it }
		}
		return emptyList()
	}

	fun targetsOfUri(project: Project, uri: String): List<PsiElement> {
		val file = generateSequence(uri.trim()) { it.substringBeforeLast(' ', "").ifEmpty { null } }.firstNotNullOfOrNull { ToastProject.of(project).fileOf(it.trimEnd('.', ')', '(')) } ?: return emptyList()
		return listOfNotNull(PsiManager.getInstance(project).findFile(file))
	}
}

class UidReference(element: TnodeUid) : PsiPolyVariantReferenceBase<TnodeUid>(element, TextRange(0, element.textLength), true) {
	override fun multiResolve(incomplete: Boolean): Array<ResolveResult> =
		UidNavigation.targets(element.project, element.uid, element.containingFile.originalFile).map { PsiElementResolveResult(it) }.toTypedArray()

	override fun handleElementRename(name: String): PsiElement = element
	override fun bindToElement(target: PsiElement): PsiElement = element
	override fun getVariants(): Array<Any> = emptyArray()
}

class UidGotoDeclaration : GotoDeclarationHandler {
	override fun getGotoDeclarationTargets(element: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
		val file = element?.containingFile ?: return null
		if (file is TnodeFile || ToastProject.of(file.project).manifest == null) return null
		val token = UidNavigation.tokenAt(editor.document.charsSequence, offset) ?: return null
		val targets = if (token.contains("://")) UidNavigation.targetsOfUri(file.project, token) else UidNavigation.targets(file.project, token)
		return targets.filter { it != file }.toTypedArray().ifEmpty { null }
	}
}

class UidUsages : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {
	override fun processQuery(parameters: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
		val target = parameters.elementToSearch
		val uid = when (target) {
			is TnodeNode -> target.uid
			is PsiFileSystemItem -> target.virtualFile?.let { AssetIndex.of(target.project).byFile(it)?.uid ?: if (MetaFile.isMeta(it)) MetaFile.read(it)?.uid else null }
			else -> null
		} ?: return
		val scope = parameters.effectiveSearchScope
		val psi = PsiManager.getInstance(target.project)
		for ((file, mentions) in NodeIndex.find(target.project, uid)) {
			if (!scope.contains(file)) continue
			if (target is TnodeNode && file != target.containingFile.originalFile.virtualFile && NodeIndex.find(target.project, uid, GlobalSearchScope.fileScope(target.project, file)).values.any { it.definitions.isNotEmpty() }) continue
			val tnode = psi.findFile(file) ?: continue
			for (offset in mentions.uses) {
				val reference = PsiTreeUtil.getParentOfType(tnode.findElementAt(offset), TnodeUid::class.java)?.reference ?: continue
				if (!consumer.process(reference)) return
			}
		}
	}
}
