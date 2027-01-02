package org.appdevforall.codeonthego.utils

import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.updateLayoutParams
import com.google.android.material.card.MaterialCardView
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.ui.SwipeRevealLayout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/** The card and its parent are those of the editor screen, in a window with a known height. */
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class KeepContentAboveKeyboardTest {
	private lateinit var controller: ActivityController<AppCompatActivity>
	private lateinit var swipeReveal: SwipeRevealLayout
	private lateinit var card: MaterialCardView
	private lateinit var content: View

	@Before
	fun setUp() {
		controller = Robolectric.buildActivity(AppCompatActivity::class.java)
		val activity = controller.get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		controller.create()
		content = View(activity)
		card = MaterialCardView(activity).apply { addView(content, MATCH_PARENT, MATCH_PARENT) }
		swipeReveal =
			SwipeRevealLayout(activity).apply {
				addView(View(activity), MATCH_PARENT, 0)
				addView(card, MATCH_PARENT, MATCH_PARENT)
			}
		activity.setContentView(FrameLayout(activity).apply { addView(swipeReveal, WIDTH, HEIGHT) })
		controller
			.start()
			.postCreate(null)
			.resume()
			.visible()
		keyboard(0)
		idle()
		assertThat(content.height).isEqualTo(HEIGHT)
	}

	@After
	fun tearDown() {
		if (::controller.isInitialized) controller.pause().stop().destroy()
	}

	private fun idle() = shadowOf(Looper.getMainLooper()).idle()

	private fun keyboard(height: Int) = card.keepContentAboveKeyboard(Insets.of(0, 0, 0, height), Insets.of(0, 0, 0, NAVIGATION_BAR))

	@Test
	fun `the content ends where the keyboard starts, and gets its height back`() {
		keyboard(KEYBOARD)
		idle()
		assertThat(content.height).isEqualTo(HEIGHT_ABOVE_KEYBOARD)

		keyboard(0)
		idle()
		assertThat(content.height).isEqualTo(HEIGHT)
	}

	@Test
	fun `the keyboard is taken off once when it closes and opens before the next layout`() {
		keyboard(KEYBOARD)
		idle()

		keyboard(0)
		keyboard(KEYBOARD)
		idle()
		// The same insets arrive again and again while the keyboard is open.
		keyboard(KEYBOARD)
		idle()

		assertThat(content.height).isEqualTo(HEIGHT_ABOVE_KEYBOARD)
	}

	@Test
	fun `the content follows a new height of the window while the keyboard is open`() {
		keyboard(KEYBOARD)
		idle()

		swipeReveal.updateLayoutParams { height = HEIGHT - 200 }
		idle()

		assertThat(content.height).isEqualTo(HEIGHT_ABOVE_KEYBOARD - 200)
	}

	private companion object {
		const val WIDTH = 720
		const val HEIGHT = 1324
		const val NAVIGATION_BAR = 32
		const val KEYBOARD = 600
		const val HEIGHT_ABOVE_KEYBOARD = 756
	}
}
