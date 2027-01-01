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
package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import com.sun.jdi.AbsentInformationException
import com.sun.jdi.Location
import com.sun.jdi.ObjectCollectedException
import com.sun.jdi.ReferenceType
import io.mockk.every
import io.mockk.mockk
import org.appdevforall.codeonthego.lsp.java.debug.utils.asLspLocation
import org.appdevforall.codeonthego.lsp.java.debug.utils.isKotlinType
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.ModuleProject
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class KotlinStopLocationTest {
	@get:Rule
	val sources = TemporaryFolder()

	private var previousWorkspace: Workspace? = null

	@Before
	fun setUp() {
		previousWorkspace = ProjectManagerImpl.getInstance().workspace
	}

	@After
	fun tearDown() {
		ProjectManagerImpl.getInstance().workspace = previousWorkspace
	}

	@Test
	fun `a stop in a Kotlin class without inlined code is shown in its file`() {
		val file = sources.newFolder("com", "example").resolve("Plain.kt").apply { writeText("package com.example\n") }
		openProjectWithSources()

		val location = stop(type("Java" to "com/example/Plain.kt"), "com/example/Plain.kt", line = 7).asLspLocation()

		assertThat(location.source.path).isEqualTo(file.absolutePath)
		assertThat(location.source.name).isEqualTo("Plain.kt")
		assertThat(location.line).isEqualTo(6)
	}

	@Test
	fun `a Kotlin class is recognized with and without inlined code`() {
		// The Kotlin stratum's path names a class, without a file extension.
		assertThat(type("Kotlin" to "com/example/Inlined", "Java" to "com/example/Inlined.kt").isKotlinType).isTrue()
		assertThat(type("Java" to "com/example/Plain.kt").isKotlinType).isTrue()
	}

	@Test
	fun `a Java class is not a Kotlin class`() {
		assertThat(type("Java" to "com/example/MainActivity.java").isKotlinType).isFalse()
	}

	@Test
	fun `a class that can't name its source is not a Kotlin class`() {
		assertThat(fake<ReferenceType> { _, _ -> throw AbsentInformationException() }.isKotlinType).isFalse()
		assertThat(fake<ReferenceType> { _, _ -> throw ObjectCollectedException() }.isKotlinType).isFalse()
	}

	private fun openProjectWithSources() {
		val module = mockk<ModuleProject>(relaxed = true) { every { getCompileSourceDirectories() } returns setOf(sources.root) }
		ProjectManagerImpl.getInstance().workspace = mockk(relaxed = true) { every { subProjects } returns listOf(module) }
	}

	/** A class with these source paths by stratum. */
	private fun type(vararg paths: Pair<String, String>): ReferenceType =
		fake { method, stratum ->
			when (method) {
				"availableStrata" -> paths.map { it.first }
				"sourcePaths" -> listOf(paths.toMap().getValue(stratum as String))
				else -> error("Unexpected call: $method")
			}
		}

	/** Gives the same answer for every stratum, as JDI does for a class that has only one. */
	private fun stop(
		type: ReferenceType,
		sourcePath: String,
		line: Int,
	): Location =
		fake { method, _ ->
			when (method) {
				"declaringType" -> type
				"sourcePath" -> sourcePath
				"sourceName" -> sourcePath.substringAfterLast('/')
				"lineNumber" -> line
				"toString" -> "$sourcePath:$line"
				else -> error("Unexpected call: $method")
			}
		}

	private inline fun <reified T> fake(crossinline answer: (method: String, argument: Any?) -> Any?): T =
		Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, arguments ->
			answer(method.name, arguments?.firstOrNull())
		} as T
}
