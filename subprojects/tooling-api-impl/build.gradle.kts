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

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import com.itsaky.androidide.build.config.BuildConfig
import javax.inject.Inject

@Suppress("JavaPluginLanguageLevel")
plugins {
	alias(libs.plugins.shadow)
	id("java-library")
	alias(libs.plugins.kotlin.kapt)
	alias(libs.plugins.kotlin.jvm)
}

tasks.withType<Jar> {
	manifest { attributes("Main-Class" to "org.appdevforall.codeonthego.tooling.impl.Main") }
}

// A Delete task, not the script's delete {}: that one runs while configuring, so a build
// that reuses the configuration cache would leave the previous tooling-api-all.jar behind.
tasks.register<Delete>("deleteExistingJarFiles") {
	delete(project.layout.buildDirectory.dir("libs"))
}

interface InjectedFileSystemOperations {
	@get:Inject
	val fs: FileSystemOperations
}

tasks.register("copyJar") {
	// Task.project is deprecated at execution time, so resolve the directory while configuring.
	val libsDir = project.layout.buildDirectory.dir("libs")
	// The script's copy {} would make the action capture the script, which the
	// configuration cache cannot serialize.
	val fs = project.objects.newInstance<InjectedFileSystemOperations>().fs
	doLast {
		fs.copy {
			from(libsDir)
			into(libsDir)
			include("*-all.jar")
			rename { "tooling-api-all.jar" }
		}
	}
}

project.tasks.getByName<Jar>("jar") {
	dependsOn("deleteExistingJarFiles")
	finalizedBy("shadowJar")
	entryCompression = ZipEntryCompression.STORED
}

project.tasks.getByName<ShadowJar>("shadowJar") {
	finalizedBy("copyJar")
	entryCompression = ZipEntryCompression.STORED

	// httpclient's public-suffix cookie-domain data, pulled in transitively via sdklib; unused,
	// no code touches Apache HttpClient directly. Guards against ADFA-4202 regressing into this
	// shadow jar, which app/build.gradle.kts's packaging.resources.excludes cannot reach.
	exclude("mozilla/public-suffix-list.txt")

	// kotlinx-coroutines debug-agent resource (ADFA-4996); the app packaging excludes cannot reach this jar.
	exclude("DebugProbesKt.bin")
}

dependencies {
	kapt(libs.google.auto.service)

	api(projects.subprojects.toolingApi)

	implementation(projects.buildInfo)
	implementation(projects.shared)
	implementation(projects.subprojects.projectModels)

	implementation(libs.androidx.annotation)
	implementation(libs.common.jkotlin)
	implementation(libs.google.auto.service.annotations)
	implementation(libs.xml.xercesImpl)
	implementation(libs.xml.apis)
	implementation(libs.tooling.gradleApi)

	testImplementation(projects.testing.tooling)

	runtimeOnly(libs.tooling.slf4j)
}
