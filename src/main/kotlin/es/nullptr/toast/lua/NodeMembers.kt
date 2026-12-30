package es.nullptr.toast.lua

import com.intellij.icons.AllIcons
import com.intellij.lua.resolve.LuaDecl
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.impl.FakePsiElement
import com.intellij.util.concurrency.AppExecutorUtil
import es.nullptr.toast.hierarchy.NodeFunctions
import es.nullptr.toast.project.ToastProject
import es.nullptr.toast.reflect.NodeType
import javax.swing.Icon

object NodeMembers {
	class BuiltIn(val parameters: String?, val type: String) {
		internal val shape: Shape by lazy {
			val returned = Shape.parse(type) ?: Shape.Named("any")
			parameters?.let { all -> Shape.Function(all.trim('(', ')').split(", ").filter(String::isNotEmpty).map { it to Shape.Named("any") }, listOf(returned)) } ?: returned
		}
	}

	val BUILT_IN = mapOf(
		"exists" to BuiltIn("()", "boolean"),
		"name" to BuiltIn("()", "string"),
		"uid" to BuiltIn("()", "integer"),
		"playMode" to BuiltIn("()", "PlayMode"),
		"find" to BuiltIn("(query)", "Node?"),
		"search" to BuiltIn("(query)", "Node[]"),
		"parent" to BuiltIn("()", "Node?"),
		"root" to BuiltIn("()", "Node"),
		"searchType" to BuiltIn("(type)", "Node[]"),
		"getChildren" to BuiltIn("(type)", "Node[]"),
		"create" to BuiltIn("(type)", "Node?"),
		"addDependsOn" to BuiltIn("(other)", "nil"),
		"interactsWith" to BuiltIn("(other)", "nil"),
		"call" to BuiltIn("(method, ...)", "any"),
		"enabled" to BuiltIn("(value)", "boolean?"),
		"listener" to BuiltIn(null, "EventListener"),
	)

	internal fun declaration(member: LuaMemberInfo, file: PsiFile): LuaDecl {
		val function = member.shape as? Shape.Function
		val type = when {
			function != null -> function.returns.joinToString(", ").ifEmpty { "nil" }
			else -> member.shape.toString()
		}
		val target = member.element ?: NodeMember(member.name, member.owner, file, function != null, member.find)
		val kind = if (function == null) LuaDecl.Kind.MODULE_FIELD else LuaDecl.Kind.METHOD
		return LuaDecl(member.name, target, kind, member.owner, type, function?.parameters?.joinToString(", ", "(", ")") { it.first })
	}

	fun luaPath(type: String) = type.removePrefix("toast::").replace("::", ".")

	fun declaration(project: Project, type: NodeType, name: String) =
		NodeFunctions.declaration(project, type.sourceFile, Regex("\\b(${Regex.escape(name)})\\s*(?:=|;|\\{|\\[)"))

	fun place(project: Project, type: String, header: String) =
		NodeFunctions.declaration(project, header, Regex("\\b(?:class|struct)\\b(?:\\s*\\[\\[.*?]])?[^;{:]*?\\b(${Regex.escape(ScriptNode.luaName(type))})\\s*(?:final\\s*)?[:{]"))

	fun builtIn(project: Project, name: String): OpenFileDescriptor? {
		val file = ToastProject.of(project).dir?.findFileByRelativePath(".toast/lua/node.d.lua") ?: return null
		val match = Regex("^(?:function NodeProxy:|---@field )(${Regex.escape(name)})\\b", RegexOption.MULTILINE).find(LoadTextUtil.loadText(file)) ?: return null
		return OpenFileDescriptor(project, file, match.groups[1]!!.range.first)
	}
}

class NodeMember(private val member: String, val owner: String, private val file: PsiFile, private val isMethod: Boolean, private val find: (Project) -> OpenFileDescriptor?) : FakePsiElement() {
	fun target(): OpenFileDescriptor? = find(project)

	override fun getName() = member
	override fun getParent(): PsiElement = file
	override fun canNavigate() = true
	override fun canNavigateToSource() = true

	override fun navigate(requestFocus: Boolean) {
		ReadAction.nonBlocking<OpenFileDescriptor?> { target() }.expireWhen(project::isDisposed)
			.finishOnUiThread(ModalityState.defaultModalityState()) { it?.navigate(requestFocus) }
			.submit(AppExecutorUtil.getAppExecutorService())
	}

	override fun getPresentation() = object : ItemPresentation {
		override fun getPresentableText() = member
		override fun getLocationString() = owner
		override fun getIcon(unused: Boolean): Icon = if (isMethod) AllIcons.Nodes.Method else AllIcons.Nodes.Field
	}

	override fun equals(other: Any?) = other is NodeMember && other.member == member && other.owner == owner && other.file == file
	override fun hashCode() = 31 * member.hashCode() + owner.hashCode()
}
