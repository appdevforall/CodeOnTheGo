package org.appdevforall.codeonthego.editor.ui

import android.app.Activity
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.lsp.models.DiagnosticItem
import org.appdevforall.codeonthego.lsp.models.DiagnosticSeverity
import org.appdevforall.codeonthego.models.Range
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** The editor's text-only boxes, shown in the editor's own window so that Instant Hide and Instant Wipe see their touches (ADFA-6510). */
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class BaseEditorWindowTest {
	private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
	private lateinit var editor: IDEEditor

	@Before
	fun setUp() {
		editor = IDEEditor(activity)
		activity.setContentView(editor)
		editor.setText("int a;\n".repeat(200))
		layOut()
	}

	@After
	fun tearDown() {
		editor.release()
	}

	private fun layOut() {
		val root = activity.window.decorView
		root.measure(
			View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
		)
		root.layout(0, 0, 1080, 1920)
		ShadowLooper.idleMainLooper()
	}

	private fun showError(
		message: String,
		line: Int = 0,
	): ScrollView {
		editor.setSelection(line, 0)
		editor.diagnosticWindow.showDiagnostic(DiagnosticItem(message, "", Range.NONE, "", DiagnosticSeverity.ERROR))
		layOut()
		return editor.diagnosticWindow.scrollView
	}

	private fun touch(
		action: Int,
		x: Float,
		y: Float,
	): Boolean {
		val now = SystemClock.uptimeMillis()
		val event = MotionEvent.obtain(now, now, action, x, y, 0)
		return try {
			activity.dispatchTouchEvent(event)
		} finally {
			event.recycle()
		}
	}

	private fun tap(
		x: Float,
		y: Float,
	) {
		touch(MotionEvent.ACTION_DOWN, x, y)
		touch(MotionEvent.ACTION_UP, x, y)
		ShadowLooper.idleMainLooper()
	}

	@Test
	fun `the error box is in the editor's window, where a gesture on it is seen`() {
		val box = showError("package com.example does not exist")

		assertThat(editor.diagnosticWindow.isShowing).isTrue()
		assertThat(box.rootView).isSameInstanceAs(activity.window.decorView)
	}

	@Test
	fun `a tap on the error box does not reach what is under it`() {
		val box = showError("package com.example does not exist", line = 10)
		val x = box.x + box.width / 2
		val y = box.y + box.height / 2

		tap(x, y)
		assertThat(editor.cursor.leftLine).isEqualTo(10)
		assertThat(editor.diagnosticWindow.isShowing).isTrue()

		// The same tap without the box does reach the editor.
		editor.diagnosticWindow.dismiss()
		tap(x, y)
		assertThat(editor.cursor.leftLine).isNotEqualTo(10)
	}

	@Test
	fun `an error too long to show scrolls`() {
		assertThat(showError("cannot find symbol\n".repeat(500)).canScrollVertically(1)).isTrue()
	}

	@Test
	fun `the error box stays inside the window when its line has no room above`() {
		val box = showError("cannot find symbol\n".repeat(10), line = 0)

		assertThat(box.x).isAtLeast(0f)
		assertThat(box.y).isAtLeast(0f)
		assertThat(box.x + box.width).isAtMost(1080f)
		assertThat(box.y + box.height).isAtMost(1920f)
	}

	// As when the phone is turned, a floating window is made smaller, or the keyboard opens.
	@Test
	fun `the error box fits an editor that gets smaller`() {
		editor.layoutParams = FrameLayout.LayoutParams(1000, 800)
		layOut()
		val box = showError(("cannot find symbol ".repeat(50) + "\n").repeat(50))
		assertThat(box.width).isGreaterThan(300)
		assertThat(box.height).isGreaterThan(100)

		editor.layoutParams = FrameLayout.LayoutParams(300, 200)
		layOut()

		assertThat(editor.diagnosticWindow.isShowing).isTrue()
		assertThat(box.width).isAtMost(300)
		assertThat(box.height).isAtMost(100)
	}

	@Test
	fun `the error box goes when it is dismissed, when there is no error, and with its editor`() {
		showError("';' expected")
		editor.ensureWindowsDismissed()
		assertThat(editor.diagnosticWindow.isShowing).isFalse()

		showError("';' expected")
		editor.diagnosticWindow.showDiagnostic(null)
		assertThat(editor.diagnosticWindow.isShowing).isFalse()

		showError("';' expected")
		activity.setContentView(View(activity))
		ShadowLooper.idleMainLooper()
		assertThat(editor.diagnosticWindow.isShowing).isFalse()
	}

	// As when the editor moves to a floating window and back.
	@Test
	fun `an error box that opens after its editor left the window and came back stays`() {
		editor.diagnosticWindow
		activity.setContentView(View(activity))
		ShadowLooper.idleMainLooper()
		activity.setContentView(editor)
		layOut()

		showError("';' expected")

		assertThat(editor.diagnosticWindow.isShowing).isTrue()
	}

	@Test
	fun `an error box does not stay behind when its editor moves to another window`() {
		showError("';' expected")
		val other = Robolectric.buildActivity(Activity::class.java).setup().get()

		(editor.parent as ViewGroup).removeView(editor)
		other.setContentView(editor)
		ShadowLooper.idleMainLooper()

		assertThat(editor.diagnosticWindow.isShowing).isFalse()
	}

	// The box is taken out of the window's views, which Android is going through as the window closes.
	@Test
	fun `a window that closes with the error box open does not crash`() {
		showError("';' expected")

		activity.windowManager.removeViewImmediate(activity.window.decorView)
		ShadowLooper.idleMainLooper()

		assertThat(editor.diagnosticWindow.isShowing).isFalse()
	}
}
