package org.appdevforall.codeonthego.security

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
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
import org.robolectric.shadows.ShadowSensor
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Instant Wipe's circle (ADFA-6510) as a screen's window, or a floating one, gets it, with Instant Hide off unless a test arms it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = WipeCircleTest.TestApp::class)
class WipeCircleTest {
	class TestApp :
		Application(),
		WipeServiceProvider {
		var triggers = 0
		var from: Context? = null
		override val wipeService: WipeService =
			object : WipeService {
				override fun trigger(context: Context) {
					triggers++
					from = context
				}

				override fun plan() = WipePlan(secureTargets = emptyList(), emptied = emptyList(), keep = emptySet())
			}
	}

	private class FakeState(
		override var armed: Boolean = false,
		override var wipeArmed: Boolean = false,
	) : HideState {
		override var hidden = false

		override fun neutralized(context: Context) = false
	}

	/** Counts the touches the screen itself gets. */
	class CountingActivity : Activity() {
		var touches = 0

		override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
			touches++
			return true
		}
	}

	class ExemptActivity :
		Activity(),
		InstantHide.GesturesExempt

	private val app get() = RuntimeEnvironment.getApplication() as TestApp
	private val state = FakeState(wipeArmed = true)
	private var secureOutside = false

	@Before
	fun mount() {
		InstantHide.state = state
		shadowOf(app.getSystemService(SensorManager::class.java)).addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY))
		InstantHide.register(app, onSecure = { secureOutside = it }) { _, _ -> }
	}

	@After
	fun unmount() {
		InstantHide.state = FakeState()
		InstantHide.controllers.clear()
		InstantHide.floatingWindowsShown(false)
		InstantHide.armedChanged()
		InstantHide.state = PreferencesHideState
		GestureDetectorHelper.threeFingersSeen = false
	}

	/**
	 * Draws a full circle, most of the screen wide, touch by touch, [shiftX] to the side; returns how many
	 * touches it took.
	 */
	private fun circle(
		shiftX: Float = 0f,
		send: (MotionEvent) -> Unit,
	): Int {
		val center = app.resources.displayMetrics.widthPixels / 2f
		val points =
			(0..STEPS).map { i ->
				val angle = 2 * PI * i / STEPS
				shiftX + center + 0.9f * center * cos(angle).toFloat() to center + 0.9f * center * sin(angle).toFloat()
			}
		send(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(points.first())))
		for (i in 1..STEPS) send(event(MotionEvent.ACTION_MOVE, 0, i * 20L, listOf(points[i])))
		send(event(MotionEvent.ACTION_UP, 0, STEPS * 20L + 10, listOf(points.last())))
		return STEPS + 2
	}

	@Test
	fun `a circle on a screen wipes once, and the screen gets each touch once, with Instant Hide on or off`() {
		for (hideArmed in listOf(false, true)) {
			state.armed = hideArmed
			app.triggers = 0
			val screen = Robolectric.buildActivity(CountingActivity::class.java).setup().get()

			val sent = circle { screen.window.callback.dispatchTouchEvent(it) }

			assertThat(app.triggers).isEqualTo(1)
			assertThat(screen.touches).isEqualTo(sent)
		}
	}

	/** Counts the touches the dialog itself gets. */
	private class CountingDialog(
		context: Context,
	) : Dialog(context) {
		var touches = 0

		override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
			touches++
			return true
		}
	}

	@Test
	fun `a circle on a dialog wipes once, and the dialog gets each touch once`() {
		val screen = Robolectric.buildActivity(CountingActivity::class.java).setup().get()
		val dialog = CountingDialog(screen).apply { show() }
		// As large as the screen, so the circle starts on the dialog: on Android 9, this test's default, a
		// touch that starts outside one is held until the finger lifts.
		dialog.window!!.setLayout(MATCH_PARENT, MATCH_PARENT)
		// Robolectric gives each test its own WindowManagerGlobal, so Curtains sees no new window; report it.
		Curtains.onRootViewsChangedListeners.forEach { it.onRootViewsChanged(dialog.window!!.decorView, true) }
		shadowOf(Looper.getMainLooper()).idle()

		var startedInside = false
		val sent =
			circle {
				if (it.actionMasked == MotionEvent.ACTION_DOWN) {
					val view = dialog.window!!.decorView
					startedInside = it.x < view.width && it.y < view.height
				}
				dialog.window!!.callback.dispatchTouchEvent(it)
			}
		assertThat(startedInside).isTrue()

		assertThat(app.triggers).isEqualTo(1)
		assertThat(app.from).isSameInstanceAs(screen)
		assertThat(dialog.touches).isEqualTo(sent)
	}

	// Android 9 closes a dialog as a finger lands outside it, and a closed dialog gets no more touches on a
	// device, so the circle could not complete.
	@Test
	@Config(sdk = [Build.VERSION_CODES.P])
	fun `on Android 9 a circle that starts outside a dialog finds it open to the end, and wipes once`() {
		val screen = Robolectric.buildActivity(CountingActivity::class.java).setup().get()
		val dialog = Dialog(screen).apply { show() }
		Curtains.onRootViewsChangedListeners.forEach { it.onRootViewsChanged(dialog.window!!.decorView, true) }
		shadowOf(Looper.getMainLooper()).idle()
		val callback = dialog.window!!.callback
		var closedEarly = false

		circle(shiftX = -5_000f) {
			callback.dispatchTouchEvent(it)
			if (it.actionMasked != MotionEvent.ACTION_UP && !dialog.isShowing) closedEarly = true
		}

		assertThat(closedEarly).isFalse()
		assertThat(app.triggers).isEqualTo(1)
	}

	@Test
	fun `a circle on an exempt screen, or with Instant Wipe off, does not wipe`() {
		val exempt = Robolectric.buildActivity(ExemptActivity::class.java).setup().get()
		circle { exempt.window.callback.dispatchTouchEvent(it) }

		state.wipeArmed = false
		val screen = Robolectric.buildActivity(CountingActivity::class.java).setup().get()
		circle { screen.window.callback.dispatchTouchEvent(it) }

		assertThat(app.triggers).isEqualTo(0)
	}

	private fun circleOnFloatingWindow() {
		val filter = InstantHide.floatingTouchFilter(app)
		var touches = 0
		val sent =
			circle {
				filter(it) {
					touches++
					true
				}
			}
		assertThat(touches).isEqualTo(sent)
	}

	@Test
	fun `a circle on a floating window over another app wipes once, from the Application`() {
		circleOnFloatingWindow()

		assertThat(app.triggers).isEqualTo(1)
		assertThat(app.from).isSameInstanceAs(app)
	}

	@Test
	fun `a circle on a floating window over an IDE screen wipes once, from that screen, which the wipe closes`() {
		val screen = Robolectric.buildActivity(CountingActivity::class.java).setup().get()

		circleOnFloatingWindow()

		assertThat(app.triggers).isEqualTo(1)
		assertThat(app.from).isSameInstanceAs(screen)
	}

	@Test
	fun `a circle on a floating window beside an exempt screen does not wipe until that screen stops`() {
		val exempt = Robolectric.buildActivity(ExemptActivity::class.java).setup()
		circleOnFloatingWindow()
		assertThat(app.triggers).isEqualTo(0)

		// Paused but still on show, as beside another app in split screen.
		exempt.pause()
		circleOnFloatingWindow()
		assertThat(app.triggers).isEqualTo(0)

		exempt.stop()
		circleOnFloatingWindow()
		assertThat(app.triggers).isEqualTo(1)
	}

	@Test
	fun `a circle on a floating window beside a paused ordinary screen wipes`() {
		Robolectric.buildActivity(CountingActivity::class.java).setup().pause()

		circleOnFloatingWindow()

		assertThat(app.triggers).isEqualTo(1)
	}

	@Test
	fun `a circle on a floating window with Instant Wipe off does not wipe`() {
		state.wipeArmed = false

		circleOnFloatingWindow()

		assertThat(app.triggers).isEqualTo(0)
	}

	@Test
	fun `Instant Wipe alone leaves screenshots, screen off and face down alone`() {
		val screen = Robolectric.buildActivity(CountingActivity::class.java).setup().get()
		InstantHide.floatingWindowsShown(true)
		InstantHide.armedChanged()

		assertThat(screen.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE).isEqualTo(0)
		assertThat(secureOutside).isFalse()
		assertThat(shadowOf(app.getSystemService(SensorManager::class.java)).listeners).isEmpty()
		app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
		shadowOf(Looper.getMainLooper()).idle()
		assertThat(state.hidden).isFalse()
		assertThat(screen.isFinishing).isFalse()
	}

	private companion object {
		const val STEPS = 60
	}
}
