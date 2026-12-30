/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

@file:Suppress("UnstableApiUsage")

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
	includeBuild("composite-builds/build-logic") {
		name = "build-logic"
	}
	includeBuild("plugin-api/plugin-builder") {
		name = "plugin-builder"
	}

	repositories {
		gradlePluginPortal()
		google()
		mavenCentral()
	}
}

dependencyResolutionManagement {
	val dependencySubstitutions =
		mapOf(
			"build-deps" to
				arrayOf(
					"appintro",
					"fuzzysearch",
					"google-java-format",
					"java-compiler",
					"javac",
					"javapoet",
					"jaxp",
					"jdk-compiler",
					"jdk-jdeps",
					"jdt",
					"layoutlib-api",
					"treeview",
				),
			"build-deps-common" to
				arrayOf(
					"constants",
					"desugaring-core",
				),
		)

	for ((build, modules) in dependencySubstitutions) {
		includeBuild("composite-builds/$build") {
			this.name = build
			dependencySubstitution {
				for (module in modules) {
					substitute(module("com.itsaky.androidide.build:$module"))
						.using(project(":$module"))
				}
			}
		}
	}

	repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
	repositories {
		google()
		mavenCentral()
		maven { url = uri("https://jitpack.io") }
	}
}

FDroidConfig.load(rootDir)

if (FDroidConfig.hasRead && FDroidConfig.isFDroidBuild) {
	gradle.rootProject {
		val regex = Regex("^v\\d+\\.?\\d+\\.?\\d+-\\w+")

		val simpleVersion =
			regex.find(FDroidConfig.fDroidVersionName!!)?.value
				?: throw IllegalArgumentException(
					"Invalid version '${FDroidConfig.fDroidVersionName}. Version name must have semantic version format.'",
				)

		project.setProperty("version", simpleVersion)
	}
}

rootProject.name = "AndroidIDE"

include(
	":annotation-processors",
	":annotation-processors-ksp",
	":annotations",
	":actions",
	":app",
	":build-info",
	":cogo-sqlite",
	":common",
	":common-compose",
	":common-ui",
	":editor",
	":editor-api",
	":editor-treesitter",
	":eventbus",
	":eventbus-android",
	":eventbus-events",
	":git-core",
	":gradle-plugin",
	":gradle-plugin-config",
	":idetooltips",
	":lexers",
	":logger",
	":logsender",
	":logsender-sample",
	":lookup",
	":preferences",
	":resources",
	":security",
	":shared",
	":templates-api",
	":templates-impl",
	":treeview",
	":uidesigner",
	":xml-inflater",
	":lsp:api",
	":lsp:external",
	":lsp:models",
	":lsp:indexing",
	":lsp:java",
	":lsp:java-api",
	":lsp:java-compiler-impl",
	":lsp:jvm-symbol-index",
	":lsp:jvm-symbol-models",
	":lsp:kotlin",
	":lsp:refactor-core",
	":lsp:ui",
	":lsp:xml",
	":profiler",
	":quickbuild:core",
	":quickbuild:daemon",
	":quickbuild:protocol",
	":quickbuild:runtime",
	":subprojects:aapt2-proto",
	":subprojects:aaptcompiler",
	":subprojects:builder-model-impl",
	":subprojects:flamegraph",
	":subprojects:flashbar",
	":subprojects:framework-stubs",
	":subprojects:hidden-apis",
	":subprojects:hidden-apis-compat",
	":subprojects:java-compiler-carrier",
	":subprojects:javac-fs",
	":subprojects:javac-services",
	":subprojects:kotlin-analysis-api",
	":subprojects:libjdwp",
	":subprojects:pebble",
	":subprojects:privileged-services",
	":subprojects:projects",
	":subprojects:project-models",
	":subprojects:shizuku-aidl",
	":subprojects:shizuku-api",
	":subprojects:shizuku-common",
	":subprojects:shizuku-manager",
	":subprojects:shizuku-provider",
	":subprojects:shizuku-server",
	":subprojects:shizuku-server-shared",
	":subprojects:shizuku-shared",
	":subprojects:shizuku-starter",
	":subprojects:sqlite-android",
	":subprojects:sqlite-debugger",
	":subprojects:sqlite-js",
	":subprojects:sqlite-rewrite-runtime",
	":subprojects:tooling-api",
	":subprojects:tooling-api-events",
	":subprojects:tooling-api-impl",
	":subprojects:tooling-api-model",
	":subprojects:tree-sitter-javascript",
	":subprojects:xml-dom",
	":subprojects:xml-utils",
	":termux:termux-app",
	":termux:termux-emulator",
	":termux:termux-shared",
	":termux:termux-view",
	":testing:android",
	":testing:common",
	":testing:lsp",
	":testing:tooling",
	":testing:unit",
	":plugin-api",
	":plugin-api:plugin-builder",
	":plugin-manager",
	":floating-window",
)

object FDroidConfig {
	var hasRead: Boolean = false
		private set

	var isFDroidBuild: Boolean = false
		private set

	var fDroidVersionName: String? = null
		private set

	var fDroidVersionCode: Int? = null
		private set

	const val PROP_FDROID_BUILD = "ide.build.fdroid"
	const val PROP_FDROID_BUILD_VERSION = "ide.build.fdroid.version"
	const val PROP_FDROID_BUILD_VERCODE = "ide.build.fdroid.vercode"

	fun load(rootDir: File) {
		val propsFile = File(rootDir, "fdroid.properties")
		if (!propsFile.exists() || !propsFile.isFile) {
			hasRead = true
			isFDroidBuild = false
			return
		}

		val properties =
			propsFile.let { props ->
				java.util.Properties().also {
					it.load(props.reader())
				}
			}

		hasRead = true
		isFDroidBuild = properties.getProperty(PROP_FDROID_BUILD, null).toBoolean()

		fDroidVersionName = properties.getProperty(PROP_FDROID_BUILD_VERSION, null)
		fDroidVersionCode = properties.getProperty(PROP_FDROID_BUILD_VERCODE, null)?.toInt()
	}
}
