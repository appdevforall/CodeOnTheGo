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

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.PopupWindow
import com.google.common.truth.Truth.assertThat
import curtains.Curtains
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** The three-finger tap and the wipe circle on a popup window (ADFA-7797), on the oldest and a recent Android. */
@RunWith(RobolectricTestRunner::class)
@Config(application = WipeCircleTest.TestApp::class, sdk = [28, 34])
class PopupTouchesTest {
	private class FakeState(
		override var armed: Boolean = false,
		override var wipeArmed: Boolean = false,
	) : HideState {
		override var hidden = false

		override fun neutralized(context: Context) = false
	}

	private val app get() = RuntimeEnvironment.getApplication() as WipeCircleTest.TestApp
	private val state = FakeState(armed = true)
	private val originalKillIde = DisguiseProcess.killIde
	private val originalKillThis = DisguiseProcess.killThis
	private var hides = 0
	private var clicks = 0
	private val contentActions = mutableListOf<Int>()

	@Before
	fun mount() {
		InstantHide.state = state
		InstantHide.register(app) { _, _ -> hides++ }
		DisguiseProcess.killIde = { _, _ -> }
		DisguiseProcess.killThis = {}
	}

	@After
	fun unmount() {
		InstantHide.state = FakeState()
		InstantHide.controllers.clear()
		InstantHide.floatingWindowsShown(false)
		InstantHide.armedChanged()
		InstantHide.state = PreferencesHideState
		GestureDetectorHelper.threeFingersSeen = false
		DisguiseProcess.killIde = originalKillIde
		DisguiseProcess.killThis = originalKillThis
	}

	private fun idle() = shadowOf(Looper.getMainLooper()).idle()

	private inline fun <reified A : Activity> screen(): A = Robolectric.buildActivity(A::class.java).setup().get()

	/** A menu of one button, [SIZE] wide and high, that closes when a finger lands outside. */
	private fun popup(screen: Activity): PopupWindow {
		val content =
			Button(screen).apply {
				setOnClickListener { clicks++ }
				setOnTouchListener { _, event ->
					contentActions += event.actionMasked
					false
				}
			}
		return PopupWindow(content, SIZE, SIZE, true)
	}

	private fun PopupWindow.show(screen: Activity): View {
		showAtLocation(screen.window.decorView, Gravity.TOP or Gravity.START, 0, 0)
		val root = contentView.rootView
		// Robolectric gives each test its own WindowManagerGlobal, so Curtains sees no new window; report it.
		Curtains.onRootViewsChangedListeners.forEach { it.onRootViewsChanged(root, true) }
		idle()
		val exactly = View.MeasureSpec.makeMeasureSpec(SIZE, View.MeasureSpec.EXACTLY)
		root.measure(exactly, exactly)
		root.layout(0, 0, SIZE, SIZE)
		return root
	}

	private fun touch(
		root: View,
		action: Int,
		time: Long,
		vararg points: Pair<Float, Float>,
	) {
		root.dispatchTouchEvent(event(action, 1_000, 1_000 + time, points.toList(), actionIndex = points.size - 1))
	}

	private fun threeFingersDown(
		root: View,
		at: Float,
	) {
		val points = arrayOf(at to 50f, at + 40f to 50f, at + 80f to 50f)
		touch(root, MotionEvent.ACTION_DOWN, 0, points[0])
		touch(root, MotionEvent.ACTION_POINTER_DOWN, 5, points[0], points[1])
		touch(root, MotionEvent.ACTION_POINTER_DOWN, 10, *points)
	}

	private fun liftLast(
		root: View,
		at: Float,
	) {
		touch(root, MotionEvent.ACTION_UP, 200, at to 50f)
		idle()
	}

	private fun tap(
		root: View,
		at: Float,
	) {
		touch(root, MotionEvent.ACTION_DOWN, 0, at to 50f)
		touch(root, MotionEvent.ACTION_UP, 50, at to 50f)
		idle()
	}

	private fun circle(root: View) {
		val center = app.resources.displayMetrics.widthPixels / 2f

		fun point(i: Int): Pair<Float, Float> {
			val angle = 2 * PI * i / STEPS
			return center + 0.9f * center * cos(angle).toFloat() to center + 0.9f * center * sin(angle).toFloat()
		}
		touch(root, MotionEvent.ACTION_DOWN, 0, point(0))
		for (i in 1..STEPS) touch(root, MotionEvent.ACTION_MOVE, i * 20L, point(i))
		touch(root, MotionEvent.ACTION_UP, STEPS * 20L + 10, point(STEPS))
		idle()
	}

	@Test
	fun `a three-finger tap on a popup hides, and clicks nothing in the popup`() {
		val screen = screen<Activity>()
		val root = popup(screen).show(screen)

		threeFingersDown(root, INSIDE)
		liftLast(root, INSIDE)

		assertThat(hides).isEqualTo(1)
		assertThat(clicks).isEqualTo(0)
		assertThat(contentActions.last()).isEqualTo(MotionEvent.ACTION_CANCEL)
	}

	@Test
	fun `a three-finger tap beside a popup finds the popup open until the last finger lifts, and hides the first time`() {
		val screen = screen<Activity>()
		val popup = popup(screen)
		val root = popup.show(screen)

		threeFingersDown(root, OUTSIDE)
		assertThat(popup.isShowing).isTrue()
		liftLast(root, OUTSIDE)

		assertThat(hides).isEqualTo(1)
	}

	@Test
	fun `an ordinary tap beside a popup still closes the popup, and one on the popup still clicks`() {
		val screen = screen<Activity>()
		val popup = popup(screen)
		val root = popup.show(screen)

		tap(root, INSIDE)
		assertThat(clicks).isEqualTo(1)
		assertThat(popup.isShowing).isTrue()

		tap(root, OUTSIDE)
		assertThat(popup.isShowing).isFalse()
		assertThat(hides).isEqualTo(0)
	}

	@Test
	fun `with neither feature on, a popup is left as Android made it`() {
		state.armed = false
		val screen = screen<Activity>()
		val popup = popup(screen)
		val root = popup.show(screen)

		assertThat(popup.isSplitTouchEnabled).isTrue()
		touch(root, MotionEvent.ACTION_DOWN, 0, OUTSIDE to 50f)
		assertThat(popup.isShowing).isFalse()
	}

	@Test
	fun `a popup's own touch interceptor still gets each touch once, also after the popup is shown again`() {
		val screen = screen<Activity>()
		val own = mutableListOf<Int>()
		val popup = popup(screen)
		popup.setTouchInterceptor { _, event ->
			own += event.actionMasked
			false
		}
		popup.show(screen)
		popup.dismiss()
		val root = popup.show(screen)

		tap(root, INSIDE)
		tap(root, OUTSIDE)

		assertThat(own)
			.containsExactly(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
			.inOrder()
	}

	@Test
	fun `each finger counts once on a popup shown again, so two do not hide`() {
		val screen = screen<Activity>()
		val popup = popup(screen)
		popup.show(screen)
		popup.dismiss()
		val root = popup.show(screen)

		touch(root, MotionEvent.ACTION_DOWN, 0, INSIDE to 50f)
		touch(root, MotionEvent.ACTION_POINTER_DOWN, 5, INSIDE to 50f, INSIDE + 40f to 50f)
		touch(root, MotionEvent.ACTION_POINTER_UP, 50, INSIDE to 50f, INSIDE + 40f to 50f)
		touch(root, MotionEvent.ACTION_UP, 55, INSIDE to 50f)
		idle()

		assertThat(hides).isEqualTo(0)
	}

	@Test
	fun `a popup does not share its fingers with the window behind`() {
		val screen = screen<Activity>()
		val popup = popup(screen)
		val root = popup.show(screen)

		val flags = (root.layoutParams as WindowManager.LayoutParams).flags
		assertThat(flags and WindowManager.LayoutParams.FLAG_SPLIT_TOUCH).isEqualTo(0)
		assertThat(popup.isSplitTouchEnabled).isFalse()
	}

	@Test
	fun `with Instant Hide on, a screen and its dialogs do not share their fingers with the window in front`() {
		fun splits(params: ViewGroup.LayoutParams) =
			(params as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_SPLIT_TOUCH != 0

		fun dialogSplits(screen: Activity): Boolean {
			val dialog = Dialog(screen)
			dialog.window!!.decorView.layoutParams = dialog.window!!.attributes
			Curtains.onRootViewsChangedListeners.forEach { it.onRootViewsChanged(dialog.window!!.decorView, true) }
			return splits(dialog.window!!.attributes)
		}
		val screen = screen<Activity>()
		assertThat(splits(screen.window.attributes)).isFalse()
		assertThat(dialogSplits(screen)).isFalse()

		state.armed = false
		InstantHide.armedChanged()
		assertThat(splits(screen.window.attributes)).isTrue()
		assertThat(dialogSplits(screen)).isTrue()
	}

	/** One finger on [first], then two on [second], [apart] px between the places where a finger lands and lifts. */
	private fun tapAcross(
		first: View,
		second: View,
		secondLifts: Boolean = true,
		apart: Float = 0f,
		downTime: Long = 0,
		upTime: Long = downTime + 200,
		firstAt: Float = OUTSIDE,
	) {
		touch(first, MotionEvent.ACTION_DOWN, downTime, firstAt to 50f)
		touch(second, MotionEvent.ACTION_DOWN, downTime + 5, INSIDE to 50f)
		touch(second, MotionEvent.ACTION_POINTER_DOWN, downTime + 10, INSIDE to 50f, INSIDE + 40f to 50f)
		if (apart > 0) touch(second, MotionEvent.ACTION_MOVE, downTime + 100, INSIDE to 50f + apart, INSIDE + 40f to 50f + apart)
		if (secondLifts) {
			touch(second, MotionEvent.ACTION_POINTER_UP, upTime, INSIDE to 50f + apart, INSIDE + 40f to 50f + apart)
			touch(second, MotionEvent.ACTION_UP, upTime + 5, INSIDE to 50f + apart)
		}
		touch(first, MotionEvent.ACTION_UP, upTime + 10, firstAt to 50f)
		idle()
	}

	// As Android 16 always does, and older versions unless told otherwise: each window gets its own fingers.
	@Test
	fun `one finger on the screen and two on a popup hide once, and click nothing in the popup`() {
		val screen = screen<Activity>()

		tapAcross(screen.window.decorView, popup(screen).show(screen))

		assertThat(hides).isEqualTo(1)
		assertThat(clicks).isEqualTo(0)
	}

	@Test
	fun `one finger on a popup and two on the screen hide once, and click nothing in the popup`() {
		val screen = screen<Activity>()
		val root = popup(screen).show(screen)

		tapAcross(root, screen.window.decorView, firstAt = INSIDE)

		assertThat(hides).isEqualTo(1)
		assertThat(clicks).isEqualTo(0)
	}

	@Test
	fun `a popup that closes under two of the three fingers does not stop the hide`() {
		val screen = screen<Activity>()

		tapAcross(screen.window.decorView, popup(screen).show(screen), secondLifts = false)

		assertThat(hides).isEqualTo(1)
	}

	@Test
	fun `a touch that the phone takes from both windows hides`() {
		val screen = screen<Activity>()
		val root = popup(screen).show(screen)
		val behind = screen.window.decorView

		touch(behind, MotionEvent.ACTION_DOWN, 0, OUTSIDE to 50f)
		touch(root, MotionEvent.ACTION_DOWN, 5, INSIDE to 50f)
		touch(root, MotionEvent.ACTION_POINTER_DOWN, 10, INSIDE to 50f, INSIDE + 40f to 50f)
		touch(root, MotionEvent.ACTION_CANCEL, 20, INSIDE to 50f, INSIDE + 40f to 50f)
		touch(behind, MotionEvent.ACTION_CANCEL, 20, OUTSIDE to 50f)
		idle()

		assertThat(hides).isEqualTo(1)
	}

	@Test
	fun `a swipe and a long press of three fingers over two windows do not hide, nor click, and two fingers do not hide`() {
		val screen = screen<Activity>()
		val root = popup(screen).show(screen)
		val behind = screen.window.decorView
		val density = app.resources.displayMetrics.density

		tapAcross(behind, root, apart = (GestureDetectorHelper.MAX_TAP_DRIFT_DP + 1) * density)
		tapAcross(behind, root, upTime = GestureDetectorHelper.MAX_TAP_DURATION_MS + 1)
		assertThat(clicks).isEqualTo(0)
		touch(behind, MotionEvent.ACTION_DOWN, 0, OUTSIDE to 50f)
		tap(root, INSIDE)
		touch(behind, MotionEvent.ACTION_UP, 60, OUTSIDE to 50f)
		idle()

		assertThat(hides).isEqualTo(0)
	}

	// The button's window gets no event between the third finger's landing and its own finger's lift.
	@Test
	fun `a long press of three fingers clicks no button on the screen behind the popup`() {
		val screen = screen<Activity>()
		var screenClicks = 0
		// In front of the action bar, where these touches land.
		(screen.window.decorView as ViewGroup).addView(Button(screen).apply { setOnClickListener { screenClicks++ } })
		idle()
		val root = popup(screen).show(screen)
		tap(screen.window.decorView, INSIDE)
		check(screenClicks == 1) { "the button is not under the finger" }

		val tooLate = 1_001 + GestureDetectorHelper.MAX_TAP_DURATION_MS
		tapAcross(screen.window.decorView, root, downTime = 1_000, upTime = tooLate, firstAt = INSIDE)

		assertThat(screenClicks).isEqualTo(1)
		assertThat(hides).isEqualTo(0)
	}

	// The popup's two fingers never lift, so only their age tells that they are gone.
	@Test
	fun `fingers lost with a popup do not make a later touch a tap, nor stop a later tap`() {
		val screen = screen<Activity>()
		val root = popup(screen).show(screen)
		val behind = screen.window.decorView
		touch(root, MotionEvent.ACTION_DOWN, 0, INSIDE to 50f)
		touch(root, MotionEvent.ACTION_POINTER_DOWN, 5, INSIDE to 50f, INSIDE + 40f to 50f)

		touch(behind, MotionEvent.ACTION_DOWN, 700, OUTSIDE to 50f)
		touch(behind, MotionEvent.ACTION_UP, 750, OUTSIDE to 50f)
		idle()
		assertThat(hides).isEqualTo(0)

		touch(root, MotionEvent.ACTION_DOWN, 1_000, INSIDE to 50f)
		tapAcross(behind, popup(screen).show(screen), downTime = 2_000)
		assertThat(hides).isEqualTo(1)
	}

	@Test
	fun `a circle that starts on a popup wipes once, with Instant Hide on or off`() {
		for (hideArmed in listOf(false, true)) {
			state.armed = hideArmed
			state.wipeArmed = true
			app.triggers = 0
			val screen = screen<Activity>()

			circle(popup(screen).show(screen))

			assertThat(app.triggers).isEqualTo(1)
		}
	}

	@Test
	fun `on an exempt screen no gesture on a popup counts`() {
		state.wipeArmed = true
		val screen = screen<WipeCircleTest.ExemptActivity>()
		val root = popup(screen).show(screen)

		threeFingersDown(root, INSIDE)
		liftLast(root, INSIDE)
		circle(root)

		assertThat(hides).isEqualTo(0)
		assertThat(app.triggers).isEqualTo(0)
	}

	private companion object {
		const val SIZE = 300
		const val INSIDE = 50f
		const val OUTSIDE = 500f
		const val STEPS = 40
	}
}
