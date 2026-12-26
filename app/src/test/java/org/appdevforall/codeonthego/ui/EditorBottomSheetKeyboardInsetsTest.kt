package org.appdevforall.codeonthego.ui

import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.appcompat.app.AppCompatActivity
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Before API 29 the sheet's gesture insets include the keyboard, and the activity hears the
 * keyboard close before the sheet does. These tests replay that order of events.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = BaseApplication::class)
class EditorBottomSheetKeyboardInsetsTest {
	private lateinit var controller: ActivityController<AppCompatActivity>
	private lateinit var sheet: EditorBottomSheet

	@Before
	fun setUp() {
		controller = Robolectric.buildActivity(AppCompatActivity::class.java)
		val activity = controller.get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		controller.create()
		// The sheet's collectors start with the activity and look up its BottomSheetBehavior. Without
		// a CoordinatorLayout parent by then they throw, and the next runTest in this JVM fails.
		sheet = EditorBottomSheet(activity)
		activity.setContentView(
			CoordinatorLayout(activity).apply {
				addView(
					sheet,
					CoordinatorLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).also {
						it.behavior = EditorBottomSheetBehavior<EditorBottomSheet>(activity, null)
					},
				)
			},
		)
		controller
			.start()
			.postCreate(null)
			.resume()
			.visible()
		idle()
	}

	@After
	fun tearDown() {
		if (::controller.isInitialized) controller.pause().stop().destroy()
	}

	private fun idle() = shadowOf(Looper.getMainLooper()).idle()

	// At API 28 the compat gesture insets are the system-window insets, keyboard included.
	private fun sheetInsets(bottom: Int) {
		ViewCompat.dispatchApplyWindowInsets(
			sheet,
			WindowInsetsCompat
				.Builder()
				.setSystemWindowInsets(Insets.of(0, 0, 0, bottom))
				.build(),
		)
		idle()
	}

	private val headerHeight get() = sheet.binding.headerContainer.layoutParams.height

	@Test
	fun `closing the keyboard leaves the header at its height without the keyboard`() {
		sheetInsets(0)
		sheet.showChild(EditorBottomSheet.CHILD_HEADER)
		val withoutKeyboard = headerHeight

		// The keyboard opens: the activity flags it, then the sheet's insets carry it.
		sheet.setImeVisible(true)
		sheet.showChild(EditorBottomSheet.CHILD_SYMBOL_INPUT)
		sheetInsets(KEYBOARD_PX)

		// It closes: the activity puts the status back while the sheet's insets still hold the
		// keyboard, and the sheet's own insets arrive after.
		sheet.setImeVisible(false)
		sheet.showChild(EditorBottomSheet.CHILD_HEADER)
		assertThat(headerHeight).isEqualTo(withoutKeyboard + KEYBOARD_PX)
		sheetInsets(0)

		assertThat(headerHeight).isEqualTo(withoutKeyboard)
	}

	private companion object {
		const val KEYBOARD_PX = 585
	}
}
