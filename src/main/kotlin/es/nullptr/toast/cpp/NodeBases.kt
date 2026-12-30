package es.nullptr.toast.cpp

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.TextFieldWithAutoCompletion
import com.intellij.ui.TextFieldWithAutoCompletionListProvider
import es.nullptr.toast.reflect.ReflectDatabase
import es.nullptr.toast.view.NodeIcons
import javax.swing.Icon

data class NodeBase(val name: String, val header: String?, val isOwn: Boolean, val icon: Icon) {
	val shortName: String get() = name.substringAfterLast("::")
}

object NodeBases {
	private val ALWAYS = mapOf("toast::Node" to "toast/world/node.hpp", "toast::Node3D" to "toast/world/node_3d.hpp")

	fun of(project: Project): List<NodeBase> {
		val own = NodeClasses.all(project).associate { it.type.fullName to NodeClasses.includePath(project, it.header) }
		val built = ReflectDatabase.of(project).types.values.filter { it.name !in own && it.sourceFile.isNotEmpty() }.associate { it.name to it.sourceFile.replace('\\', '/') }
		val all = (ALWAYS + built).map { (name, header) -> NodeBase(name, header, false, NodeIcons.of(project, name)) } + own.map { (name, header) -> NodeBase(name, header, true, NodeIcons.of(project, name)) }
		return all.sortedWith(compareBy({ !it.isOwn }, { it.shortName }))
	}

	fun find(bases: List<NodeBase>, text: String): NodeBase? = bases.firstOrNull { it.name == text.trim() } ?: bases.filter { it.shortName == text.trim() }.singleOrNull()
}

internal fun nodeField(project: Project, bases: List<NodeBase>, value: String, withNamespace: Boolean) = TextFieldWithAutoCompletion(project, object : TextFieldWithAutoCompletionListProvider<NodeBase>(bases) {
	override fun getLookupString(item: NodeBase) = if (withNamespace) item.name else item.shortName
	override fun getIcon(item: NodeBase) = item.icon
	override fun getTypeText(item: NodeBase) = if (withNamespace) null else item.name.substringBeforeLast("::", "")
	override fun createPrefixMatcher(prefix: String) = com.intellij.codeInsight.completion.PlainPrefixMatcher(prefix)
	override fun getPrefix(text: String, offset: Int) = text.substring(0, offset)
}, true, value)

internal abstract class FormDialog(project: Project, title: String) : DialogWrapper(project) {
	abstract val form: DialogPanel

	init {
		this.title = title
	}

	protected fun start() {
		init()
		startTrackingValidation()
	}

	protected abstract fun problem(): ValidationInfo?

	final override fun createCenterPanel() = form
	final override fun doValidate() = problem()
}
