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
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.children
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
import org.robolectric.shadows.ShadowBuild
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
	) {
		val down = upTime - 50
		val points = List(fingers) { 100f * (it + 1) to 300f }
		dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, down, down, points.take(1)))
		for (i in 1 until fingers) {
			dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, down, down + 5 * i, points.take(i + 1), actionIndex = i))
		}
		val end = if (taken) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
		dispatchTouchEvent(event(end, down, upTime, if (taken) points else points.take(1)))
		shadowOf(Looper.getMainLooper()).idle()
	}

	private fun page() = Robolectric.buildActivity(PhoneGesturesActivity::class.java).setup().get()

	private fun Activity.text(id: Int) = findViewById<TextView>(id).text.toString()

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
	fun `the check says whether the phone took the tap, and keeps the answer`() {
		phone("Google")
		val page = page()
		assertThat(page.findViewById<View>(R.id.check_result).isVisible).isFalse()
		assertThat(page.text(R.id.status)).isEqualTo(context.getString(ResR.string.phone_gestures_status_unknown))
		val red = ContextCompat.getColor(context, ResR.color.security_warning)
		val statusColor = { page.findViewById<TextView>(R.id.status).currentTextColor }
		assertThat(statusColor()).isEqualTo(red)

		page.tap(taken = true)
		assertThat(page.text(R.id.check_result)).isEqualTo(context.getString(ResR.string.phone_gestures_check_taken))
		assertThat(page.text(R.id.status)).isEqualTo(context.getString(ResR.string.phone_gestures_status_takes))
		assertThat(statusColor()).isEqualTo(red)

		page.tap(taken = false, upTime = 3_000)
		assertThat(page.text(R.id.check_result)).isEqualTo(context.getString(ResR.string.phone_gestures_check_left))
		assertThat(page.text(R.id.status)).isEqualTo(context.getString(ResR.string.phone_gestures_status_leaves))
		assertThat(statusColor()).isEqualTo(ContextCompat.getColor(context, R.color.success_green))
	}

	@Test
	fun `a tap where the phone hides the third finger is told as not seen, and one finger says nothing`() {
		val page = page()
		page.tap(taken = false, fingers = 1)
		assertThat(page.findViewById<View>(R.id.check_result).isVisible).isFalse()

		page.tap(taken = true, fingers = 2, upTime = 3_000)
		assertThat(page.text(R.id.check_result)).isEqualTo(context.getString(ResR.string.phone_gestures_check_not_seen))
		assertThat(state.threeFingerTap).isEqualTo(SecurityPreferences.TAP_NOT_SEEN)
	}

	@Test
	fun `the pictures stay hidden until the user asks, this phone's first, and stay open when the page is recreated`() {
		phone("OnePlus")
		val controller = Robolectric.buildActivity(PhoneGesturesActivity::class.java).setup()
		val details = controller.get().findViewById<ViewGroup>(R.id.details)
		assertThat(details.isVisible).isFalse()
		assertThat(details.childCount).isEqualTo(0)

		controller.get().findViewById<View>(R.id.more).performClick()
		assertThat(details.isVisible).isTrue()
		val pictures = details.children.filterIsInstance<ImageView>().toList()
		assertThat(pictures).hasSize(3)
		assertThat(pictures.first().contentDescription).isEqualTo(context.getString(ResR.string.phone_gestures_picture_oneplus))

		controller.recreate()
		assertThat(controller.get().findViewById<View>(R.id.details).isVisible).isTrue()
	}

	@Test
	fun `the steps are this maker's, with a note when nobody tried them`() {
		phone("OPPO")
		assertThat(page().text(R.id.steps)).isEqualTo(context.getString(ResR.string.phone_gestures_steps_oppo))
		phone("vivo")
		val steps = page().text(R.id.steps)
		assertThat(steps).startsWith(context.getString(ResR.string.phone_gestures_steps_vivo))
		assertThat(steps).endsWith(context.getString(ResR.string.phone_gestures_steps_untested, "vivo"))
		phone("Google")
		assertThat(page().text(R.id.steps)).isEqualTo(context.getString(ResR.string.phone_gestures_steps_other))
	}
}
