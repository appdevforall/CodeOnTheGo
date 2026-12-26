package org.appdevforall.codeonthego.services.debug

import android.app.Activity
import android.graphics.drawable.Drawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.utils.disabledAlpha
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** ADFA-7849: a tap on a debugger button counts exactly when the debugger can act on it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = DebuggerActionsOverlayAdapterTest.TestApp::class)
class DebuggerActionsOverlayAdapterTest {
	open class TestApp : BaseApplication()

	private val step = FakeAction()
	private lateinit var buttons: RecyclerView

	@Before
	fun setUp() {
		val controller = Robolectric.buildActivity(Activity::class.java)
		val activity = controller.get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		// In a window: a view outside one never runs the click that a tap posts.
		controller.setup()
		buttons =
			RecyclerView(activity).apply {
				layoutManager = LinearLayoutManager(activity)
				adapter = DebuggerActionsOverlayAdapter(listOf(step))
			}
		activity.setContentView(buttons)
	}

	@Test
	fun `a tap after a stop counts before the button is redrawn`() {
		show(possible = false)
		step.possible = true

		tap()

		assertThat(step.runs).isEqualTo(1)
	}

	@Test
	fun `a tap after a step began does nothing before the button is redrawn`() {
		show(possible = true)
		step.possible = false

		tap()

		assertThat(step.runs).isEqualTo(0)
	}

	@Test
	fun `a redraw during a tap does not cancel the tap`() {
		show(possible = true)

		touch(MotionEvent.ACTION_DOWN)
		redraw()
		touch(MotionEvent.ACTION_UP)

		assertThat(step.runs).isEqualTo(1)
	}

	@Test
	fun `a button is grayed out until its action is possible again`() {
		show(possible = false)
		assertThat(button().alpha).isEqualTo(buttons.context.disabledAlpha)

		show(possible = true)
		assertThat(button().alpha).isEqualTo(1f)
	}

	private fun show(possible: Boolean) {
		step.possible = possible
		redraw()
	}

	/** As DebugOverlayManager.refreshActions does. */
	private fun redraw() {
		buttons.adapter!!.notifyDataSetChanged()
		layout()
	}

	private fun layout() {
		val size = View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
		buttons.measure(size, size)
		buttons.layout(0, 0, 500, 500)
		shadowOf(Looper.getMainLooper()).idle()
	}

	private fun button() = buttons.getChildAt(0)

	private fun tap() {
		touch(MotionEvent.ACTION_DOWN)
		touch(MotionEvent.ACTION_UP)
	}

	private fun touch(action: Int) {
		val now = SystemClock.uptimeMillis()
		val event = MotionEvent.obtain(now, now, action, button().width / 2f, button().height / 2f, 0)
		buttons.dispatchTouchEvent(event)
		event.recycle()
		shadowOf(Looper.getMainLooper()).idle()
	}

	private class FakeAction : ActionItem {
		var possible = false
		var runs = 0

		override val id = "test.step"
		override var label = "Step"
		override var visible = true
		override var enabled = true
		override var icon: Drawable? = null
		override var requiresUIThread = true
		override var location = ActionItem.Location.DEBUGGER_ACTIONS

		override fun prepare(data: ActionData) {
			super.prepare(data)
			enabled = possible
		}

		override suspend fun execAction(data: ActionData): Any {
			runs++
			return Unit
		}
	}
}
