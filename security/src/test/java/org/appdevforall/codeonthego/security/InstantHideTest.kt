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
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Looper
import android.view.MotionEvent
import android.view.WindowManager
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppTask
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSensor
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.appdevforall.codeonthego.resources.R as ResR

@RunWith(RobolectricTestRunner::class)
class InstantHideTest {
	private class FakeState(
		override var armed: Boolean = false,
		override var wipeArmed: Boolean = false,
		override var hidden: Boolean = false,
		var wiped: Boolean = false,
	) : HideState {
		/** What reading the settings file again finds: another process's change, if a test sets one. */
		var onReread: () -> Unit = {}

		override fun neutralized(context: Context): Boolean = wiped

		override fun reread() = onReread()
	}

	/** Exempt only while [exempt], as Settings is only on the Instant Hide page. */
	class PartlyExemptActivity :
		Activity(),
		InstantHide.GesturesExempt {
		var exempt = true
		override val gesturesExempt: Boolean get() = exempt
	}

	/** A screen whose every activity start throws, as one Android refuses with an exception does. */
	class RefusingActivity : Activity() {
		override fun startActivity(
			intent: Intent?,
			options: Bundle?,
		): Unit = throw SecurityException("refused")
	}

	/** Records the action of each touch the activity itself gets. */
	class TouchRecordingActivity : Activity() {
		val actions = mutableListOf<Int>()

		override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
			actions += ev.actionMasked
			return true
		}
	}

	private val state = FakeState()
	private var hides = 0

	// One entry each time the IDE ended itself, for a disguise Android refused; that runs on a thread.
	private val endedHere = LinkedBlockingQueue<Unit>()
	private val originalKillIde = DisguiseProcess.killIde
	private val originalKillThis = DisguiseProcess.killThis
	private val context: Context = RuntimeEnvironment.getApplication()

	@Before
	fun mount() {
		InstantHide.state = state
		InstantHide.register(RuntimeEnvironment.getApplication()) { _, _ -> hides++ }
		// Counts a kill only if it would go on: a flag that reads as no hide stops a real one at once.
		DisguiseProcess.killIde = { _, keepGoing -> if (keepGoing()) endedHere.put(Unit) }
		DisguiseProcess.killThis = {}
	}

	@After
	fun unmount() {
		InstantHide.state = PreferencesHideState
		DisguiseProcess.killIde = originalKillIde
		DisguiseProcess.killThis = originalKillThis
	}

	private fun idle(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))

	private fun screenOff() {
		context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
		shadowOf(Looper.getMainLooper()).idle()
	}

	/** A resumed, focused activity with no base class of the IDE's, as the terminal is. */
	private fun focusedActivity(): ActivityController<Activity> =
		Robolectric
			.buildActivity(Activity::class.java)
			.setup()
			.windowFocusChanged(true)

	/** A task of the app's in Recents, started by [baseClass]. */
	private fun appTask(baseClass: String): ActivityManager.AppTask =
		ShadowAppTask.newInstance().also {
			Shadow.extract<ShadowAppTask>(it).setTaskInfo(
				ActivityManager.RecentTaskInfo().apply { baseIntent = Intent().setClassName(context, baseClass) },
			)
		}

	private fun removed(task: ActivityManager.AppTask) = Shadow.extract<ShadowAppTask>(task).isFinishedAndRemoved

	private fun setAppTasks(vararg tasks: ActivityManager.AppTask) =
		shadowOf(context.getSystemService(ActivityManager::class.java)).setAppTasks(tasks.toList())

	@Test
	fun `while hidden, any activity is replaced by the disguise as it is created`() {
		state.hidden = true

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		assertThat(activity.isFinishing).isTrue()
		val next = shadowOf(activity).nextStartedActivity
		assertThat(next.component?.className).isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a screen reads the settings again as it opens, so a hide another process recorded counts`() {
		state.onReread = { state.hidden = true }

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		assertThat(activity.isFinishing).isTrue()
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a screen reads the settings again as it resumes`() {
		val screen = Robolectric.buildActivity(Activity::class.java).create().start()
		state.onReread = { state.hidden = true }

		screen.resume()

		assertThat(screen.get().isFinishing).isTrue()
	}

	@Test
	fun `a wiped install sends every activity to the disguise even with the hidden flag clear`() {
		state.wiped = true

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		assertThat(activity.isFinishing).isTrue()
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a screen that can't read whether it is hidden goes to the disguise`() {
		InstantHide.state =
			object : HideState {
				override val armed = true
				override val wipeArmed = false
				override var hidden: Boolean
					get() = error("prefs went away")
					set(_) {}

				override fun neutralized(context: Context) = false
			}

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		assertThat(activity.isFinishing).isTrue()
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a screen that can't read whether it is hidden, with neither feature on, is left alone`() {
		InstantHide.state =
			object : HideState {
				override val armed = false
				override val wipeArmed = false
				override var hidden: Boolean
					get() = error("prefs went away")
					set(_) {}

				override fun neutralized(context: Context) = false
			}

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		assertThat(activity.isFinishing).isFalse()
	}

	@Test
	fun `a wiped install whose hidden flag can't be read still goes to the disguise`() {
		InstantHide.state =
			object : HideState {
				override val armed = false
				override val wipeArmed = false
				override var hidden: Boolean
					get() = error("prefs went away")
					set(_) {}

				override fun neutralized(context: Context) = true
			}

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		assertThat(activity.isFinishing).isTrue()
	}

	@Test
	fun `a trigger whose arm flag can't be read still hides`() {
		InstantHide.state =
			object : HideState {
				override val armed: Boolean get() = error("prefs went away")
				override val wipeArmed = false
				override var hidden = false

				override fun neutralized(context: Context) = false
			}
		val activity = focusedActivity().get()

		context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(hides).isEqualTo(1)
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a hide trigger whose read fails still hides`() {
		var failReads = false
		InstantHide.state =
			object : HideState {
				override val armed = true
				override val wipeArmed = false
				override var hidden: Boolean = false
					get() = if (failReads) error("prefs went away") else field
					set(value) {
						if (failReads) error("prefs went away")
						field = value
					}

				override fun neutralized(context: Context) = false
			}
		val activity = focusedActivity().get()
		failReads = true

		context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(hides).isEqualTo(1)
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a redirect while hidden reuses the running disguise instead of clearing its task`() {
		state.hidden = true

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		val flags = shadowOf(activity).nextStartedActivity.flags
		assertThat(flags and Intent.FLAG_ACTIVITY_CLEAR_TASK).isEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_CLEAR_TOP).isNotEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_SINGLE_TOP).isNotEqualTo(0)
	}

	@Test
	fun `the disguise has a task of its own, which disabling the launcher alias cannot remove`() {
		val info = context.packageManager.getActivityInfo(ComponentName(context, CryptogramActivity::class.java), 0)

		// Not empty either: a redirect must find the running disguise's task to reuse it.
		assertThat(info.taskAffinity).isNotEmpty()
		assertThat(info.taskAffinity).isNotEqualTo(context.applicationInfo.taskAffinity)
	}

	@Test
	fun `a hide removes the IDE's tasks from Recents and keeps the disguise's`() {
		state.armed = true
		val ide = appTask("org.appdevforall.codeonthego.activities.SplashActivity")
		val disguise = appTask(CryptogramActivity::class.java.name)
		setAppTasks(ide, disguise)
		focusedActivity()

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(removed(ide)).isTrue()
		assertThat(removed(disguise)).isFalse()
	}

	@Test
	fun `a redirect while hidden removes the entry point's task and keeps the disguise's`() {
		state.hidden = true
		val entryPoint = appTask("org.appdevforall.codeonthego.StealthAliasActivity1")
		val disguise = appTask(CryptogramActivity::class.java.name)
		setAppTasks(entryPoint, disguise)

		Robolectric.buildActivity(Activity::class.java).create()

		assertThat(removed(entryPoint)).isTrue()
		assertThat(removed(disguise)).isFalse()
	}

	@Test
	fun `an armed screen with no IDE base class gets FLAG_SECURE`() {
		state.armed = true

		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

		assertThat(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE).isNotEqualTo(0)
	}

	@Test
	fun `an armed screen left with no input does not hide on its own`() {
		state.armed = true
		focusedActivity()

		idle(600)

		assertThat(state.hidden).isFalse()
		assertThat(hides).isEqualTo(0)
	}

	@Test
	fun `once hidden, the rest of the tap that hid reaches the screen as a cancel, not a click`() {
		state.armed = true
		val activity = Robolectric.buildActivity(TouchRecordingActivity::class.java).setup().get()
		val window = activity.window.callback

		window.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN))
		// The tap's third finger hid; the first finger is still on a button, as Run.
		state.hidden = true
		window.dispatchTouchEvent(touch(MotionEvent.ACTION_UP))

		assertThat(activity.actions).containsExactly(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL).inOrder()
	}

	private fun touch(action: Int) = MotionEvent.obtain(0L, 0L, action, 100f, 100f, 0)

	@Test
	fun `the screen going off hides an armed screen and closes the floating windows`() {
		state.armed = true
		val activity = focusedActivity().get()

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(hides).isEqualTo(1)
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `one screen-off broadcast hides once, however many IDE screens are open`() {
		state.armed = true
		// Each keeps its screen-off receiver while paused, as MainActivity under the editor: the screen
		// going off can pause them before the broadcast arrives.
		Robolectric.buildActivity(Activity::class.java).setup().pause()
		Robolectric.buildActivity(Activity::class.java).setup().pause()

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(hides).isEqualTo(1)
	}

	@Test
	fun `a hide whose disguise Android refuses ends the IDE itself`() {
		// Android starts no activity for an app with none on screen, as when the screen goes off (F2125):
		// no task of the disguise's then.
		state.armed = true
		focusedActivity()

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(endedHere.poll(5, TimeUnit.SECONDS)).isNotNull()
	}

	@Test
	fun `a hide whose disguise can't even be asked for still ends the IDE`() {
		state.armed = true
		Robolectric
			.buildActivity(RefusingActivity::class.java)
			.setup()
			.windowFocusChanged(true)

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(endedHere.poll(5, TimeUnit.SECONDS)).isNotNull()
	}

	@Test
	fun `a hide whose disguise starts leaves ending the IDE to the disguise`() {
		state.armed = true
		setAppTasks(appTask(CryptogramActivity::class.java.name))
		focusedActivity()

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(endedHere.poll(500, TimeUnit.MILLISECONDS)).isNull()
	}

	// A hidden flag whose write fails, as on a full disk: it reads as no hide.
	private fun unsavedFlag() {
		InstantHide.state =
			object : HideState {
				override val armed = true
				override val wipeArmed = false
				override var hidden: Boolean
					get() = false
					set(_) = error("disk full")

				override fun neutralized(context: Context) = false
			}
	}

	@Test
	fun `a hidden flag that can't be saved still shows the disguise`() {
		unsavedFlag()
		val activity = focusedActivity().get()

		screenOff()

		assertThat(hides).isEqualTo(1)
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a hide whose flag can't be saved ends the IDE when Android refuses the disguise`() {
		unsavedFlag()
		focusedActivity()

		screenOff()

		assertThat(endedHere.poll(5, TimeUnit.SECONDS)).isNotNull()
	}

	@Test
	fun `a hide whose flag can't be saved ends the IDE though the disguise starts`() {
		// The disguise reads the same flag to know whether to end the IDE: it reads as no hide.
		unsavedFlag()
		setAppTasks(appTask(CryptogramActivity::class.java.name))
		focusedActivity()

		screenOff()

		assertThat(endedHere.poll(5, TimeUnit.SECONDS)).isNotNull()
	}

	@Test
	fun `the stealth icon opens the disguise though the hidden flag was lost`() {
		// LauncherAliasManager tells the stealth icon is on by the real icon being off.
		context.packageManager.setComponentEnabledSetting(
			ComponentName(context, "org.appdevforall.codeonthego.activities.SplashActivity"),
			PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
			PackageManager.DONT_KILL_APP,
		)

		val activity = Robolectric.buildActivity(Activity::class.java).create().get()

		assertThat(state.hidden).isFalse()
		assertThat(activity.isFinishing).isTrue()
		assertThat(shadowOf(activity).nextStartedActivity.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
	}

	@Test
	fun `a screen exempt only part of the time hides once its exemption ends`() {
		// Settings is exempt only on the Instant Hide page; every other page hides (F2127).
		state.armed = true
		val activity = Robolectric.buildActivity(PartlyExemptActivity::class.java).setup().get()

		screenOff()
		assertThat(state.hidden).isFalse()

		activity.exempt = false
		screenOff()
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `arming starts the face-down sensor of a screen already resumed, and disarming stops it`() {
		val sensors = shadowOf(context.getSystemService(SensorManager::class.java))
		sensors.addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY))
		// On a large screen this one stays resumed beside Settings, where the user arms.
		focusedActivity()
		assertThat(sensors.listeners).isEmpty()

		state.armed = true
		InstantHide.armedChanged()
		assertThat(sensors.listeners).hasSize(1)

		state.armed = false
		InstantHide.armedChanged()
		assertThat(sensors.listeners).isEmpty()
	}

	@Test
	fun `masking removes ordinary notifications and neutralises a foreground service's`() {
		val manager = context.getSystemService(NotificationManager::class.java)
		manager.createNotificationChannel(NotificationChannel("c", "c", NotificationManager.IMPORTANCE_LOW))
		val service =
			Notification
				.Builder(context, "c")
				.setSmallIcon(ResR.drawable.ic_stealth_notification)
				.setContentTitle("Building MyApp")
				.build()
				.apply { flags = flags or Notification.FLAG_FOREGROUND_SERVICE }
		manager.notify(1, service)
		manager.notify(
			2,
			Notification
				.Builder(context, "c")
				.setSmallIcon(ResR.drawable.ic_stealth_notification)
				.setContentTitle("Build finished")
				.build(),
		)

		NeutralNotifications.mask(context)

		val shown = manager.activeNotifications
		assertThat(shown.map { it.id }).containsExactly(1)
		assertThat(
			shown
				.single()
				.notification.extras
				.getString(Notification.EXTRA_TITLE),
		).isEqualTo(context.getString(ResR.string.stealth_app_name))
	}

	@Test
	fun `a disguise that started finishes the screen even when the tasks cannot be listed`() {
		fun failureLogs() = ShadowLog.getLogsForTag("InstantHide").map { it.msg }

		val quietly = Robolectric.buildActivity(NoTasksActivity::class.java).setup().get()
		InstantHide.showDisguise(quietly, InstantHide.newDisguiseIntent(quietly), quiet = true)
		assertThat(quietly.isFinishing).isTrue()
		assertThat(failureLogs()).isEmpty()
		// The same failure, not quiet, is logged: the call above did fail to list the tasks.
		val loudly = Robolectric.buildActivity(NoTasksActivity::class.java).setup().get()
		InstantHide.showDisguise(loudly, InstantHide.newDisguiseIntent(loudly))
		assertThat(loudly.isFinishing).isTrue()
		assertThat(failureLogs()).containsExactly("Failed to list the app's tasks while showing the disguise")
	}

	class NoTasksActivity : Activity() {
		override fun getSystemService(name: String): Any? {
			if (name == Context.ACTIVITY_SERVICE) throw IllegalStateException("no tasks")
			return super.getSystemService(name)
		}
	}

	@Test
	fun `a quiet hide passes quiet on and logs nothing when its steps fail`() {
		val quietSeen = mutableListOf<Boolean>()
		InstantHide.register(RuntimeEnvironment.getApplication()) { _, quiet ->
			quietSeen += quiet
			throw IllegalStateException("a floating window")
		}
		val noNotifications =
			object : ContextWrapper(context) {
				override fun getSystemService(name: String): Any? {
					if (name == Context.NOTIFICATION_SERVICE) throw IllegalStateException("no notifications")
					return super.getSystemService(name)
				}
			}

		fun failureLogs() = ShadowLog.getLogsForTag("InstantHide").map { it.msg }

		InstantHide.hideOutsideActivities(noNotifications, quiet = true)
		assertThat(failureLogs()).isEmpty()
		// The same failures, not quiet, are logged: both steps of the hide above did fail.
		InstantHide.hideOutsideActivities(noNotifications)
		assertThat(failureLogs())
			.containsExactly("Failed to close the app's floating windows on hide", "Failed to mask the notifications on hide")
		assertThat(quietSeen).containsExactly(true, false).inOrder()
	}
}
