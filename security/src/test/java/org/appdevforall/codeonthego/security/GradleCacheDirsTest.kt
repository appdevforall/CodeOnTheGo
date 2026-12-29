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
package org.appdevforall.codeonthego.security

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GradleCacheDirsTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private fun dir(path: String): File = File(tmp.root, path).apply { mkdirs() }

	private fun file(path: String) = File(tmp.root, path).apply { parentFile!!.mkdirs() }.writeText("x")

	@Test
	fun `a module's build folder beside its build script is a cache`() {
		file("MyApp/app/build.gradle.kts")
		assertThat(GradleCacheDirs.isCache(dir("MyApp/app/build"))).isTrue()
	}

	@Test
	fun `the project's build and gradle folders beside the settings script are caches`() {
		file("MyApp/settings.gradle")
		assertThat(GradleCacheDirs.isCache(dir("MyApp/build"))).isTrue()
		assertThat(GradleCacheDirs.isCache(dir("MyApp/.gradle"))).isTrue()
	}

	@Test
	fun `a source package named build is not a cache`() {
		file("MyApp/app/build.gradle.kts")
		assertThat(GradleCacheDirs.isCache(dir("MyApp/app/src/main/java/com/example/build"))).isFalse()
	}

	@Test
	fun `a project named build is not a cache`() {
		file("CodeOnTheGoProjects/build/settings.gradle.kts")
		assertThat(GradleCacheDirs.isCache(dir("CodeOnTheGoProjects/build"))).isFalse()
	}

	@Test
	fun `a module named build, with its own build script, is not a cache`() {
		file("MyApp/settings.gradle.kts")
		file("MyApp/build/build.gradle.kts")
		assertThat(GradleCacheDirs.isCache(dir("MyApp/build"))).isFalse()
	}

	@Test
	fun `the IDE's cg folder is not a cache`() {
		file("MyApp/settings.gradle.kts")
		assertThat(GradleCacheDirs.isCache(dir("MyApp/.cg"))).isFalse()
	}
}
