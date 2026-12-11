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

package org.appdevforall.codeonthego.actions.file

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.models.DeepLinkRequest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The non-UI half of [CreateLinkAction]: deciding what path a link may name. A link gets handed to
 * another person, so "outside the project" has to be a hard no rather than a best effort.
 */
@RunWith(RobolectricTestRunner::class)
class CreateLinkActionTest {
	private val project = File("/storage/emulated/0/CodeOnTheGoProjects/MyApp")

	@Test
	fun `a file inside the project relativises to a slash-separated path`() {
		assertThat(projectRelativePathOrNull(project, File(project, "app/src/main/Main.kt")))
			.isEqualTo("app/src/main/Main.kt")
	}

	@Test
	fun `a file at the project root relativises to its bare name`() {
		assertThat(projectRelativePathOrNull(project, File(project, "settings.gradle.kts")))
			.isEqualTo("settings.gradle.kts")
	}

	@Test
	fun `a file outside the project is refused rather than escaping with dot-dot`() {
		// relativeToOrNull walks UP with ".." instead of failing, so a missing containment check here
		// would emit a link naming a file the project does not contain.
		assertThat(projectRelativePathOrNull(project, File("/storage/emulated/0/Download/secrets.txt"))).isNull()

		val sibling = File("/storage/emulated/0/CodeOnTheGoProjects/OtherApp/app/Main.kt")
		assertThat(projectRelativePathOrNull(project, sibling)).isNull()

		// The project's own parent, which relativises to exactly "..".
		assertThat(projectRelativePathOrNull(project, project.parentFile)).isNull()
	}

	@Test
	fun `the project directory itself has no relative path to name`() {
		assertThat(projectRelativePathOrNull(project, project)).isNull()
	}

	@Test
	fun `a hidden file inside the project is allowed`() {
		assertThat(projectRelativePathOrNull(project, File(project, ".gitignore"))).isEqualTo(".gitignore")
	}

	@Test
	fun `an unrelated absolute path elsewhere on the filesystem is refused`() {
		// Not "a different volume": on Android both of these share the root "/", so relativeToOrNull
		// succeeds and returns a "../.."-prefixed path. It is the containment check that refuses it,
		// which is the branch worth covering anyway.
		assertThat(projectRelativePathOrNull(project, File("/data/local/tmp/Main.kt"))).isNull()
	}

	@Test
	fun `the cursor is converted from zero-based to one-based`() {
		assertThat(oneBasedCursorPosition(0, 0)).isEqualTo(1 to 1)
		assertThat(oneBasedCursorPosition(9, 4)).isEqualTo(10 to 5)
	}

	@Test
	fun `a cursor at the very start of a file still yields a link`() {
		// Why the conversion is load-bearing rather than cosmetic: buildUrl refuses a line or column
		// below 1, so passing the raw zero-based cursor produces no link at all -- and the action
		// hides the menu item, which looks exactly like the ordinary hidden-when-unlinkable state.
		val (line, column) = oneBasedCursorPosition(0, 0)
		assertThat(DeepLinkRequest.buildUrl("MyApp", "Main.kt", line, column))
			.endsWith("/file/Main.kt/line/1/column/1")
		assertThat(DeepLinkRequest.buildUrl("MyApp", "Main.kt", 0, 0)).isNull()
	}

	// Create link is for handing a link to another person, who has their own open project: a
	// wildcard in it would open THEIR project's file, not the one the sender meant. Wildcards are
	// hand-authored only.
	@Test
	fun `a project literally named like the wildcard gets no link`() {
		val wildcardNamed = File("/storage/emulated/0/CodeOnTheGoProjects/<*>")
		val relative = projectRelativePathOrNull(wildcardNamed, File(wildcardNamed, "Main.kt"))
		assertThat(relative).isEqualTo("Main.kt")
		assertThat(DeepLinkRequest.buildUrl(wildcardNamed.name, relative, 1, 1)).isNull()
	}

	@Test
	fun `a generated link never contains the wildcard`() {
		val url = DeepLinkRequest.buildUrl("MyApp", "app/Main.kt", 3, 4)!!
		assertThat(url).doesNotContain("%3C")
		assertThat(url).doesNotContain("<")
	}
}
