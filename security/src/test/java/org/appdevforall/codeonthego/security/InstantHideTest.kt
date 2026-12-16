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
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputConnection
import android.widget.EditText
import android.widget.LinearLayout
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.ImeInput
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
		InstantHide.keyboardShown = InstantHide::softKeyboardShown
		ImeInput.setListener(null)
	}

	private fun idle(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))

	/** A resumed, focused activity with no base class of the IDE's, as the terminal is. */
	private fun focusedActivity(): ActivityController<Activity> =
		Robolectric
			.buildActivity(Activity::class.java)
			.setup()
			.windowFocusChanged(true)

	private fun pressKey(activity: Activity) {
		activity.window.callback.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
	}

	/** Gives [view] the focus in [activity], as a tap on it does. */
	private fun <V : View> focus(
		activity: Activity,
		view: V,
	): V {
		view.isFocusable = true
		view.isFocusableInTouchMode = true
		activity.setContentView(view)
		// Lay the view out first: focus taken before the first layout does not stick under Robolectric.
		shadowOf(Looper.getMainLooper()).idle()
		check(view.requestFocus()) { "requestFocus refused" }
		shadowOf(Looper.getMainLooper()).idle()
		check(view.isFocused) { "the view lost the focus" }
		// Robolectric's Activity.getCurrentFocus() returns only what the test sets, not the window's focus.
		shadowOf(activity).setCurrentFocus(view)
		check(activity.currentFocus === view) { "focus did not reach the window: ${activity.currentFocus}" }
		return view
	}

	/**
	 * A dialog shown over the activity of [controller], holding the focus, its window watched as Curtains
	 * reports it on a device.
	 */
	private fun focusedDialog(
		controller: ActivityController<Activity>,
		content: View? = null,
	): Dialog {
		val dialog = Dialog(controller.get())
		content?.let { dialog.setContentView(it) }
		showFocused(controller, dialog)
		return dialog
	}

	private fun showFocused(
		controller: ActivityController<Activity>,
		dialog: Dialog,
	) {
		dialog.show()
		// Robolectric replaces WindowManagerGlobal for each test, so Curtains, installed once, sees no
		// window after the first test's.
		InstantHide.watchWindow(dialog.window!!.decorView)
		shadowOf(Looper.getMainLooper()).idle()
		controller.windowFocusChanged(false)
		dialog.window!!.callback.onWindowFocusChanged(true)
	}

	/** The connection the keyboard types through into a view that wraps it, as the editor does. */
	private fun imeConnection(view: View): InputConnection = ImeInput.wrap(view, BaseInputConnection(view, true))!!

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

		idle(61)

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
	fun `typing keeps an armed screen from hiding for inactivity`() {
		state.armed = true
		val activity = focusedActivity().get()

		idle(50)
		pressKey(activity)
		idle(50)

		assertThat(state.hidden).isFalse()
	}

	@Test
	fun `an armed screen with no input hides after a minute and closes the floating windows`() {
		state.armed = true
		val activity = focusedActivity().get()

		idle(61)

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

		context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(state.hidden).isTrue()
		assertThat(hides).isEqualTo(1)
	}

	@Test
	fun `a screen whose popup has the focus does not hide until a minute after it is back`() {
		state.armed = true
		val controller = focusedActivity()

		controller.windowFocusChanged(false)
		idle(130)
		assertThat(state.hidden).isFalse()

		controller.windowFocusChanged(true)
		idle(59)
		assertThat(state.hidden).isFalse()
		idle(2)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `a key on a dialog keeps the screen from hiding, and a dialog left alone hides a minute later`() {
		state.armed = true
		val dialog = focusedDialog(focusedActivity())

		idle(50)
		dialog.window!!.callback.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
		idle(50)
		assertThat(state.hidden).isFalse()

		idle(11)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `scrolling a dialog with a mouse wheel keeps the screen from hiding`() {
		state.armed = true
		val dialog = focusedDialog(focusedActivity())

		idle(50)
		dialog.window!!.callback.dispatchGenericMotionEvent(
			MotionEvent.obtain(0, 0, MotionEvent.ACTION_SCROLL, 0f, 0f, 0),
		)
		idle(50)
		assertThat(state.hidden).isFalse()

		idle(11)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `a dialog dismissed into a window whose input is not seen does not hide the screen`() {
		state.armed = true
		InstantHide.keyboardShown = { false }
		val dialog = focusedDialog(focusedActivity())

		// Neither the dialog's loss of the focus nor the activity's regaining it is reported.
		dialog.dismiss()
		shadowOf(Looper.getMainLooper()).idle()
		idle(61)
		assertThat(state.hidden).isFalse()
	}

	@Test
	fun `a keyboard over a dialog with no focused view, in front of a text field, keeps the screen up`() {
		state.armed = true
		InstantHide.keyboardShown = { true }
		val controller = focusedActivity()
		val activity = controller.get()
		focus(activity, EditText(activity))
		val dialog = focusedDialog(controller)
		check(dialog.currentFocus !is EditText) { "the dialog has a text field in focus" }

		idle(61)
		assertThat(state.hidden).isFalse()
	}

	@Test
	fun `a three-finger tap on a dialog hides the screen`() {
		state.armed = true
		val callback = focusedDialog(focusedActivity()).window!!.callback
		val p1 = 100f to 100f
		val p2 = 200f to 100f
		val p3 = 300f to 100f

		callback.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 1_000, 1_000, listOf(p1)))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_005, listOf(p1, p2), actionIndex = 1))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN, 1_000, 1_010, listOf(p1, p2, p3), actionIndex = 2))
		callback.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 1_000, 1_300, listOf(p1)))
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `typing into a text field of a dialog keeps the screen from hiding`() {
		state.armed = true
		InstantHide.keyboardShown = { true }
		val controller = focusedActivity()
		val field = EditText(controller.get())
		val dialog = focusedDialog(controller, field)
		check(field.requestFocus()) { "requestFocus refused" }
		dialog.window!!.callback.onWindowFocusChanged(true)
		check(dialog.window!!.currentFocus === field) { "focus did not reach the dialog's window" }

		idle(50)
		field.setText("a")
		idle(50)
		assertThat(state.hidden).isFalse()

		idle(11)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `a dialog's text field that changes with no keyboard showing does not keep the screen up`() {
		state.armed = true
		InstantHide.keyboardShown = { false }
		val controller = focusedActivity()
		val field = EditText(controller.get())
		val dialog = focusedDialog(controller, field)
		check(field.requestFocus()) { "requestFocus refused" }
		dialog.window!!.callback.onWindowFocusChanged(true)

		idle(50)
		field.setText("a")
		idle(11)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `a keyboard over a dialog, typing into a view whose typing is not seen, keeps the screen up`() {
		state.armed = true
		val dialog = focusedDialog(focusedActivity())
		InstantHide.keyboardShown = { it === dialog.window }

		idle(61)
		assertThat(state.hidden).isFalse()
	}

	@Test
	fun `typing into another field of a dialog shown again keeps the screen from hiding`() {
		state.armed = true
		InstantHide.keyboardShown = { true }
		val controller = focusedActivity()
		val first = EditText(controller.get())
		val second = EditText(controller.get())
		val dialog =
			focusedDialog(
				controller,
				LinearLayout(controller.get()).apply {
					addView(first)
					addView(second)
				},
			)
		dialog.dismiss()
		shadowOf(Looper.getMainLooper()).idle()
		controller.windowFocusChanged(true)

		showFocused(controller, dialog)
		check(first.requestFocus()) { "requestFocus refused" }
		dialog.window!!.callback.onWindowFocusChanged(true)
		check(second.requestFocus()) { "requestFocus refused" }
		shadowOf(Looper.getMainLooper()).idle()

		idle(50)
		second.setText("a")
		idle(50)
		assertThat(state.hidden).isFalse()
	}

	@Test
	fun `closing the soft keyboard starts the inactivity minute again`() {
		state.armed = true
		var keyboard = false
		InstantHide.keyboardShown = { keyboard }
		val activity = focusedActivity().get()
		val layout = {
			activity.window.decorView.viewTreeObserver
				.dispatchOnGlobalLayout()
		}

		// The user taps the editor, types on the keyboard for 50 s, then closes it with the keyboard's key.
		keyboard = true
		layout()
		idle(50)
		keyboard = false
		layout()

		idle(59)
		assertThat(state.hidden).isFalse()
		idle(2)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `a soft keyboard left open over the editor does not keep the screen up`() {
		state.armed = true
		InstantHide.keyboardShown = { true }
		val activity = focusedActivity().get()
		imeConnection(focus(activity, View(activity)))

		idle(61)

		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `typing on the soft keyboard into the editor keeps the screen from hiding`() {
		state.armed = true
		InstantHide.keyboardShown = { true }
		val activity = focusedActivity().get()
		val connection = imeConnection(focus(activity, View(activity)))

		idle(50)
		connection.commitText("a", 1)
		idle(50)
		assertThat(state.hidden).isFalse()

		idle(11)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `a soft keyboard over a view whose typing is not seen still keeps the screen up`() {
		state.armed = true
		InstantHide.keyboardShown = { true }
		val activity = focusedActivity().get()
		focus(activity, View(activity))

		idle(130)

		assertThat(state.hidden).isFalse()
	}

	@Test
	fun `typing on the soft keyboard into a text field keeps the screen from hiding`() {
		state.armed = true
		InstantHide.keyboardShown = { true }
		val activity = focusedActivity().get()
		val field = focus(activity, EditText(activity))

		idle(50)
		field.setText("a")
		idle(50)
		assertThat(state.hidden).isFalse()

		idle(11)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `a text field focused before a pause still counts typing after the resume`() {
		state.armed = true
		InstantHide.keyboardShown = { true }
		val controller = focusedActivity()
		val activity = controller.get()
		val field = focus(activity, EditText(activity))

		controller.pause().resume()
		idle(50)
		field.setText("a")
		idle(50)
		assertThat(state.hidden).isFalse()

		idle(11)
		assertThat(state.hidden).isTrue()
	}

	@Test
	fun `soft-keyboard typing resets only the timer of the screen it is typed in`() {
		state.armed = true
		// Two screens resumed at once, as in split screen.
		val typedIn = focusedActivity().get()
		val beside = focusedActivity().get()
		val connection = imeConnection(focus(typedIn, View(typedIn)))

		idle(50)
		connection.commitText("a", 1)
		idle(11)

		assertThat(state.hidden).isTrue()
		assertThat(shadowOf(beside).nextStartedActivity?.component?.className)
			.isEqualTo(CryptogramActivity::class.java.name)
		assertThat(shadowOf(typedIn).nextStartedActivity).isNull()
	}

	@Test
	fun `the keyboard's edits are reported, and its reads and bookkeeping are not`() {
		val view = View(context)
		val reported = mutableListOf<View>()
		ImeInput.setListener { reported += it }
		val target =
			object : BaseInputConnection(view, true) {
				override fun commitText(
					text: CharSequence?,
					newCursorPosition: Int,
				) = false

				// The base classes send these to a window, which this view has none of.
				override fun sendKeyEvent(event: KeyEvent?) = true

				override fun performEditorAction(actionCode: Int) = true
			}
		val connection = ImeInput.wrap(view, target)!!

		connection.getTextBeforeCursor(1, 0)
		connection.finishComposingText()
		connection.setComposingRegion(0, 0)
		connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
		assertThat(reported).isEmpty()

		assertThat(connection.commitText("a", 1)).isFalse()
		connection.setComposingText("b", 1)
		connection.deleteSurroundingText(1, 0)
		connection.performEditorAction(0)
		assertThat(reported).containsExactly(view, view, view, view)
		assertThat(ImeInput.isWatched(view)).isTrue()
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
}
