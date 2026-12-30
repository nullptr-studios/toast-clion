import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
	id("org.jetbrains.kotlin.jvm") version "2.4.21"
	id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "es.nullptr.toast"
version = providers.gradleProperty("pluginVersion").get()

repositories {
	mavenCentral()
	intellijPlatform { defaultRepositories() }
}

val installed: Provider<String> = providers.gradleProperty("clionPath").map { it.trim() }.filter { it.isNotEmpty() }.orElse(
	providers.provider {
		listOf("C:/Program Files/JetBrains", "/opt", System.getProperty("user.home") + "/.local/share/JetBrains/Toolbox/apps")
			.flatMap { file(it).listFiles().orEmpty().toList() }
			.filter { it.name.lowercase().startsWith("clion") && File(it, "product-info.json").isFile }
			.maxByOrNull { it.name }?.path ?: error("No CLion found, set clionPath in gradle.properties")
	})

dependencies {
	intellijPlatform {
		val version = providers.gradleProperty("clionVersion").orNull
		if (version != null) clion(version) else local(installed)
		bundledPlugin("org.toml.lang")
		plugins("com.intellij.lua:263.9005.99", "io.xmake:1.4.25")
		bundledModules(
			"intellij.platform.dap", "intellij.platform.dap.protocol",
			"intellij.platform.debugger", "intellij.platform.debugger.impl", "intellij.platform.debugger.impl.shared", "intellij.platform.debugger.impl.ui",
			"intellij.platform.execution", "intellij.platform.ssh.core", "intellij.platform.externalSystem", "intellij.platform.externalSystem.impl", "intellij.platform.execution.impl", "intellij.platform.buildView",
			"intellij.cidr.workspaceModel")
	}
}

kotlin {
	jvmToolchain(25)
	compilerOptions { jvmDefault = JvmDefaultMode.NO_COMPATIBILITY }
}

intellijPlatform {
	pluginConfiguration {
		ideaVersion {
			sinceBuild = "263"
			untilBuild = provider { null }
		}
	}
	buildSearchableOptions = false
	pluginVerification { ides {
			val version = providers.gradleProperty("clionVersion").orNull
			if (version != null) create(IntelliJPlatformType.CLion, version) else local(installed)
		} }
}
