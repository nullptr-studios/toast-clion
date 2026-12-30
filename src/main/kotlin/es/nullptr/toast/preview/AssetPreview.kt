package es.nullptr.toast.preview

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.model.Pointer
import com.intellij.openapi.application.readAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import es.nullptr.toast.assets.AssetIndex
import es.nullptr.toast.assets.Meta
import es.nullptr.toast.assets.MetaFile
import es.nullptr.toast.debug.DebugSetup
import es.nullptr.toast.messages.MessageScanner
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.tnode.TnodeFile
import es.nullptr.toast.uid.UidNavigation
import es.nullptr.toast.view.NodeIcons
import es.nullptr.toast.view.FileIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

class AssetPreviewProvider : DocumentationTargetProvider {
	override fun documentationTargets(file: PsiFile, offset: Int): List<DocumentationTarget> {
		if (file.originalFile.virtualFile?.extension?.lowercase() !in EXTENSIONS || ToastProject.of(file.project).manifest == null) return emptyList()
		val token = UidNavigation.tokenAt(file.viewProvider.contents, offset) ?: return emptyList()
		val asset = if ("://" in token) UidNavigation.targetsOfUri(file.project, token).filterIsInstance<PsiFile>().firstOrNull()?.virtualFile else AssetIndex.of(file.project).byUid(token)?.file
		return listOfNotNull(asset?.let { AssetPreview(file.project, it) })
	}

	private companion object {
		val EXTENSIONS = MessageScanner.CPP_FILES + "lua" + "tnode"
	}
}

class AssetPreview(private val project: Project, private val file: VirtualFile) : DocumentationTarget {
	private class Row(val name: String, val type: String, val depth: Int, val fullType: String)
	private class Facts(val uri: String, val meta: Meta?, val bytes: Long, val rows: List<Row>, val nodes: Int, val thumbnail: VirtualFile?, val folder: VirtualFile?)

	override fun createPointer(): Pointer<out DocumentationTarget> = Pointer { takeIf { file.isValid } }

	override fun computePresentation(): TargetPresentation = TargetPresentation.builder(file.name).icon(FileIcons.any(project, file)).locationText(uri()).presentation()

	override fun computeDocumentationHint(): String = StringUtil.escapeXmlEntities(uri())

	override val navigatable: Navigatable get() = OpenFileDescriptor(project, file)

	override fun computeDocumentation(): DocumentationResult = DocumentationResult.asyncDocumentation {
		content()?.let { DocumentationResult.documentation(it) }
	}

	private fun uri() = ToastProject.of(project).uriOf(file) ?: file.name

	suspend fun content(): String? {
		val facts = readAction { if (file.isValid) facts() else null } ?: return null
		val picture = withContext(Dispatchers.IO) {
			if (facts.rows.isNotEmpty()) ReflectDatabase.of(project).types
			picture(facts)
		}

		fun row(name: String, value: String?) = if (value.isNullOrEmpty()) HtmlChunk.empty() else HtmlChunk.tag("tr").children(
			DocumentationMarkup.SECTION_HEADER_CELL.child(HtmlChunk.text(name).wrapWith("p")), DocumentationMarkup.SECTION_CONTENT_CELL.addText(value))
		val html = StringBuilder()
		html.append(DocumentationMarkup.DEFINITION_ELEMENT.child(HtmlChunk.text(file.name).bold()))
		if (picture != null) html.append(DocumentationMarkup.CONTENT_ELEMENT.child(Pictures.html(picture.image, picture.image.width, picture.image.height)))
		if (facts.rows.isNotEmpty()) html.append(DocumentationMarkup.CONTENT_ELEMENT.children(nodes(facts)))
		html.append(DocumentationMarkup.SECTIONS_TABLE.children(
			row("Type:", facts.meta?.type), row("Size:", picture?.size?.takeIf { !picture.isThumbnail }?.let { "${it.width} × ${it.height}" }),
			row("File:", StringUtil.formatFileSize(facts.bytes)), row("URI:", facts.uri), row("UID:", facts.meta?.uid ?: "none yet")))
		return html.toString()
	}

	private fun nodes(facts: Facts): List<HtmlChunk> = facts.rows.map { row ->
		val icon = NodeIcons.of(project, row.fullType)
		HtmlChunk.div().children(HtmlChunk.raw("&nbsp;".repeat(row.depth * 4)), Pictures.html(Pictures.of(icon), icon.iconWidth, icon.iconHeight).attr("align", "middle"), HtmlChunk.nbsp(), HtmlChunk.text(row.name), HtmlChunk.nbsp(), DocumentationMarkup.GRAYED_ELEMENT.addText(row.type))
	} + if (facts.nodes > facts.rows.size) listOf(HtmlChunk.div().child(DocumentationMarkup.GRAYED_ELEMENT.addText("and ${facts.nodes - facts.rows.size} more"))) else emptyList()

	private fun facts(): Facts {
		val scene = PsiManager.getInstance(project).findFile(file) as? TnodeFile
		val nodes = scene?.nodes.orEmpty()
		val parents = nodes.mapNotNull { node -> node.uid?.let { it to node.parentUid } }.toMap()
		val rows = nodes.take(NODES).map { node ->
			val depth = generateSequence(node.parentUid) { parents[it] }.take(DEEPEST).count { it in parents }
			Row(node.name, node.typeName.substringAfterLast("::"), depth, node.typeName)
		}
		val meta = MetaFile.of(file)?.let(MetaFile::read)
		val folder = ToastProject.of(project).dir
		return Facts(uri(), meta, file.length, rows, nodes.size, meta?.let { folder?.findFileByRelativePath("$THUMBNAILS/${it.uid}.png") }, folder)
	}

	private class Shown(val image: BufferedImage, val size: Dimension, val isThumbnail: Boolean)

	private fun picture(facts: Facts): Shown? {
		if (facts.rows.isEmpty()) open { file.inputStream }?.use(Pictures::read)?.let { return Shown(it.image, it.size, false) }
		val uid = facts.meta?.uid ?: return null
		val stream = open { facts.thumbnail?.inputStream } ?: games(facts.folder).firstNotNullOfOrNull { game -> open { game.resolve("$THUMBNAILS/$uid.png").takeIf(Files::isRegularFile)?.let(Files::newInputStream) } }
		return stream?.use(Pictures::read)?.let { Shown(it.image, it.size, true) }
	}

	private fun games(folder: VirtualFile?): List<Path> = try {
		listOfNotNull(folder?.let { it.fileSystem.getNioPath(it) }, DebugSetup.game(project)?.let(Path::of)).distinct()
	} catch (_: InvalidPathException) {
		emptyList()
	}

	private fun open(how: () -> InputStream?): InputStream? = try {
		how()
	} catch (_: IOException) {
		null
	}

	private companion object {
		const val THUMBNAILS = ".toast/thumbnails"
		const val NODES = 8
		const val DEEPEST = 20
	}
}
