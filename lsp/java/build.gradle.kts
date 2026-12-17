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
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.lsp.java"
}

kapt {
	arguments {
		arg("eventBusIndex", "${BuildConfig.PACKAGE_NAME}.events.LspJavaEventsIndex")
	}
}

dependencies {

	kapt(projects.annotationProcessors)

	implementation(libs.androidide.ts)
	implementation(libs.androidide.ts.java)
	implementation(platform(libs.sora.bom))
	implementation(libs.common.editor)
	implementation(libs.common.javaparser)
	implementation(libs.androidx.annotation)
	implementation(libs.google.guava)
	implementation(libs.google.gson)

	compileOnly(libs.androidx.appcompat)
	compileOnly(libs.google.material)
	compileOnly(projects.actions)
	compileOnly(projects.common)

	implementation(projects.editorApi)
	implementation(projects.resources)
	implementation(projects.lsp.api)
	implementation(projects.lsp.refactorCore)
	implementation(projects.lsp.ui)
	implementation(projects.lsp.jvmSymbolIndex)
	implementation(projects.subprojects.libjdwp)
	implementation(projects.subprojects.javacServices)
	implementation(projects.idetooltips)

	implementation(libs.composite.javac)
	implementation(libs.composite.javapoet)
	implementation(libs.composite.googleJavaFormat)

	implementation(libs.androidx.core.ktx)
	implementation(libs.common.kotlin)

	testImplementation(projects.testing.lsp)
	// Only KotlinCompilerNamesTest, which pins the debugger's copies of the compiler's names.
	testImplementation(projects.subprojects.kotlinAnalysisApi)
}
