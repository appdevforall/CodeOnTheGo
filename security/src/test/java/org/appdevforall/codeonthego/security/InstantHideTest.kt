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
import android.app.Dialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.MotionEvent
import android.view.Window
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
import java.time.Duration
import org.appdevforall.codeonthego.resources.R as ResR

@RunWith(RobolectricTestRunner::class)
class InstantHideTest {
	private class FakeState(
		override var armed: Boolean = false,
		override var hidden: Boolean = false,
	) : HideState

	private val state = FakeState()
	private var hides = 0
	private val context: Context = RuntimeEnvironment.getApplication()

	@Before
	fun mount() {
		InstantHide.state = state
		InstantHide.register(RuntimeEnvironment.getApplication()) { hides++ }
	}

	@After
	fun unmount() {
		InstantHide.state = PreferencesHideState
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
	private fun shownDialog(activity: Activity): Dialog {
		val dialog = Dialog(activity)
		dialog.show()
		// Robolectric replaces WindowManagerGlobal for each test, so Curtains, installed once, sees no
		// window after the first test's.
		InstantHide.watchWindow(dialog.window!!.decorView)
		shadowOf(Looper.getMainLooper()).idle()
		return dialog
	}

	private fun threeFingerTap(callback: Window.Callback) {
		val p1 = 100f to 100f
		val p2 = 200f to 100f
		val p3 = 300f to 100f
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 1_000, 1_000, listOf(p1)))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_005, listOf(p1, p2), actionIndex = 1))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_010, listOf(p1, p2, p3), actionIndex = 2))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 1_000, 1_300, listOf(p1)))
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
		// The screen below keeps its screen-off receiver while paused, as MainActivity under the editor.
		Robolectric.buildActivity(Activity::class.java).setup()
		Robolectric.buildActivity(Activity::class.java).setup()

		screenOff()

		assertThat(state.hidden).isTrue()
		assertThat(hides).isEqualTo(1)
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
}
