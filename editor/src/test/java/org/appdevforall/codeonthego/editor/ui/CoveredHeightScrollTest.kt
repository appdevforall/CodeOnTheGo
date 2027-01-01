package org.appdevforall.codeonthego.editor.ui

import android.app.Activity
import android.content.Context
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.managers.PreferenceManager
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/** ADFA-7974: the line that the editor scrolls to must not end up behind the bottom panel. */
@RunWith(RobolectricTestRunner::class)
class CoveredHeightScrollTest {
	private val context = ApplicationProvider.getApplicationContext<Context>()

	@Before
	fun setUp() {
		val app = mockk<BaseApplication>(relaxed = true) { every { prefManager } returns PreferenceManager(context) }
		mockkObject(BaseApplication.Companion)
		every { BaseApplication.baseInstance } returns app
	}

	@After
	fun tearDown() {
		unmockkObject(BaseApplication.Companion)
	}

	@Test
	fun `a selected line in the middle of the text ends up above the panel`() {
		val editor = editorWithLines(100)
		editor.coveredHeight = { COVERED }

		editor.setSelection(50, 0)
		finishScroll(editor)

		assertLineAbovePanel(editor, 50)
	}

	@Test
	fun `the last line of a long and of a short text ends up above the panel`() {
		for (lines in listOf(100, 12)) {
			val editor = editorWithLines(lines)
			editor.coveredHeight = { COVERED }

			editor.setSelection(lines - 1, 0)
			finishScroll(editor)

			assertLineAbovePanel(editor, lines - 1)
		}
	}

	@Test
	fun `a line that the panel does not cover stays where it is`() {
		val editor = editorWithLines(100)
		editor.coveredHeight = { COVERED }

		editor.setSelection(2, 0)
		finishScroll(editor)

		assertThat(editor.offsetY).isEqualTo(0)
	}

	@Test
	fun `a panel that covers everything changes nothing`() {
		val plain = editorWithLines(100)
		val covered = editorWithLines(100)
		covered.coveredHeight = { HEIGHT }

		for (editor in listOf(plain, covered)) {
			editor.setSelection(50, 0)
			finishScroll(editor)
		}

		assertThat(covered.offsetY).isEqualTo(plain.offsetY)
	}

	@Test
	fun `uncoverLine moves a line that the panel has just covered`() {
		val editor = editorWithLines(100)
		editor.setSelection(50, 0)
		finishScroll(editor)

		editor.coveredHeight = { COVERED }
		editor.uncoverLine(50)
		finishScroll(editor)

		assertLineAbovePanel(editor, 50)
	}

	@Test
	fun `uncoverLine leaves the text alone when the user has scrolled the line out of view`() {
		val editor = editorWithLines(100)
		editor.coveredHeight = { COVERED }

		editor.uncoverLine(50)
		finishScroll(editor)

		assertThat(editor.offsetY).isEqualTo(0)
	}

	@Test
	fun `the cursor stays visible when the keyboard opens and the panel moves up after the editor`() {
		val editor = editorWithLines(100)
		editor.setSelection(50, 0)
		finishScroll(editor)

		var covered = 0
		editor.coveredHeight = { covered }
		editor.layout(0, 0, 1080, HEIGHT_WITH_KEYBOARD)
		covered = COVERED_WITH_KEYBOARD
		ShadowLooper.idleMainLooper()
		finishScroll(editor)

		assertThat(rowBottom(editor, 50)).isAtMost((HEIGHT_WITH_KEYBOARD - COVERED_WITH_KEYBOARD).toFloat())
	}

	@Test
	fun `sticky header lines do not hide the line when few rows fit above the panel`() {
		val editor = editorWithLines(100)
		editor.props.stickyScroll = true
		val stickyHeight = editor.rowHeight * editor.props.stickyScrollMaxLines
		editor.coveredHeight = { HEIGHT - stickyHeight - editor.rowHeight / 2 }

		editor.setSelection(50, 0)
		finishScroll(editor)

		assertThat(rowBottom(editor, 50)).isEqualTo(stickyHeight.toFloat())
	}

	private fun editorWithLines(count: Int): IDEEditor {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		val editor = IDEEditor(activity)
		activity.setContentView(editor, ViewGroup.LayoutParams(1080, HEIGHT))
		editor.setText((1..count).joinToString("\n") { "line $it" })
		ShadowLooper.idleMainLooper()
		assertThat(editor.height).isEqualTo(HEIGHT)
		// The tests need a text line that is out of view without a scroll.
		assertThat(editor.rowHeight * 50).isGreaterThan(HEIGHT)
		assertThat(editor.offsetY).isEqualTo(0)
		return editor
	}

	private fun finishScroll(editor: IDEEditor) = editor.scroller.abortAnimation()

	private fun assertLineAbovePanel(
		editor: IDEEditor,
		line: Int,
	) {
		assertThat(rowBottom(editor, line)).isAtLeast(editor.rowHeight.toFloat())
		assertThat(rowBottom(editor, line)).isAtMost((HEIGHT - COVERED).toFloat())
	}

	private fun rowBottom(
		editor: IDEEditor,
		line: Int,
	) = editor.layout.getCharLayoutOffset(line, 0)[0] - editor.offsetY

	private companion object {
		const val HEIGHT = 1000
		const val COVERED = 600
		const val HEIGHT_WITH_KEYBOARD = 800
		const val COVERED_WITH_KEYBOARD = 500
	}
}
