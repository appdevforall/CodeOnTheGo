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

import com.itsaky.androidide.build.config.BuildConfig
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult

plugins {
	alias(libs.plugins.android.library)
	alias(libs.plugins.kotlin.compose)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.lsp.kotlin.shim"

	buildFeatures {
		compose = true
	}

	kotlin.compilerOptions {
		freeCompilerArgs.addAll("-Xcontext-parameters")
	}
}

dependencies {
	implementation(projects.actions)
	implementation(projects.lsp.api)
	implementation(projects.lsp.jvmSymbolIndex)
	implementation(projects.lsp.models)
	implementation(projects.editorApi)
	implementation(projects.eventbusEvents)
	implementation(projects.shared)
	implementation(projects.subprojects.projects)
	implementation(projects.subprojects.projectModels)

	implementation(projects.commonCompose)
	implementation(projects.lsp.refactorCore)
	implementation(projects.lsp.ui)

	implementation(platform(libs.compose.bom))
	implementation(libs.compose.runtime)
	implementation(libs.compose.ui)
	implementation(libs.compose.foundation)
	implementation(libs.compose.material3)
	implementation(libs.compose.ui.tooling.preview)
	debugImplementation(libs.compose.ui.tooling)

	implementation(libs.androidx.fragment.ktx)
	implementation(libs.androidx.lifecycle.runtime.ktx)
	implementation(libs.androidx.lifecycle.viewmodel.ktx)
	implementation(libs.androidx.lifecycle.runtime.compose)
	implementation(libs.google.material)

	implementation(libs.common.jsonrpc)
	implementation(libs.common.kotlin)
	implementation(libs.common.kotlin.coroutines.core)
	implementation(libs.common.kotlin.coroutines.android)
	implementation(libs.sentry.android.core)

	implementation(libs.composite.javac)

	compileOnly(projects.common)

	testImplementation(projects.testing.unit)
	testImplementation(projects.testing.lsp)
	testImplementation(libs.tests.kotlinx.coroutines)
}

val verifyNoKotlinCompiler by tasks.registering {
	description = "Fails if the Kotlin compiler, ktfmt or google-java-format reaches this module (ADFA-7712)."
	// Every variant, so a v7-, release- or instrumentation-only dependency cannot slip past.
	val configs =
		listOf("v7", "v8").flatMap { flavor ->
			listOf("Debug", "Release", "Instrumentation").flatMap { type ->
				listOf("RuntimeClasspath", "CompileClasspath").map { "$flavor$type$it" }
			}
		}
	val roots = configs.map { configurations.named(it).flatMap { c -> c.incoming.resolutionResult.rootComponent } }
	doLast {
		val banned = mutableListOf<String>()
		roots.forEach { root ->
			val seen = mutableSetOf<ResolvedComponentResult>()

			fun walk(c: ResolvedComponentResult) {
				if (!seen.add(c)) return
				when (val id = c.id) {
					is ProjectComponentIdentifier -> {
						// google-java-format arrives from the build-deps included build, as a project.
						if (id.projectPath == ":subprojects:kotlin-analysis-api" || id.projectPath == ":google-java-format") {
							banned += id.projectPath
						}
					}

					is ModuleComponentIdentifier -> {
						if (
							(id.group == "com.facebook" && id.module == "ktfmt") ||
							(id.group == "org.jetbrains.kotlin" && id.module.startsWith("kotlin-compiler")) ||
							id.group == "com.google.googlejavaformat"
						) {
							banned += id.displayName
						}
					}
				}
				c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { walk(it.selected) }
			}
			walk(root.get())
		}
		check(banned.isEmpty()) { "Kotlin compiler on the shim classpath: ${banned.distinct()}" }
	}
}
tasks.named("check") { dependsOn(verifyNoKotlinCompiler) }
tasks.named("preBuild") { dependsOn(verifyNoKotlinCompiler) }
