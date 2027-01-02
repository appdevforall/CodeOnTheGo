package org.appdevforall.codeonthego.services.debug

import android.app.Activity
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.debug.SuspendResumeVmAction
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale

/** ADFA-7849: a tap on a debugger button counts exactly when the debugger can act on it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = DebuggerActionsOverlayAdapterTest.TestApp::class)
class DebuggerActionsOverlayAdapterTest {
	open class TestApp : BaseApplication()

	private val step = FakeAction()
	private val debugger = mockk<IDEDebugClientImpl>(relaxed = true) { every { isVmConnected() } returns true }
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

	@After
	fun tearDown() {
		Lookup.getDefault().unregister(IDEDebugClientImpl::class.java)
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
		assertThat(button().alpha).isEqualTo(MaterialColors.ALPHA_DISABLED)

		show(possible = true)
		assertThat(button().alpha).isEqualTo(1f)
	}

	@Test
	fun `a press on Pause does not resume the app when a stop comes first`() {
		showPauseButton()

		touch(MotionEvent.ACTION_DOWN)
		every { debugger.isVmSuspended() } returns true
		redraw()
		touch(MotionEvent.ACTION_UP)
		// The action runs on another thread.
		Thread.sleep(500)
		verify(exactly = 0) { debugger.resumeVm() }

		tap()
		verify(timeout = 5000, exactly = 1) { debugger.resumeVm() }
	}

	@Test
	fun `a tap on a Pause button that missed a stop redraws it, and the next tap resumes`() {
		showPauseButton()
		every { debugger.isVmSuspended() } returns true

		tap()
		Thread.sleep(500)
		verify(exactly = 0) { debugger.resumeVm() }

		layout()
		assertThat(button().contentDescription).isEqualTo(buttons.context.getString(R.string.debugger_resume))
		tap()
		verify(timeout = 5000, exactly = 1) { debugger.resumeVm() }
	}

	@Test
	fun `a press on a gray button counts when a stop comes before it ends`() {
		show(possible = false)

		touch(MotionEvent.ACTION_DOWN)
		step.possible = true
		redraw()
		touch(MotionEvent.ACTION_UP)

		assertThat(step.runs).isEqualTo(1)
	}

	@Test
	fun `a stop after a tap on Pause does not turn it into Resume`() {
		showPauseButton()
		val pause = SuspendResumeVmAction(buttons.context)
		val tap = ActionData.create(buttons.context)
		pause.prepare(tap)
		every { debugger.isVmSuspended() } returns true

		runBlocking { pause.execAction(tap) }

		verify(exactly = 0) { debugger.resumeVm() }
	}

	@Test
	fun `Pause works after the language changed`() {
		showPauseButton()
		val config = Configuration(buttons.resources.configuration).apply { setLocale(Locale("pt", "BR")) }
		@Suppress("DEPRECATION")
		buttons.resources.updateConfiguration(config, buttons.resources.displayMetrics)
		assertThat(buttons.context.getString(R.string.debugger_suspend)).isNotEqualTo(button().contentDescription)

		tap()

		verify(timeout = 5000, exactly = 1) { debugger.suspendVm() }
	}

	@Test
	fun `a click without a press counts after a press that was cancelled`() {
		showPauseButton()
		touch(MotionEvent.ACTION_DOWN)
		touch(MotionEvent.ACTION_CANCEL)

		assertResumesOnClickWithoutPress()
	}

	@Test
	fun `a click without a press counts after a press that slid off the button`() {
		showPauseButton()
		touch(MotionEvent.ACTION_DOWN)
		touch(MotionEvent.ACTION_MOVE, x = 499f, y = 499f)
		touch(MotionEvent.ACTION_UP, x = 499f, y = 499f)

		assertResumesOnClickWithoutPress()
		verify(exactly = 0) { debugger.suspendVm() }
	}

	/** Stops the app, then clicks as a keyboard or a screen reader does. */
	private fun assertResumesOnClickWithoutPress() {
		every { debugger.isVmSuspended() } returns true
		redraw()

		button().performClick()

		verify(timeout = 5000, exactly = 1) { debugger.resumeVm() }
	}

	@Test
	fun `a screen reader hears the name of a button and whether it can act`() {
		show(possible = false)
		assertThat(button().contentDescription).isEqualTo("Step")
		assertThat(button().createAccessibilityNodeInfo().isEnabled).isFalse()

		show(possible = true)
		assertThat(button().createAccessibilityNodeInfo().isEnabled).isTrue()
	}

	private fun showPauseButton() {
		Lookup.getDefault().update(IDEDebugClientImpl::class.java, debugger)
		buttons.adapter = DebuggerActionsOverlayAdapter(listOf(SuspendResumeVmAction(buttons.context)))
		redraw()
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

	private fun touch(
		action: Int,
		x: Float = button().width / 2f,
		y: Float = button().height / 2f,
	) {
		val now = SystemClock.uptimeMillis()
		val event = MotionEvent.obtain(now, now, action, x, y, 0)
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
