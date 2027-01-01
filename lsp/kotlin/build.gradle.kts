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

plugins {
	alias(libs.plugins.android.library)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.lsp.kotlin"

	kotlin.compilerOptions {
		freeCompilerArgs.addAll("-Xcontext-parameters")
	}
}

dependencies {
	api(projects.lsp.kotlinShim)

	implementation(projects.actions)
	implementation(projects.lsp.api)
	implementation(projects.lsp.jvmSymbolIndex)
	implementation(projects.lsp.models)
	implementation(projects.editorApi)
	implementation(projects.eventbusEvents)
	implementation(projects.subprojects.kotlinAnalysisApi)
	implementation(projects.shared)
	implementation(projects.subprojects.projects)
	implementation(projects.subprojects.projectModels)

	implementation(projects.lsp.refactorCore)
	implementation(projects.lsp.ui)

	implementation(libs.androidx.lifecycle.runtime.ktx)
	implementation(libs.androidx.lifecycle.viewmodel.ktx)
	implementation(libs.google.material)

	implementation(libs.common.jsonrpc)
	implementation(libs.common.kotlin)
	implementation(libs.common.kotlin.coroutines.core)
	implementation(libs.common.kotlin.coroutines.android)
	implementation(libs.sentry.android.core)

	implementation(libs.ktfmt) {
		exclude(group = "org.jetbrains.kotlin", module = "kotlin-compiler-embeddable")
		exclude(group = "com.google.googlejavaformat", module = "google-java-format")
		exclude(group = "com.google.guava", module = "guava")
		exclude(group = "net.java.dev.jna", module = "jna")
		exclude(group = "org.ec4j.core", module = "ec4j-core")
	}
	implementation(libs.composite.googleJavaFormat)
	implementation(libs.composite.javac)
	implementation(libs.google.guava)

	compileOnly(projects.common)

	testImplementation(projects.testing.lsp)
	testImplementation(libs.tests.kotlinx.coroutines)
}
