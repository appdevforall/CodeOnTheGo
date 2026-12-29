package org.appdevforall.codeonthego.editor.floating

import android.app.Application
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.floating.model.DockableContent
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.floating.service.FloatingTabService
import org.appdevforall.codeonthego.floating.window.FloatingWindowHost
import org.appdevforall.codeonthego.floating.window.WindowBounds
import org.appdevforall.codeonthego.logging.provider.IdeLogRouter
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.InstantHide
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

/**
 * ADFA-40: a floating window is a window of a service, which no activity's FLAG_SECURE or gesture covers.
 * Not in the IDE's own Application: its start-up runs on in the background and can end the test's process.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = FloatingWindowInstantHideTest.TestApp::class)
class FloatingWindowInstantHideTest {
	open class TestApp : BaseApplication()

	private val context: Application = RuntimeEnvironment.getApplication()
	private val scope = MainScope()
	private lateinit var service: ServiceController<FloatingTabService>

	private var contentFails = false

	private val content =
		object : DockableContent {
			override val id = "instant-hide-test"
			override val title = "Main.kt"

			override fun onCreateView(
				context: Context,
				host: FloatingWindowHost,
			): View = View(context)

			override fun onDestroyView() {
				if (contentFails) error("content")
			}
		}

	private val windows
		get() = Shadow.extract<ShadowWindowManagerImpl>(context.getSystemService(WindowManager::class.java)).views

	private val secure
		get() = (windows.single().layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_SECURE != 0

	private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))

	private fun arm(on: Boolean) {
		SecurityPreferences.instantHideEnabled = on
		InstantHide.armedChanged()
		idle()
	}

	@Before
	fun setUp() {
		SecurityPreferences.isHiddenStateActive = false
		registerInstantHide(context, scope)
		shadowOf(context.getSystemService(SensorManager::class.java)).addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY))
		DockingManager.undock(content, WindowBounds(0, 100, 600, 800))
		service = Robolectric.buildService(FloatingTabService::class.java).create()
		idle()
	}

	@After
	fun tearDown() {
		SecurityPreferences.isHiddenStateActive = false
		arm(false)
		DockingManager.remove(content.id)
		service.destroy()
		idle()
		scope.cancel()
		DockingManager.touchFilter = null
	}

	@Test
	fun `arming keeps a floating window already open out of screenshots, and disarming lets it back in`() {
		assertThat(secure).isFalse()

		arm(true)
		assertThat(secure).isTrue()

		// A tap makes the window take the keyboard, which sets its flags anew.
		touch(MotionEvent.ACTION_DOWN, 1, 0)
		touch(MotionEvent.ACTION_UP, 1, 10)
		assertThat(secure).isTrue()

		arm(false)
		assertThat(secure).isFalse()
	}

	@Test
	fun `a three-finger tap on a floating window hides and closes it`() {
		arm(true)

		threeFingerTap()

		assertThat(SecurityPreferences.isHiddenStateActive).isTrue()
		assertThat(DockingManager.windows.value).isEmpty()
		assertThat(windows).isEmpty()
	}

	@Test
	fun `a real wipe closes the floating windows and logs nothing, not even a failure`() {
		val logs = mutableListOf<String>()
		val sink = IdeLogRouter.ExternalSink { _, logger, message, _ -> if (logger == "InstantHideWindows") logs += message }
		IdeLogRouter.addSink(sink)
		contentFails = true
		try {
			InstantHide.hideOutsideActivities(context, quiet = true)
			assertThat(DockingManager.windows.value).isEmpty()
			idle()
			assertThat(windows).isEmpty()
			assertThat(logs).isEmpty()

			// The same failure, not quiet, is logged.
			DockingManager.undock(content, WindowBounds(0, 100, 600, 800))
			InstantHide.hideOutsideActivities(context)
			assertThat(logs).hasSize(1)
		} finally {
			IdeLogRouter.removeSink(sink)
		}
	}

	@Test
	fun `with Instant Hide off, a three-finger tap on a floating window does not hide`() {
		threeFingerTap()

		assertThat(SecurityPreferences.isHiddenStateActive).isFalse()
		assertThat(windows).hasSize(1)
	}

	@Test
	fun `the face-down sensor runs while a floating window shows and no screen does, once armed`() {
		val sensors = shadowOf(context.getSystemService(SensorManager::class.java))
		assertThat(sensors.listeners).isEmpty()

		arm(true)
		assertThat(sensors.listeners).hasSize(1)

		DockingManager.remove(content.id)
		idle()
		assertThat(sensors.listeners).isEmpty()
	}

	private fun threeFingerTap() {
		touch(MotionEvent.ACTION_DOWN, 1, 0)
		touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 10)
		touch(MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 3, 20)
		touch(MotionEvent.ACTION_POINTER_UP or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 3, 100)
		touch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, 110)
		touch(MotionEvent.ACTION_UP, 1, 120)
		idle()
	}

	private fun touch(
		action: Int,
		fingers: Int,
		time: Long,
	) {
		val properties = Array(fingers) { MotionEvent.PointerProperties().apply { id = it } }
		val coords =
			Array(fingers) {
				MotionEvent.PointerCoords().apply {
					x = 100f + 100f * it
					y = 400f
				}
			}
		windows
			.single()
			.dispatchTouchEvent(MotionEvent.obtain(0, time, action, fingers, properties, coords, 0, 0, 1f, 1f, 0, 0, 0, 0))
	}
}
