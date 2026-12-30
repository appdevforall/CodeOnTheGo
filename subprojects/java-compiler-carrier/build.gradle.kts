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

import com.android.build.api.artifact.SingleArtifact
import com.itsaky.androidide.build.config.BuildConfig
import com.itsaky.androidide.plugins.tasks.ListLibrariesTask

plugins {
	alias(libs.plugins.android.application)
}

android {
	namespace = "${BuildConfig.PACKAGE_NAME}.javacompilercarrier"

	// This APK is never installed -- only its classes.dex is read, by
	// JavaCompilerLoader in lsp:java. Shrinking/obfuscating it would require porting over the
	// javac fork's own keep rules for no benefit (see ADFA-3604 -- the same "ship intact rather
	// than shrink" call already made for the analogous Kotlin carrier, ADFA-5010).
	buildTypes {
		release {
			isMinifyEnabled = false
			isShrinkResources = false
		}
	}

	// The app's lint covers these modules, without failing the build. This one's would.
	lint {
		checkReleaseBuilds = false
	}
}

dependencies {
	implementation(projects.lsp.javaCompilerImpl)
}

// Libraries of the compiler that the app has too. The class loader asks this APK first, so the compiler
// would use a copy here, and its objects would not fit the app's own classes of the same name. The app's
// build fails if one comes back (see CheckJavaCompilerLibraries in app/build.gradle.kts), and a shrunk
// build if one of these is not in the app after all.
configurations.matching { it.name.endsWith("RuntimeClasspath") }.configureEach {
	listOf(
		"androidx.annotation",
		"androidx.databinding",
		"com.google.auto.service",
		"com.google.auto.value",
		"com.google.code.findbugs",
		"com.google.errorprone",
		"com.google.guava",
		"com.google.j2objc",
		"org.checkerframework",
		"org.jetbrains",
		"org.jetbrains.kotlin",
		"org.jspecify",
	).forEach { exclude(group = it) }
}

// Exposes the release variant's real APK output directory as a Provider, for app's
// copyJavaCompilerCarrierToAssets task -- consuming this via AGP's variant artifacts API (rather
// than a hardcoded path guessing the output filename) ties Gradle's dependency tracking to the
// actual producing task (packageV8Release), not just dependsOn ordering, which intermittently
// raced the file's own write-to-disk on some CI runs (ADFA-5053).
androidComponents {
	onVariants(selector().withBuildType("release")) { variant ->
		extensions.extraProperties["releaseApkOutputDir"] = variant.artifacts.get(SingleArtifact.APK)
		// For app's check that no library is in both APKs.
		val listLibraries =
			tasks.register<ListLibrariesTask>("list${variant.name.replaceFirstChar(Char::uppercaseChar)}Libraries") {
				root.set(variant.runtimeConfiguration.incoming.resolutionResult.rootComponent)
				libraries.set(layout.buildDirectory.file("intermediates/libraries/${variant.name}.txt"))
			}
		extensions.extraProperties["releaseLibraries"] = listLibraries.flatMap { it.libraries }
		// For app's keep rules: what these classes use in the app must survive its R8 run.
		extensions.extraProperties["releaseClasses"] =
			variant.runtimeConfiguration.incoming
				.artifactView { attributes { attribute(Attribute.of("artifactType", String::class.java), "android-classes-jar") } }
				.files
	}
}
