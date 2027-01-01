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
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.core.view.isVisible
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.PhoneGestures.Status
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowViewConfiguration
import java.time.Duration
import org.appdevforall.codeonthego.resources.R as ResR

/** What the app says about a phone's own three-finger gestures, and the check that finds them (ADFA-6510). */
@RunWith(RobolectricTestRunner::class)
class PhoneGesturesTest {
	private class FakeState : HideState {
		override val armed = false
		override val wipeArmed = false
		override var hidden = false
		override var threeFingerTap = SecurityPreferences.TAP_NOT_SEEN

		override fun neutralized(context: Context) = false
	}

	private val state = FakeState()
	private val context: Context = RuntimeEnvironment.getApplication()

	@Before
	fun mount() {
		InstantHide.state = state
	}

	@After
	fun unmount() {
		InstantHide.state = PreferencesHideState
	}

	private fun phone(
		maker: String,
		brand: String = maker,
	) {
		ShadowBuild.setManufacturer(maker)
		ShadowBuild.setBrand(brand)
	}

	private fun setSwitch(
		name: String,
		on: Boolean,
	) {
		Settings.System.putInt(context.contentResolver, name, if (on) 1 else 0)
	}

	private fun Activity.tap(
		taken: Boolean,
		fingers: Int = 3,
		upTime: Long = 1_000,
		first: Pair<Float, Float> = 100f to 300f,
	) {
		val down = upTime - 50
		val points = listOf(first) + List(fingers - 1) { 100f * (it + 2) to 300f }
		dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, down, down, points.take(1)))
		for (i in 1 until fingers) {
			dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, down, down + 5 * i, points.take(i + 1), actionIndex = i))
		}
		val end = if (taken) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
		dispatchTouchEvent(event(end, down, upTime, if (taken) points else points.take(1)))
		shadowOf(Looper.getMainLooper()).idle()
	}

	private fun controller() = Robolectric.buildActivity(PhoneGesturesActivity::class.java).setup()

	private fun page() = controller().get()

	/** The page of the first step, as after a rehearsal in which the phone took the tap. */
	private fun steps(): ActivityController<PhoneGesturesActivity> {
		PhoneGestures.record(took = true)
		return controller().also {
			it.get().press(R.id.primary)
			state.threeFingerTap = SecurityPreferences.TAP_NOT_SEEN
		}
	}

	private fun Activity.text(id: Int): String? = findViewById<TextView>(id).takeIf { it.isVisible }?.text?.toString()

	private fun Activity.press(id: Int) = check(findViewById<View>(id).takeIf { it.isVisible }!!.performClick())

	private fun Activity.color(id: Int) = findViewById<TextView>(id).currentTextColor

	private fun string(
		id: Int,
		vararg args: Any,
	) = context.getString(id, *args)

	private val red get() = ContextCompat.getColor(context, ResR.color.security_warning)
	private val green get() = ContextCompat.getColor(context, R.color.success_green)

	/** Presses the button that opens the phone's settings, and comes back. */
	private fun ActivityController<PhoneGesturesActivity>.toSettingsAndBack(there: () -> Unit = {}) {
		get().press(R.id.primary)
		assertThat(shadowOf(get()).nextStartedActivity.action).isEqualTo(Settings.ACTION_SETTINGS)
		pause()
		there()
		resume()
	}

	@Test
	fun `before any check, the maker decides, whatever the case of the name, and a brand of a maker counts`() {
		phone("Google")
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.UNKNOWN)
		phone("OPPO")
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.MAY_TAKE)
		phone("Xiaomi", brand = "Redmi")
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.MAY_TAKE)
		phone("motorola")
		assertThat(PhoneGestures.Maker.ofThisPhone()).isEqualTo(PhoneGestures.Maker.MOTOROLA)
		phone("OPPO", brand = "realme")
		assertThat(PhoneGestures.Maker.ofThisPhone()).isEqualTo(PhoneGestures.Maker.REALME)
	}

	@Test
	fun `a three-finger switch that is on tells that the phone has the problem`() {
		phone("OnePlus")
		setSwitch("oem_acc_sensor_three_finger", on = true)
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.TAKES)

		setSwitch("oem_acc_sensor_three_finger", on = false)
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.MAY_TAKE)

		// Another maker's switch says nothing here.
		phone("Google")
		setSwitch("oem_acc_sensor_three_finger", on = true)
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.UNKNOWN)
	}

	@Test
	fun `a check outweighs the maker, until a switch is turned on after it`() {
		phone("OPPO")
		PhoneGestures.record(took = false)
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.LEAVES)

		setSwitch("oplus_customize_smart_apperceive_screen_capture", on = true)
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.MAY_TAKE)

		phone("Google")
		PhoneGestures.record(took = true)
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.TAKES)
	}

	@Test
	fun `the rehearsal keeps whether the phone took the tap`() {
		for (taken in listOf(true, false)) {
			val screen = Robolectric.buildActivity(HidePracticeActivity::class.java).setup().get()
			screen.tap(taken)
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
			screen.tap(taken, upTime = 5_000)
			screen.tap(taken, upTime = 5_800)

			assertThat(PhoneGestures.tookLastTap).isEqualTo(taken)
		}
	}

	@Test
	fun `the first page is about this phone, in red, and leads to the test when nobody knows`() {
		phone("Google")
		val page = page()
		val problem = page.findViewById<TextView>(R.id.text).text as Spanned
		val inRed =
			problem
				.getSpans(0, problem.length, ForegroundColorSpan::class.java)
				.filter { it.foregroundColor == red }
				.map { problem.substring(problem.getSpanStart(it), problem.getSpanEnd(it)) }
		assertThat(inRed).containsExactly("Your phone may use three-finger gestures,")

		page.press(R.id.primary)
		assertThat(page.text(R.id.title)).isEqualTo(string(ResR.string.phone_gestures_test_title))
	}

	@Test
	fun `the first page of a phone that has the problem says so, and leads to the steps`() {
		phone("OPPO")
		PhoneGestures.record(took = true)
		val page = page()
		assertThat(page.text(R.id.text)).startsWith("Your phone uses three-finger gestures, such as a screenshot or split screen.")

		page.press(R.id.primary)
		assertThat(page.text(R.id.step)).isEqualTo(string(ResR.string.phone_gestures_step, 1, 3))
	}

	@Test
	fun `the test says whether the phone took the tap, and keeps the answer`() {
		phone("Google")
		for (taken in listOf(true, false)) {
			val page = page()
			page.press(R.id.primary)
			assertThat(page.text(R.id.status)).isNull()

			page.tap(taken)
			val answer = if (taken) ResR.string.phone_gestures_test_failed else ResR.string.phone_gestures_test_passed
			assertThat(page.text(R.id.status)).isEqualTo(string(answer))
			assertThat(page.color(R.id.status)).isEqualTo(if (taken) red else green)
			assertThat(page.text(R.id.test_box)).isNull()
			assertThat(state.threeFingerTap).isEqualTo(if (taken) SecurityPreferences.TAP_TAKEN else SecurityPreferences.TAP_LEFT)

			page.press(R.id.primary)
			assertThat(page.isFinishing).isEqualTo(!taken)
			if (taken) assertThat(page.text(R.id.step)).isEqualTo(string(ResR.string.phone_gestures_step, 1, 2))
			state.threeFingerTap = SecurityPreferences.TAP_NOT_SEEN
		}
	}

	@Test
	fun `a tap where the phone hides the third finger is told as not seen, and one finger says nothing`() {
		val page = page()
		page.press(R.id.primary)
		page.tap(taken = false, fingers = 1)
		assertThat(page.text(R.id.status)).isNull()

		page.tap(taken = true, fingers = 2, upTime = 3_000)
		assertThat(page.text(R.id.status)).isEqualTo(string(ResR.string.phone_gestures_test_not_seen))
		assertThat(page.text(R.id.test_box)).isNotNull()
		assertThat(state.threeFingerTap).isEqualTo(SecurityPreferences.TAP_NOT_SEEN)
	}

	@Test
	@Config(qualifiers = "w411dp-h891dp")
	fun `a finger of the test that lands on a button does not press it`() {
		val page = page()
		page.press(R.id.primary)
		page.tap(taken = false, fingers = 2)
		val button = page.findViewById<View>(R.id.secondary)
		val corner = IntArray(2).also(button::getLocationInWindow)
		val onButton = corner[0] + button.width / 2f to corner[1] + button.height / 2f
		page.tap(taken = false, fingers = 1, upTime = 3_000, first = onButton)
		check(page.text(R.id.step) != null) { "one finger does not press the button, so the test proves nothing" }
		page.onBackPressedDispatcher.onBackPressed()
		page.tap(taken = false, fingers = 2, upTime = 5_000)

		page.tap(taken = false, fingers = 2, upTime = 7_000, first = onButton)
		assertThat(page.text(R.id.title)).isEqualTo(string(ResR.string.phone_gestures_test_title))
	}

	@Test
	fun `a phone that passed the last test starts at the test`() {
		PhoneGestures.record(took = false)
		assertThat(page().text(R.id.title)).isEqualTo(string(ResR.string.phone_gestures_test_title))
	}

	@Test
	fun `each step is a page, which knows from the phone's switches whether the user did the step`() {
		phone("OPPO")
		val switches = listOf("oplus_customize_smart_apperceive_screen_capture", "oplus_customize_screenshot_enable_area_screenshot")
		switches.forEach { setSwitch(it, on = true) }
		val controller = steps()
		val page = controller.get()
		val step = string(ResR.string.phone_gestures_steps, string(ResR.string.phone_gestures_steps_oppo_screenshot))
		assertThat(page.text(R.id.text)).isEqualTo(step)
		assertThat(page.text(R.id.status)).isNull()

		controller.toSettingsAndBack { setSwitch(switches[0], on = false) }
		assertThat(page.text(R.id.status)).isEqualTo(string(ResR.string.phone_gestures_still_on))
		assertThat(page.text(R.id.text)).isEqualTo(step)

		controller.toSettingsAndBack { setSwitch(switches[1], on = false) }
		assertThat(page.text(R.id.status)).isEqualTo(string(ResR.string.phone_gestures_off))
		assertThat(page.text(R.id.text)).isNull()

		// This phone has no setting for the switch of the second place, so the app asks.
		page.press(R.id.primary)
		assertThat(page.text(R.id.step)).isEqualTo(string(ResR.string.phone_gestures_step, 2, 3))
		controller.toSettingsAndBack()
		assertThat(page.text(R.id.text)).isEqualTo(string(ResR.string.phone_gestures_ask))

		page.press(R.id.primary)
		assertThat(page.text(R.id.step)).isEqualTo(string(ResR.string.phone_gestures_step, 3, 3))
		page.tap(taken = false)
		page.press(R.id.primary)
		assertThat(page.isFinishing).isTrue()
	}

	@Test
	fun `the split screen switch of an OPPO phone is a secure setting, and tells like the others`() {
		phone("OPPO")
		val split = { on: Boolean -> Settings.Secure.putInt(context.contentResolver, "allow_resizeable_screen", if (on) 1 else 0) }
		setSwitch("oplus_customize_smart_apperceive_screen_capture", on = false)
		setSwitch("oplus_customize_screenshot_enable_area_screenshot", on = false)
		split(true)
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.TAKES)
		val controller = steps()
		val page = controller.get()
		page.press(R.id.primary)

		controller.toSettingsAndBack()
		assertThat(page.text(R.id.status)).isEqualTo(string(ResR.string.phone_gestures_still_on))
		controller.toSettingsAndBack { split(false) }
		assertThat(page.text(R.id.status)).isEqualTo(string(ResR.string.phone_gestures_off))
		assertThat(PhoneGestures.status(context)).isEqualTo(Status.MAY_TAKE)
	}

	@Test
	fun `a failed test after the steps leads to the first step that is not known to be done`() {
		phone("OPPO")
		setSwitch("oplus_customize_smart_apperceive_screen_capture", on = false)
		setSwitch("oplus_customize_screenshot_enable_area_screenshot", on = false)
		val controller = steps()
		val page = controller.get()
		page.press(R.id.primary)
		controller.toSettingsAndBack()
		page.press(R.id.primary)

		page.tap(taken = true)
		assertThat(page.text(R.id.status)).isEqualTo(string(ResR.string.phone_gestures_test_failed_again))
		page.press(R.id.primary)
		assertThat(page.text(R.id.step)).isEqualTo(string(ResR.string.phone_gestures_step, 2, 3))
	}

	@Test
	fun `a failed test with every known switch off leads to a search of the settings`() {
		phone("OnePlus")
		setSwitch("oem_acc_sensor_three_finger", on = false)
		val page = steps().get()
		page.press(R.id.primary)
		page.tap(taken = true)
		page.press(R.id.primary)
		val search = string(ResR.string.phone_gestures_steps, string(ResR.string.phone_gestures_steps_search))
		assertThat(page.text(R.id.text)).isEqualTo(search)
	}

	@Test
	fun `a user who does not find the switch gets a search, and then what to do without one`() {
		phone("OnePlus")
		setSwitch("oem_acc_sensor_three_finger", on = true)
		val controller = steps()
		val page = controller.get()
		assertThat(page.text(R.id.secondary)).isNull()
		controller.toSettingsAndBack()
		assertThat(page.text(R.id.secondary)).isEqualTo(string(ResR.string.phone_gestures_cannot_find))

		page.press(R.id.secondary)
		assertThat(page.text(R.id.title)).isEqualTo(string(ResR.string.phone_gestures_turn_off_all))
		controller.toSettingsAndBack()
		page.press(R.id.secondary)
		assertThat(page.text(R.id.text)).endsWith(string(ResR.string.phone_gestures_give_up))
		assertThat(page.text(R.id.secondary)).isEqualTo(string(ResR.string.phone_gestures_test_title))
	}

	@Test
	fun `a search from the first of two steps goes on to the second, whether it found the switch or not`() {
		// No switch of this phone can be read, as where the maker renamed them.
		phone("OPPO")
		for (found in listOf(true, false)) {
			val controller = steps()
			val page = controller.get()
			controller.toSettingsAndBack()
			page.press(R.id.secondary)
			page.press(R.id.secondary)
			assertThat(page.text(R.id.title)).isEqualTo(string(ResR.string.phone_gestures_turn_off_all))
			controller.toSettingsAndBack()
			if (!found) {
				page.press(R.id.secondary)
				assertThat(page.text(R.id.secondary)).isEqualTo(string(ResR.string.phone_gestures_next))
			}

			page.press(if (found) R.id.primary else R.id.secondary)
			assertThat(page.text(R.id.step)).isEqualTo(string(ResR.string.phone_gestures_step, 2, 3))
			assertThat(page.text(R.id.title)).isEqualTo(string(ResR.string.phone_gestures_turn_off_split))
		}
	}

	@Test
	fun `a step shows its picture at once, and the page stays when the screen is recreated`() {
		phone("OPPO")
		val controller = steps()
		val picture = {
			controller
				.get()
				.findViewById<ImageView>(R.id.picture)
				.takeIf { it.isVisible }
				?.let { shadowOf(it.drawable).createdFromResId }
		}
		assertThat(picture()).isEqualTo(R.drawable.three_finger_oppo_screenshot)

		controller.toSettingsAndBack()
		assertThat(picture()).isNull()
		controller.get().press(R.id.primary)
		assertThat(picture()).isEqualTo(R.drawable.three_finger_oppo_split_screen)
		controller.recreate()
		assertThat(picture()).isEqualTo(R.drawable.three_finger_oppo_split_screen)
		assertThat(controller.get().text(R.id.step)).isEqualTo(string(ResR.string.phone_gestures_step, 2, 3))
	}

	@Test
	fun `a step says how to come back, with Back on the side where this phone has the button`() {
		// As :app's manifest says: without it, a view stays left to right.
		context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_SUPPORTS_RTL
		for ((maker, direction) in listOf("OPPO" to View.LAYOUT_DIRECTION_RTL, "OnePlus" to View.LAYOUT_DIRECTION_LTR)) {
			phone(maker)
			setSwitch("oplus_customize_smart_apperceive_screen_capture", on = true)
			setSwitch("oem_acc_sensor_three_finger", on = true)
			val controller = steps()
			val page = controller.get()
			val bar = page.findViewById<View>(R.id.back_button)
			assertThat(page.text(R.id.way_back)).isEqualTo(string(ResR.string.phone_gestures_way_back))
			assertThat(bar.isVisible).isTrue()
			assertThat(bar.layoutDirection).isEqualTo(direction)
			assertThat(page.findViewById<View>(R.id.back_swipe).isVisible).isFalse()

			controller.toSettingsAndBack()
			assertThat(page.text(R.id.status)).isEqualTo(string(ResR.string.phone_gestures_still_on))
			assertThat(page.text(R.id.way_back)).isNotNull()
			assertThat(bar.isVisible).isFalse()

			// Nothing to come back from once the switches are off.
			setSwitch("oplus_customize_smart_apperceive_screen_capture", on = false)
			setSwitch("oplus_customize_screenshot_enable_area_screenshot", on = false)
			setSwitch("oem_acc_sensor_three_finger", on = false)
			controller.pause().resume()
			assertThat(page.text(R.id.way_back)).isNull()
		}
	}

	@Test
	@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
	fun `a phone without a bar of buttons goes back by a swipe`() {
		fun swipe(
			left: Int,
			bottom: Int,
		): Boolean {
			ShadowViewConfiguration.setHasPermanentMenuKey(false)
			val dp = context.resources.displayMetrics.density
			val bar = Insets.of((left * dp).toInt(), 0, 0, (bottom * dp).toInt())
			return BackButton.isSwipe(context, WindowInsetsCompat.Builder().setInsetsIgnoringVisibility(Type.navigationBars(), bar).build())
		}
		assertThat(swipe(left = 0, bottom = 48)).isFalse()
		assertThat(swipe(left = 48, bottom = 0)).isFalse()
		assertThat(swipe(left = 0, bottom = 24)).isTrue()
		assertThat(swipe(left = 0, bottom = 0)).isTrue()
		assertThat(BackButton.isSwipe(context, null)).isFalse()

		// Here the window has no bar at all.
		phone("OnePlus")
		setSwitch("oem_acc_sensor_three_finger", on = true)
		val page = steps().get()
		assertThat(page.text(R.id.way_back)).isEqualTo(string(ResR.string.phone_gestures_way_back_swipe))
		assertThat(page.findViewById<View>(R.id.back_swipe).isVisible).isTrue()
		assertThat(page.findViewById<View>(R.id.back_button).isVisible).isFalse()
	}

	@Test
	fun `Back goes to the page before, and leaves from the first`() {
		phone("OPPO")
		PhoneGestures.record(took = true)
		val page = page()
		page.press(R.id.primary)

		page.onBackPressedDispatcher.onBackPressed()
		assertThat(page.text(R.id.title)).isEqualTo(string(ResR.string.phone_gestures_title))
		assertThat(page.isFinishing).isFalse()
		page.onBackPressedDispatcher.onBackPressed()
		assertThat(page.isFinishing).isTrue()
	}

	@Test
	fun `steps that nobody tried say so`() {
		phone("vivo")
		assertThat(steps().get().text(R.id.text)).endsWith(string(ResR.string.phone_gestures_steps_untested, "vivo"))
		phone("OPPO")
		assertThat(steps().get().text(R.id.text)).doesNotContain("We did not try")
	}
}
