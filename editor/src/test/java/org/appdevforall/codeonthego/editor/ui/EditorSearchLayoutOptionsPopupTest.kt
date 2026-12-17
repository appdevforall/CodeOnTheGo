package org.appdevforall.codeonthego.editor.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.editor.R
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.appdevforall.codeonthego.resources.R as ResourcesR

/**
 * Requirement: Esc can close the find bar's options popup on its own, and closing the find bar
 * never leaves that popup floating over the editor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class EditorSearchLayoutOptionsPopupTest {
	private lateinit var layout: EditorSearchLayout

	@Before
	fun setUp() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		activity.setTheme(ResourcesR.style.Theme_AndroidIDE)
		layout = EditorSearchLayout(activity, IDEEditor(activity))
		activity.setContentView(layout)
		layout.beginSearchMode()
		shadowOf(Looper.getMainLooper()).idle()
	}

	private fun openOptionsPopup() {
		layout.findViewById<View>(R.id.more_options).performClick()
		shadowOf(Looper.getMainLooper()).idle()
	}

	@Test
	fun optionsPopupReportsShowing() {
		openOptionsPopup()

		assertThat(layout.isOptionsPopupShowing).isTrue()
	}

	@Test
	fun dismissOptionsPopupClosesOnlyThePopup() {
		openOptionsPopup()

		layout.dismissOptionsPopup()

		assertThat(layout.isOptionsPopupShowing).isFalse()
		assertThat(layout.isSearchModeActive()).isTrue()
	}

	@Test
	fun endingSearchModeClosesOptionsPopup() {
		openOptionsPopup()

		layout.endSearchMode()

		assertThat(layout.isOptionsPopupShowing).isFalse()
	}
}
