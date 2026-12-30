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
	alias(libs.plugins.android.legacy.kapt)
	alias(libs.plugins.kotlin.compose)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.lsp.kotlin"

	// Compose (ADR 0009) is still needed here for the extract-method sheet and MethodSignature.
	// New refactoring sheets belong in `:lsp:ui`, where the extract-variable sheet now lives: the
	// shared UI module ADR 0013 said to reconsider once the surface was known.
	buildFeatures {
		compose = true
	}

	kotlin.compilerOptions {
		freeCompilerArgs.addAll("-Xcontext-parameters")
	}
}

kapt {
	arguments {
		arg("eventBusIndex", "${BuildConfig.PACKAGE_NAME}.events.LspKotlinEventsIndex")
	}
}

dependencies {
	kapt(projects.annotationProcessors)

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

	implementation(libs.ktfmt) {
		exclude(group = "org.jetbrains.kotlin", module = "kotlin-compiler-embeddable")
		exclude(group = "com.google.googlejavaformat", module = "google-java-format")
		exclude(group = "com.google.guava", module = "guava")
		exclude(group = "net.java.dev.jna", module = "jna")
		exclude(group = "org.ec4j.core", module = "ec4j-core")
	}
	// ktfmt lays code out with google-java-format's classes but never calls its Java parser, so the javac
	// fork stays out of the app (docs/adr/0021).
	implementation(libs.composite.googleJavaFormat) {
		exclude(module = "jdk-compiler")
	}
	implementation(libs.composite.javaCompiler)
	implementation(libs.google.guava)

	compileOnly(projects.common)

	testImplementation(projects.testing.lsp)
	testImplementation(libs.tests.kotlinx.coroutines)
}
