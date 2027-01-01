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
import android.app.AlertDialog
import android.app.Dialog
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
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAppTask
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager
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
		var onTouch: (MotionEvent) -> Unit = {}
		override val gesturesExempt: Boolean get() = exempt

		override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
			onTouch(ev)
			return true
		}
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

	/** Two buttons side by side, each with its own touches: Android splits a gesture between them. */
	class TwoButtonActivity : Activity() {
		lateinit var leftButton: Button
		lateinit var rightButton: Button
		var clicks = 0
		val rightActions = mutableListOf<Int>()

		override fun onCreate(savedInstanceState: Bundle?) {
			super.onCreate(savedInstanceState)
			leftButton = Button(this).apply { setOnClickListener { clicks++ } }
			rightButton =
				Button(this).apply {
					setOnTouchListener { _, event ->
						rightActions += event.actionMasked
						false
					}
				}
			setContentView(
				LinearLayout(this).apply {
					for (button in listOf(leftButton, rightButton)) addView(button, LinearLayout.LayoutParams(150, 200))
				},
			)
		}

		fun inside(
			button: Button,
			x: Float,
		): Pair<Float, Float> {
			val at = IntArray(2).also { button.getLocationInWindow(it) }
			return at[0] + x to at[1] + 50f
		}
	}

	private val state = FakeState()
	private var hides = 0

	// One entry each time the IDE ended itself, for a disguise Android refused; that runs on a thread.
	private val endedHere = LinkedBlockingQueue<Unit>()
	private val originalKillIde = DisguiseProcess.killIde
	private val originalKillThis = DisguiseProcess.killThis
	private val context: Context = RuntimeEnvironment.getApplication()

	// What each conceal saw: the hidden flag, and the default launcher alias's state.
	private val conceals = mutableListOf<Pair<Boolean, Int>>()

	private fun defaultAliasState() =
		context.packageManager.getComponentEnabledSetting(ComponentName(context, LauncherAliasManager.DEFAULT_ALIAS))

	@Before
	fun mount() {
		InstantHide.state = state
		InstantHide.register(
			RuntimeEnvironment.getApplication(),
			onConceal = { _, _ -> conceals += state.hidden to defaultAliasState() },
		) { _, _ -> hides++ }
		// Counts a kill only if it would go on: a flag that reads as no hide stops a real one at once.
		DisguiseProcess.killIde = { _, keepGoing -> if (keepGoing()) endedHere.put(Unit) }
		DisguiseProcess.killThis = {}
	}

	@After
	fun unmount() {
		// InstantHide lives as long as the JVM: leave the next test none of this one's screens or receivers.
		InstantHide.state = FakeState()
		InstantHide.controllers.clear()
		InstantHide.floatingWindowsShown(false)
		InstantHide.armedChanged()
		InstantHide.state = PreferencesHideState
		GestureDetectorHelper.threeFingersSeen = false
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

	/** A dialog shown over [activity], its window watched as Curtains reports it on a device. */
	private fun shownDialog(activity: Activity): Dialog = watchShown(Dialog(activity))

	private fun watchShown(dialog: Dialog): Dialog {
		dialog.show()
		// Robolectric replaces WindowManagerGlobal for each test, so Curtains, installed once, sees no
		// window after the first test's. Reporting the window to Curtains' listeners still tests that
		// register() hooks dialogs.
		val rootView = dialog.window!!.decorView
		Curtains.onRootViewsChangedListeners.forEach { it.onRootViewsChanged(rootView, true) }
		shadowOf(Looper.getMainLooper()).idle()
		return dialog
	}

	private fun threeFingerTap(
		callback: Window.Callback,
		upTime: Long = 1_300,
	) {
		val p1 = 100f to 100f
		val p2 = 200f to 100f
		val p3 = 300f to 100f
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 1_000, 1_000, listOf(p1)))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_005, listOf(p1, p2), actionIndex = 1))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_010, listOf(p1, p2, p3), actionIndex = 2))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 1_000, upTime, listOf(p1)))
		shadowOf(Looper.getMainLooper()).idle()
	}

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

	private fun twoButtons() = Robolectric.buildActivity(TwoButtonActivity::class.java).setup().get()

	/** Taps with a finger on the left button and [others] on the right one, each lifting on its own, the left one first. */
	private fun tapLiftingLeftFirst(
		activity: TwoButtonActivity,
		others: Int,
	) {
		val window = activity.window.callback
		val right = List(others) { activity.inside(activity.rightButton, 30f + 40f * it) }
		val touches = listOf(activity.inside(activity.leftButton, 50f)) + right
		for (count in 1..touches.size) {
			val action = if (count == 1) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN
			window.dispatchTouchEvent(event(action, 0, 10L * count, touches.take(count), actionIndex = count - 1))
		}
		var ids = touches.indices.toList()
		while (ids.isNotEmpty()) {
			val action = if (ids.size == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
			window.dispatchTouchEvent(event(action, 0, 200L - 10 * ids.size, ids.map(touches::get), ids = ids))
			// A click runs from the looper, in time before the next finger lifts.
			shadowOf(Looper.getMainLooper()).idle()
			ids = ids.drop(1)
		}
	}

	@Test
	fun `a three-finger tap whose finger on a button lifts first hides and does not click it`() {
		state.armed = true
		val activity = twoButtons()

		tapLiftingLeftFirst(activity, others = 2)

		assertThat(state.hidden).isTrue()
		assertThat(activity.clicks).isEqualTo(0)
		assertThat(activity.rightActions.last()).isEqualTo(MotionEvent.ACTION_CANCEL)
	}

	@Test
	fun `a three-finger touch the phone takes away hides and does not click`() {
		state.armed = true
		val activity = twoButtons()
		val at = activity.inside(activity.leftButton, 50f)
		val window = activity.window.callback

		window.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(at)))
		window.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 0, 8, listOf(at, at), actionIndex = 1))
		window.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 0, 12, listOf(at, at, at), actionIndex = 2))
		assertThat(state.hidden).isFalse()
		window.dispatchTouchEvent(event(MotionEvent.ACTION_CANCEL, 0, 16, listOf(at, at, at)))
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(state.hidden).isTrue()
		assertThat(activity.clicks).isEqualTo(0)
	}

	@Test
	fun `a two-finger gesture reaches an armed screen in full`() {
		state.armed = true
		val activity = twoButtons()

		tapLiftingLeftFirst(activity, others = 1)

		assertThat(state.hidden).isFalse()
		assertThat(activity.clicks).isEqualTo(1)
		assertThat(activity.rightActions.first()).isEqualTo(MotionEvent.ACTION_DOWN)
		assertThat(activity.rightActions.last()).isEqualTo(MotionEvent.ACTION_UP)
	}

	@Test
	fun `the gesture after a three-finger one that did not hide works as usual`() {
		state.armed = true
		val activity = twoButtons()
		val at = activity.inside(activity.leftButton, 50f)
		val window = activity.window.callback
		window.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(at)))
		window.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 0, 5, listOf(at, at), actionIndex = 1))
		window.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 0, 10, listOf(at, at, at), actionIndex = 2))
		// Too slow to be the tap that hides.
		window.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 0, 5_000, listOf(at)))
		assertThat(activity.clicks).isEqualTo(0)

		tapLiftingLeftFirst(activity, others = 0)

		assertThat(state.hidden).isFalse()
		assertThat(activity.clicks).isEqualTo(1)
	}

	@Test
	fun `with Instant Hide off, a three-finger tap reaches the screen in full`() {
		val activity = twoButtons()

		tapLiftingLeftFirst(activity, others = 2)

		assertThat(activity.clicks).isEqualTo(1)
		assertThat(activity.rightActions).doesNotContain(MotionEvent.ACTION_CANCEL)
	}

	@Test
	fun `on an exempt screen, a three-finger gesture reaches the screen in full`() {
		state.armed = true
		val actions = mutableListOf<Int>()
		val activity = Robolectric.buildActivity(PartlyExemptActivity::class.java).setup().get()
		activity.onTouch = { actions += it.actionMasked }

		activity.window.callback.dispatchTouchEvent(fingers(3))

		assertThat(actions).containsExactly(MotionEvent.ACTION_MOVE)
	}

	@Test
	fun `the page that tells the way back does not hide when the user tries the taps there`() {
		state.armed = true
		val page = Robolectric.buildActivity(StealthIconActivity::class.java).setup().windowFocusChanged(true)

		threeFingerTap(page.get().window.callback)

		assertThat(hides).isEqualTo(0)
		assertThat(page.get().isFinishing).isFalse()
	}

	@Test
	fun `three fingers seen on a screen prove a touchscreen that declares no multi-touch`() {
		shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, false)
		val window = focusedActivity().get().window.callback

		window.dispatchTouchEvent(fingers(2))
		assertThat(GestureDetectorHelper.canReportThreeFingers(context)).isFalse()

		window.dispatchTouchEvent(fingers(3))
		assertThat(GestureDetectorHelper.canReportThreeFingers(context)).isTrue()
	}

	private fun fingers(count: Int): MotionEvent {
		val coords = List(count) { 100f * it to 100f }
		return event(MotionEvent.ACTION_MOVE, downTime = 0, eventTime = 5, coords = coords)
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
	fun `a hide conceals once, after setting the flag and before the launcher alias swap`() {
		state.armed = true
		Robolectric.buildActivity(Activity::class.java).setup()

		screenOff()

		// ADFA-7375: the launcher shortcuts go while the default alias is still as the manifest left it.
		assertThat(conceals).containsExactly(true to PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
		assertThat(defaultAliasState()).isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
	}

	@Test
	fun `concealed means hidden or neutralized`() {
		assertThat(InstantHide.isConcealed(context)).isFalse()
		state.wiped = true
		assertThat(InstantHide.isConcealed(context)).isTrue()
		state.wiped = false
		state.hidden = true
		assertThat(InstantHide.isConcealed(context)).isTrue()
	}

	@Test
	fun `a concealed check whose reads fail counts as concealed`() {
		// Armed, with a hidden flag that can't be read: the launcher shortcuts stay hidden.
		InstantHide.state =
			object : HideState {
				override val armed = true
				override val wipeArmed = false
				override var hidden: Boolean
					get() = error("prefs went away")
					set(_) {}

				override fun neutralized(context: Context) = false
			}
		assertThat(InstantHide.isConcealed(context)).isTrue()

		// A wiped-install check that fails counts as wiped, whatever the arm flags read.
		InstantHide.state =
			object : HideState {
				override val armed = false
				override val wipeArmed = false
				override var hidden = false

				override fun neutralized(context: Context): Boolean = error("no package service")
			}
		assertThat(InstantHide.isConcealed(context)).isTrue()
	}

	@Test
	fun `one screen-off broadcast hides once, however many IDE screens are open`() {
		state.armed = true
		// Both paused, as MainActivity under the editor: the screen going off can pause them before the
		// broadcast arrives.
		Robolectric.buildActivity(Activity::class.java).setup().pause()
		Robolectric.buildActivity(Activity::class.java).setup().pause()

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(hides).isEqualTo(1)
	}

	@Test
	fun `the screen going off does nothing on a wiped install whose settings can't be read`() {
		// A failed read counts as armed, and a hide would write the settings back.
		state.armed = true
		state.wiped = true
		InstantHide.armedChanged()

		screenOff()

		assertThat(state.hidden).isFalse()
		assertThat(hides).isEqualTo(0)
	}

	@Test
	fun `the screen going off hides an armed app whose last screen is gone`() {
		// As after the task is swiped away while a build or the terminal keeps the process running.
		state.armed = true
		focusedActivity().pause().stop().destroy()

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(hides).isEqualTo(1)
		assertThat(endedHere.poll(5, TimeUnit.SECONDS)).isNotNull()
	}

	@Test
	fun `an app that starts armed listens for the screen going off before any screen opens`() {
		state.armed = true
		InstantHide.register(RuntimeEnvironment.getApplication()) { _, _ -> hides++ }

		screenOff()

		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `only an armed app listens for the screen going off`() {
		fun listening() =
			shadowOf(RuntimeEnvironment.getApplication()).registeredReceivers.count {
				it.intentFilter.hasAction(Intent.ACTION_SCREEN_OFF)
			}
		focusedActivity()
		assertThat(listening()).isEqualTo(0)

		state.armed = true
		InstantHide.armedChanged()
		assertThat(listening()).isEqualTo(1)

		state.armed = false
		InstantHide.armedChanged()
		assertThat(listening()).isEqualTo(0)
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

	private fun gravity(z: Float) {
		val sensors = shadowOf(context.getSystemService(SensorManager::class.java))
		sensors.sendSensorEventToListeners(ShadowSensorManager.createSensorEvent(3, Sensor.TYPE_GRAVITY).apply { values[2] = z })
	}

	@Test
	fun `turning the phone face down hides a floating window that shows with every screen paused`() {
		val sensors = shadowOf(context.getSystemService(SensorManager::class.java))
		sensors.addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY))
		state.armed = true
		focusedActivity().pause()
		assertThat(sensors.listeners).isEmpty()

		InstantHide.floatingWindowsShown(true)
		gravity(9.8f)
		gravity(-9.8f)

		assertThat(state.hidden).isTrue()
		assertThat(hides).isEqualTo(1)
	}

	@Test
	fun `an app that is not armed reads no sensor for a floating window`() {
		val sensors = shadowOf(context.getSystemService(SensorManager::class.java))
		sensors.addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY))

		InstantHide.floatingWindowsShown(true)

		assertThat(sensors.listeners).isEmpty()
	}

	@Test
	fun `turning the phone face down on an exempt screen does not hide, floating window or not`() {
		shadowOf(context.getSystemService(SensorManager::class.java)).addSensor(ShadowSensor.newInstance(Sensor.TYPE_GRAVITY))
		state.armed = true
		val activity = Robolectric.buildActivity(PartlyExemptActivity::class.java).setup().get()
		InstantHide.floatingWindowsShown(true)

		gravity(9.8f)
		gravity(-9.8f)
		assertThat(state.hidden).isFalse()

		activity.exempt = false
		gravity(9.8f)
		gravity(-9.8f)
		assertThat(state.hidden).isTrue()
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
	fun `a three-finger tap on a dialog hides the screen`() {
		state.armed = true
		val dialog = shownDialog(focusedActivity().get())

		threeFingerTap(dialog.window!!.callback)

		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `a three-finger tap on a dialog does not hide while Instant Hide is off`() {
		val dialog = shownDialog(focusedActivity().get())

		threeFingerTap(dialog.window!!.callback)

		assertThat(state.hidden).isFalse()
	}

	@Test
	fun `a three-finger tap that hides does not click the dialog button it lands on`() {
		state.armed = true
		val activity = focusedActivity().get()
		var clicked = false
		val button = Button(activity).apply { setOnClickListener { clicked = true } }
		val dialog = Dialog(activity)
		dialog.setContentView(button, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		watchShown(dialog)

		threeFingerTap(dialog.window!!.callback)

		assertThat(state.hidden).isTrue()
		assertThat(clicked).isFalse()
	}

	@Test
	fun `a three-finger gesture on a dialog button, too slow to hide, does not click it`() {
		state.armed = true
		val activity = focusedActivity().get()
		var clicked = false
		val dialog = Dialog(activity)
		dialog.setContentView(
			Button(activity).apply { setOnClickListener { clicked = true } },
			ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
		)
		watchShown(dialog)

		threeFingerTap(dialog.window!!.callback, upTime = 5_000)

		assertThat(state.hidden).isFalse()
		assertThat(clicked).isFalse()
	}

	@Test
	fun `three fingers seen on a dialog prove a touchscreen that declares no multi-touch`() {
		shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, false)
		val dialog = shownDialog(focusedActivity().get())
		assertThat(GestureDetectorHelper.canReportThreeFingers(context)).isFalse()

		threeFingerTap(dialog.window!!.callback)

		assertThat(GestureDetectorHelper.canReportThreeFingers(context)).isTrue()
	}

	@Test
	fun `a tap on a dialog button still clicks it`() {
		val activity = focusedActivity().get()
		var clicked = false
		val button = Button(activity).apply { setOnClickListener { clicked = true } }
		val dialog = Dialog(activity)
		dialog.setContentView(button, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		watchShown(dialog)

		val callback = dialog.window!!.callback
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 1_000, 1_000, listOf(100f to 100f)))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 1_000, 1_050, listOf(100f to 100f)))
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(clicked).isTrue()
	}

	private val outside = listOf(-500f to -500f)

	@Test
	@Config(sdk = [Build.VERSION_CODES.P])
	fun `on Android 9 a three-finger tap whose first finger is outside the dialog hides`() {
		state.armed = true
		val dialog = shownDialog(focusedActivity().get())
		val callback = dialog.window!!.callback
		val two = outside + (100f to 100f)
		val three = two + (200f to 100f)

		callback.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 1_000, 1_000, outside))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_005, two, actionIndex = 1))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_010, three, actionIndex = 2))
		// A closed dialog gets no more touches on a device, so the tap could not complete.
		assertThat(dialog.isShowing).isTrue()

		callback.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 1_000, 1_300, outside))
		assertThat(state.hidden).isTrue()
	}

	@Test
	@Config(sdk = [Build.VERSION_CODES.P])
	fun `on Android 9 a tap outside a dialog still closes it while armed`() {
		state.armed = true
		val dialog = shownDialog(focusedActivity().get())
		val callback = dialog.window!!.callback

		callback.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 1_000, 1_000, outside))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 1_000, 1_050, outside))

		assertThat(dialog.isShowing).isFalse()
		assertThat(state.hidden).isFalse()
	}

	@Test
	@Config(sdk = [Build.VERSION_CODES.P])
	fun `on Android 9 a touch outside a dialog closes it at once while Instant Hide is off`() {
		val dialog = shownDialog(focusedActivity().get())

		dialog.window!!.callback.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 1_000, 1_000, outside))

		assertThat(dialog.isShowing).isFalse()
	}

	@Test
	fun `a three-finger tap on a dialog hides and clicks nothing, though the finger on a button lifts first`() {
		state.armed = true
		var clicks = 0
		val dialog =
			AlertDialog
				.Builder(focusedActivity().get())
				.setMessage("Delete the file?")
				.setPositiveButton("Delete") { _, _ -> clicks++ }
				.create()
		watchShown(dialog)
		val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
		val at = IntArray(2).also { button.getLocationInWindow(it) }
		val p1 = at[0] + button.width / 2f to at[1] + button.height / 2f
		val p2 = 20f to 20f
		val p3 = 60f to 20f
		val callback = dialog.window!!.callback

		callback.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 0, 0, listOf(p1)))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 0, 10, listOf(p1, p2), actionIndex = 1))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 0, 20, listOf(p1, p2, p3), actionIndex = 2))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_UP, 0, 100, listOf(p1, p2, p3), actionIndex = 0))
		// The click runs from the looper, in time before the next finger lifts.
		shadowOf(Looper.getMainLooper()).idle()
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_UP, 0, 110, listOf(p2, p3), actionIndex = 0, ids = listOf(1, 2)))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 0, 120, listOf(p3), ids = listOf(2)))

		assertThat(clicks).isEqualTo(0)
		assertThat(state.hidden).isTrue()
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
	fun `conceal passes quiet on to the hook`() {
		val quietSeen = mutableListOf<Boolean>()
		InstantHide.register(RuntimeEnvironment.getApplication(), onConceal = { _, quiet -> quietSeen += quiet }) { _, _ -> }
		InstantHide.conceal(context, quiet = true)
		InstantHide.conceal(context)
		assertThat(quietSeen).containsExactly(true, false).inOrder()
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
