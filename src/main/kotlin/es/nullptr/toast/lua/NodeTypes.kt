package es.nullptr.toast.lua

import com.intellij.codeInspection.InspectionSuppressor
import com.intellij.codeInspection.SuppressQuickFix
import com.intellij.lua.environment.LuaEnvironmentProvider
import com.intellij.lua.psi.LuaElementTypes
import com.intellij.lua.psi.impl.LuaIndexExprImpl
import com.intellij.lua.psi.impl.LuaNameExprImpl
import com.intellij.lua.psi.impl.LuaParamNameDefImpl
import com.intellij.lua.resolve.LuaDecl
import com.intellij.lua.resolve.LuaDeclarations
import com.intellij.lua.settings.LuaSettings
import com.intellij.lua.settings.LuaVersion
import com.intellij.lua.types.LuaType
import com.intellij.lua.types.LuaTypeInference
import com.intellij.lua.types.LuaTypeProvider
import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.ui.EditorNotifications
import es.nullptr.toast.project.ToastProject

class NodeTypes : LuaTypeProvider {
	override fun typeOf(expr: PsiElement): LuaType? {
		if (expr !is LuaNameExprImpl && expr !is LuaIndexExprImpl && expr.node?.elementType !in VALUES) return null
		val file = expr.containingFile ?: return null
		if (!isScript(file.project, file.originalFile.virtualFile)) return null
		val values = Values.of(file)
		if (expr is LuaNameExprImpl && values.isTable(expr)) return null
		return when (val shape = values.of(expr)) {
			Shape.Self -> LuaType.Runtime(values.self.name, file.originalFile)
			is Shape.Global -> if (values.isHidden(shape)) LuaType.Runtime(shape.path, expr) else null
			is Shape.Code -> if (values.isFar(expr) && values.members(shape) != null) LuaType.Runtime(shape.toString(), expr) else null
			null, is Shape.Function, Shape.NUMBER, Shape.INTEGER, Shape.BOOLEAN, Shape.NIL, Shape.STRING -> null
			else -> if (values.members(shape) != null) LuaType.Runtime(shape.toString(), expr) else null
		}
	}

	override fun membersOf(type: LuaType, project: Project): List<LuaDecl>? {
		if (type !is LuaType.Runtime) return null
		val file = type.anchor.containingFile ?: return null
		if (!isScript(project, file.originalFile.virtualFile)) return null
		val values = Values.of(file)
		if (type.anchor !is PsiFile) return values.of(type.anchor)?.let(values::members)?.values?.map { NodeMembers.declaration(it, file.originalFile) }
		val own = LuaDeclarations.classMembers(file, LuaScript.of(file).module)
		val others = values.members(Shape.Self).orEmpty()
		val found = own.associateByTo(LinkedHashMap()) { it.name }
		for ((name, member) in others) if (name !in found || !values.isOwn(name)) found[name] = NodeMembers.declaration(member, file)
		return found.values.toList()
	}

	private companion object {
		val VALUES = setOf(LuaElementTypes.CALL_EXPR, LuaElementTypes.PAREN_EXPR, LuaElementTypes.BINARY_EXPR)
	}
}
class ScriptWarnings : InspectionSuppressor {
	override fun isSuppressedFor(element: PsiElement, toolId: String): Boolean {
		if (toolId != UNKNOWN_MEMBER && toolId != UNUSED_PARAMETER && toolId != AUTO_REQUIRE) return false
		val file = element.containingFile?.originalFile ?: return false
		if (!isScript(file.project, file.virtualFile)) return false
		return when (toolId) {
			UNKNOWN_MEMBER -> (element.parent as? LuaIndexExprImpl)?.let { it.firstChild?.text == "math" && it.name in LuaCompletion.ANGLES || LuaTypeInference.typeOf(it.firstChild) is LuaType.Runtime } == true
			UNUSED_PARAMETER -> isGiven(element, file)
			else -> true
		}
	}

	private fun isGiven(element: PsiElement, file: PsiFile): Boolean {
		val parameter = element as? LuaParamNameDefImpl ?: element.parent as? LuaParamNameDefImpl ?: return false
		if (parameter.name == "self") return true
		val script = LuaScript.parse(file.text)
		val function = script.functionAt(parameter.textRange.startOffset) ?: return false
		if (parameter.name !in function.parameters) return false
		return Regex("([\"'])${Regex.escape(function.name)}\\1").containsMatchIn(script.text)
	}

	override fun getSuppressActions(element: PsiElement?, toolId: String): Array<SuppressQuickFix> = SuppressQuickFix.EMPTY_ARRAY

	private companion object {
		const val UNKNOWN_MEMBER = "LuaUnknownMember"
		const val UNUSED_PARAMETER = "LuaUnusedParameter"
		const val AUTO_REQUIRE = "LuaAutoRequire"
	}
}

class ToastLua : LuaEnvironmentProvider {
	override fun isApplicable(project: Project) = !project.isDisposed && ToastProject.of(project).manifest != null
	override fun languageVersion(project: Project) = LuaVersion.LUA_5_4
}

class LuaVersionActivity : ProjectActivity {
	override suspend fun execute(project: Project) = choose(project)

	companion object {
		suspend fun choose(project: Project) {
			if (readAction { ToastProject.of(project).manifest } == null) return
			val settings = LuaSettings.getInstance(project)
			if (settings.dialectChosen) return
			settings.luaVersion = LuaVersion.LUA_5_4
			settings.dialectChosen = true
			EditorNotifications.getInstance(project).updateAllNotifications()
		}
	}
}
