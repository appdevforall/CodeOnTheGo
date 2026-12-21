package org.appdevforall.codeonthego.services.debug

import android.content.Context
import android.content.ContextWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.PopupWindow
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.idetooltips.ActiveTooltip
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DebugOverlayManagerTest {
	private var previousTestMode: String? = null

	@Before
	fun setUp() {
		previousTestMode = System.setProperty("androidide.test.mode", "true")
		ShadowSettings.setCanDrawOverlays(true)
	}

	@After
	fun tearDown() {
		val previous = previousTestMode
		if (previous == null) System.clearProperty("androidide.test.mode") else System.setProperty("androidide.test.mode", previous)
	}

	private fun manager() = DebugOverlayManager.create(ApplicationProvider.getApplicationContext<Context>())

	private fun realWindowManager(): WindowManager {
		val app = ApplicationProvider.getApplicationContext<Context>()
		return app.getSystemService(WindowManager::class.java)
	}

	// The default display's window views, as Robolectric records them on each addView and removeView.
	private fun windowViews(): List<View> = Shadow.extract<ShadowWindowManagerImpl>(realWindowManager()).views

	private fun managerWith(windowManager: WindowManager): DebugOverlayManager {
		val app = ApplicationProvider.getApplicationContext<Context>()
		val context =
			object : ContextWrapper(app) {
				override fun getSystemService(name: String): Any? {
					if (name == Context.WINDOW_SERVICE) return windowManager
					return super.getSystemService(name)
				}
			}
		return DebugOverlayManager.create(context)
	}

	@Test
	fun givenAShownOverlay_whenItIsHidden_thenTheManagerKeepsNoView() {
		val manager = manager()
		manager.show()
		val shown = manager.overlayView
		assertThat(shown).isNotNull()
		assertThat(windowViews()).contains(shown)

		manager.hide()

		// DebuggerService keeps the manager while it runs; a view kept here would leak (ADFA-7743).
		assertThat(manager.overlayView).isNull()
		assertThat(windowViews()).doesNotContain(shown)
	}

	@Test
	fun givenAShownOverlay_whenItIsHidden_thenItsWindowIsRemovedBeforeHideReturns() {
		val windowManager = RecordingWindowManager(realWindowManager())
		val manager = managerWith(windowManager)
		manager.show()
		val shown = manager.overlayView!!

		manager.hide()

		// removeView detaches the root only on a later message, and a tooltip lookup that resumes
		// before it would still see the root attached and show over it.
		assertThat(windowManager.removedImmediately).containsExactly(shown)
		assertThat(windowManager.removedLater).isEmpty()
	}

	@Test
	fun givenAddViewFails_whenShown_thenTheNewViewIsRemovedAndNotKept() {
		val windowManager = RecordingWindowManager(realWindowManager(), addFailures = 1)
		val manager = managerWith(windowManager)

		manager.show()

		// Before Android 14, WindowManagerGlobal keeps a view whose addView failed.
		assertThat(windowManager.added).hasSize(1)
		assertThat(windowManager.removedImmediately).containsExactlyElementsIn(windowManager.added)
		assertThat(manager.overlayView).isNull()
	}

	@Test
	fun givenAddViewFailsAndItsCleanupThrows_whenShown_thenShowReturnsWithoutAView() {
		// Before Android 14, a root that let go of the view removes it and then throws this.
		val failure = IllegalStateException("root let go of the view")
		val windowManager = RecordingWindowManager(realWindowManager(), addFailures = 1, removeFailure = failure)
		val manager = managerWith(windowManager)

		manager.show()

		assertThat(windowManager.removedImmediately).containsExactlyElementsIn(windowManager.added)
		assertThat(manager.overlayView).isNull()
	}

	@Test
	fun givenAddViewFailed_whenShownAgain_thenItReusesTheFailedView() {
		val windowManager = RecordingWindowManager(realWindowManager(), addFailures = 1)
		val manager = managerWith(windowManager)
		manager.show()

		manager.show()

		// On Android 9 to 12 a failed window root keeps its view, so a new view per try would leak.
		assertThat(windowManager.added).hasSize(2)
		assertThat(windowManager.added[1]).isSameInstanceAs(windowManager.added[0])
		assertThat(manager.overlayView).isSameInstanceAs(windowManager.added[0])
	}

	@Test
	fun givenTheRemovalFails_whenHidden_thenTheViewIsKeptAndNoSecondOverlayIsAdded() {
		val windowManager = RecordingWindowManager(realWindowManager())
		val manager = managerWith(windowManager)
		manager.show()
		val shown = manager.overlayView!!
		windowManager.removeFailure = IllegalStateException("a view's detach callback threw")

		manager.hide()
		manager.show()

		// The view may still be on screen; dropping it would let show() add a second overlay.
		assertThat(manager.overlayView).isSameInstanceAs(shown)
		assertThat(windowManager.added).containsExactly(shown)
	}

	@Test
	fun givenTheWindowIsAlreadyGone_whenHidden_thenTheViewIsDropped() {
		val windowManager = RecordingWindowManager(realWindowManager())
		val manager = managerWith(windowManager)
		manager.show()
		windowManager.removeFailure = IllegalArgumentException("not attached to window manager")

		manager.hide()

		assertThat(manager.overlayView).isNull()
	}

	@Test
	fun givenTheTooltipDismissalThrows_whenHidden_thenTheWindowIsStillRemoved() {
		val windowManager = RecordingWindowManager(realWindowManager())
		val manager = managerWith(windowManager)
		manager.show()
		val root = manager.overlayView!!
		val tooltip =
			object : PopupWindow(TextView(root.context), 100, 100) {
				override fun dismiss(): Unit = throw IllegalStateException("dismiss failed")
			}
		ActiveTooltip.shown(tooltip, root)

		manager.hide()

		assertThat(windowManager.removedImmediately).containsExactly(root)
		assertThat(manager.overlayView).isNull()
	}

	@Test
	fun givenATooltipOverTheOverlay_whenItIsHidden_thenTheTooltipIsDismissed() {
		val manager = manager()
		manager.show()
		val root = manager.overlayView!!
		val tooltip = PopupWindow(TextView(root.context), 100, 100)
		tooltip.showAtLocation(root, Gravity.NO_GRAVITY, 0, 0)
		ActiveTooltip.shown(tooltip, root)

		manager.hide()

		// An open tooltip's listeners hold the overlay's root view.
		assertThat(tooltip.isShowing).isFalse()
	}

	@Test
	fun givenAHiddenOverlay_whenItIsShownAgain_thenItHasANewViewWithTheActions() {
		val manager = manager()
		manager.show()
		val first = manager.overlayView!!
		manager.hide()

		manager.show()

		val second = manager.overlayView
		assertThat(second).isNotNull()
		assertThat(second).isNotSameInstanceAs(first)
		assertThat(windowViews()).doesNotContain(first)
		assertThat(windowViews()).contains(second)
		val actions = second!!.findViewById<RecyclerView>(R.id.actions)
		assertThat(actions.adapter).isNotNull()
	}

	@Test
	fun givenNoOverlayPermission_whenShown_thenNoViewIsKept() {
		ShadowSettings.setCanDrawOverlays(false)
		val manager = manager()

		manager.show()

		assertThat(manager.overlayView).isNull()
	}

	@Test
	fun givenAHiddenOverlay_whenHiddenAgain_thenNothingHappens() {
		val windowManager = RecordingWindowManager(realWindowManager())
		val manager = managerWith(windowManager)
		manager.show()
		manager.hide()

		manager.hide()

		assertThat(windowManager.removedImmediately).hasSize(1)
		assertThat(windowManager.removedLater).isEmpty()
		assertThat(manager.overlayView).isNull()
	}

	/** Records adds and removals, and can fail the first adds or each immediate removal; the rest goes to the real window manager. */
	private class RecordingWindowManager(
		private val real: WindowManager,
		private var addFailures: Int = 0,
		var removeFailure: RuntimeException? = null,
	) : WindowManager by real {
		val added = mutableListOf<View>()
		val removedImmediately = mutableListOf<View>()
		val removedLater = mutableListOf<View>()

		override fun addView(
			view: View,
			params: ViewGroup.LayoutParams,
		) {
			added += view
			if (addFailures > 0) {
				addFailures--
				throw WindowManager.InvalidDisplayException("display removed")
			}
			real.addView(view, params)
		}

		override fun removeView(view: View) {
			removedLater += view
			real.removeView(view)
		}

		override fun removeViewImmediate(view: View) {
			removedImmediately += view
			removeFailure?.let { throw it }
			real.removeViewImmediate(view)
		}
	}
}
