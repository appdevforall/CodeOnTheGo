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
package org.appdevforall.codeonthego.lsp.java.providers

import com.google.common.truth.Truth.assertThat
import io.github.rosemoe.sora.text.Content
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.eventbus.events.editor.ChangeType.NEW_TEXT
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.lsp.java.JavaLSPTest
import org.appdevforall.codeonthego.lsp.models.ExpandSelectionParams
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.models.Range
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** @author Akash Yadav */
@RunWith(RobolectricTestRunner::class)
class JavaSelectionProviderTest {
	@Before
	fun setup() {
		JavaLSPTest.setup()
	}

	@Test
	fun testSimpleSelectionExpansion() {
		JavaLSPTest.apply {
			openFile("selection/SimpleSelectionExpansionTest")
			cursor = requireCursor()
			deleteCursorText()
			dispatchEvent(
				DocumentChangeEvent(
					file!!,
					contents.toString(),
					contents.toString(),
					1,
					NEW_TEXT,
					0,
					Range.NONE,
				),
			)

			val range = findRange()
			val expanded =
				runBlocking {
					JavaSelectionProvider(JavaLSPTest.getCompiler())
						.expandSelection(ExpandSelectionParams(file!!, range))
				}

			assertThat(expanded).isEqualTo(Range(Position(4, 27), Position(4, 41)))
		}
	}

	@Test
	fun testMethodSelection() {
		JavaLSPTest.apply {
			openFile("selection/MethodBodySelectionExpansionTest")

			val start = Position(3, 43)
			val end = Position(5, 5)
			val range = Range(start, end)

			val expanded =
				runBlocking {
					JavaSelectionProvider(JavaLSPTest.getCompiler())
						.expandSelection(ExpandSelectionParams(file!!, range))
				}
			assertThat(expanded).isEqualTo(Range(Position(3, 4), end))
		}
	}

	@Test
	fun testTryCatchSelection() {
		JavaLSPTest.apply {
			openFile("selection/TrySelectionExpansionTest")

			// Test expand selection if catch block is selected
			val start = Position(7, 10)
			val end = Position(8, 9)
			val range = Range(start, end)

			val expanded =
				runBlocking {
					JavaSelectionProvider(JavaLSPTest.getCompiler())
						.expandSelection(ExpandSelectionParams(file!!, range))
				}
			assertThat(expanded).isEqualTo(Range(Position(4, 8), Position(10, 9)))
		}
	}

	@Test
	fun testTryFinallySelection() {
		JavaLSPTest.apply {
			openFile("selection/TrySelectionExpansionTest")

			// Test expand selection if catch block is selected
			val start = Position(8, 18)
			val end = Position(10, 9)
			val range = Range(start, end)

			val expanded =
				runBlocking {
					JavaSelectionProvider(JavaLSPTest.getCompiler())
						.expandSelection(ExpandSelectionParams(file!!, range))
				}
			assertThat(expanded).isEqualTo(Range(Position(4, 8), Position(10, 9)))
		}
	}

	private fun findRange(): Range {
		val pos = Content(JavaLSPTest.contents!!).indexer.getCharPosition(JavaLSPTest.cursor)
		val position = Position(pos.line, pos.column, pos.index)
		return Range(position, position)
	}
}
