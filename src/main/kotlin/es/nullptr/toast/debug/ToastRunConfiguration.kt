package es.nullptr.toast.debug

import com.intellij.execution.Executor
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.*
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.RunConfigurationWithSuppressedDefaultRunAction
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import es.nullptr.toast.ToastIcons
import es.nullptr.toast.editor.EditorInfo
import es.nullptr.toast.sdk.ToastSdk
import io.xmake.run.XMakeProfileRunConfiguration
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

class ToastConfigurationType : ConfigurationTypeBase("ToastEngine", "Toast Engine", "Debugs Lua and C++ in a running Toast Engine game or editor", ToastIcons.Configuration) {
	val factory: ConfigurationFactory = object : ConfigurationFactory(this) {
		override fun getId() = "ToastEngine"
		override fun getOptionsClass() = ToastOptions::class.java
		override fun createTemplateConfiguration(project: Project) = ToastRunConfiguration(project, this, "Toast Engine")
	}

	init {
		addFactory(factory)
	}

	companion object {
		fun create(project: Project, name: String): RunnerAndConfigurationSettings =
			RunManager.getInstance(project).createConfiguration(name, ConfigurationTypeUtil.findConfigurationType(ToastConfigurationType::class.java).factory)
	}
}

class ToastOptions : LocatableRunConfigurationOptions() {
	var game by string("")
	var sdk by string("")
	var target by string("")
	var profile by string("")
}

class ToastRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
	LocatableConfigurationBase<ToastOptions>(project, factory, name), RunConfigurationWithSuppressedDefaultRunAction, XMakeProfileRunConfiguration {

	override fun getOptions() = super.getOptions() as ToastOptions

	var game: String
		get() = options.game.orEmpty()
		set(value) {
			options.game = value
		}

	var sdk: String
		get() = options.sdk.orEmpty()
		set(value) {
			options.sdk = value
		}

	override var runTarget: String
		get() = options.target.orEmpty()
		set(value) {
			options.target = value
		}

	override var preferredBuildProfileId: String?
		get() = options.profile?.ifEmpty { null }
		set(value) {
			options.profile = value
		}

	fun gameFolder(): String = FileUtil.toSystemIndependentName(game.ifBlank { project.basePath.orEmpty() }).trimEnd('/')

	fun adapter(): Path? = ToastSdk.find("toast-dap", ToastSdk.candidates(sdk, EditorInfo.read(gameFolder())?.sdk))

	override fun getState(executor: Executor, environment: ExecutionEnvironment) = RunProfileState { _, _ -> null }

	override fun checkConfiguration() {
		val folder = try {
			Path.of(gameFolder())
		} catch (_: InvalidPathException) {
			throw RuntimeConfigurationError("The game's folder isn't a valid path")
		}
		if (DebugSetup.manifest(folder) == null) throw RuntimeConfigurationError("There's no .toast file in $folder. Pick the folder of a game")
		if (Files.exists(folder.resolve("xmake.lua"))) throw RuntimeConfigurationError("$folder is an extension, and those only run inside a game. Pick the folder of a game that uses it")
		if (adapter() == null) throw RuntimeConfigurationError(ToastSdk.missing("toast-dap", sdk))
	}

	override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = ToastSettingsEditor(project)

	override fun suggestedName() = "Toast Engine"
}

private class ToastSettingsEditor(project: Project) : SettingsEditor<ToastRunConfiguration>() {
	private val game = TextFieldWithBrowseButton().apply {
		addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Game").withDescription("The folder with the game's .toast file"))
	}
	private val sdk = TextFieldWithBrowseButton().apply {
		addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("SDK").withDescription("The folder with toast-dap in it"))
	}

	override fun createEditor() = panel {
		row("Game:") { cell(game).align(AlignX.FILL).applyToComponent { toolTipText = "Folder of the game to attach to. Empty for this project" } }
		row("SDK:") { cell(sdk).align(AlignX.FILL).applyToComponent { toolTipText = "Empty for the running editor's, or the one in TOAST_SDK" } }
	}

	override fun resetEditorFrom(configuration: ToastRunConfiguration) {
		game.text = configuration.game
		sdk.text = configuration.sdk
	}

	override fun applyEditorTo(configuration: ToastRunConfiguration) {
		configuration.game = game.text.trim()
		configuration.sdk = sdk.text.trim()
	}
}
