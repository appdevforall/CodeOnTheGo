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
	fun givenAddViewFailsAfterTheRootWasRegistered_whenShown_thenTheRootIsReleased() {
		// Before Android 14, WindowManagerGlobal registers the root before setView throws.
		val windowManager = RecordingWindowManager(realWindowManager(), addFailures = 1, failAfterAdd = true)
		val manager = managerWith(windowManager)

		manager.show()

		assertThat(windowManager.added).hasSize(1)
		assertThat(windowViews()).doesNotContain(windowManager.added[0])
		assertThat(manager.overlayView).isNull()
	}

	@Test
	fun givenAShowFailed_whenShownHiddenAndFailingAgain_thenEveryShowReusesTheFailedView() {
		// Robolectric runs this class on Android 10.
		val windowManager = RecordingWindowManager(realWindowManager(), addFailures = 1)
		val manager = managerWith(windowManager)
		manager.show()
		manager.show()
		manager.hide()
		windowManager.addFailures = 1

		manager.show()
		manager.show()

		// On Android 9 to 12 the failed root keeps the first view for good; a new view would be pinned by
		// the second failure as well.
		val first = windowManager.added[0]
		assertThat(windowManager.added).containsExactly(first, first, first, first)
		assertThat(manager.overlayView).isSameInstanceAs(first)
	}

	@Test
	@Config(sdk = [33])
	fun givenAShowFailedOnAndroid13_whenShownHiddenAndShownAgain_thenTheLastShowHasANewView() {
		val windowManager = RecordingWindowManager(realWindowManager(), addFailures = 1)
		val manager = managerWith(windowManager)
		manager.show()
		manager.show()
		manager.hide()

		manager.show()

		// From Android 13 a failed root lets go of its view, so a hidden view is not kept.
		assertThat(windowManager.added).hasSize(3)
		assertThat(windowManager.added[1]).isSameInstanceAs(windowManager.added[0])
		assertThat(windowManager.added[2]).isNotSameInstanceAs(windowManager.added[0])
		assertThat(manager.overlayView).isSameInstanceAs(windowManager.added[2])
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
	fun givenTheRemovalFailedOnce_whenHiddenAgainAndShown_thenNoSecondOverlayIsAdded() {
		val windowManager = RecordingWindowManager(realWindowManager())
		val manager = managerWith(windowManager)
		manager.show()
		val shown = manager.overlayView!!
		windowManager.removeFailure = IllegalStateException("a view's detach callback threw")
		manager.hide()
		// On Android a retry returns normally but removes nothing: ViewRootImpl marked itself removed.
		windowManager.removeFailure = null

		manager.hide()
		manager.show()

		assertThat(manager.overlayView).isSameInstanceAs(shown)
		assertThat(windowManager.added).containsExactly(shown)
	}

	@Test
	fun givenAKeptViewWasHidden_whenShownAgain_thenItsActionsAreRefreshed() {
		val windowManager = RecordingWindowManager(realWindowManager(), addFailures = 1)
		val manager = managerWith(windowManager)
		manager.show()
		manager.show()
		manager.hide()
		val adapter = windowManager.added[0].findViewById<RecyclerView>(R.id.actions).adapter!!
		var refreshes = 0
		adapter.registerAdapterDataObserver(
			object : RecyclerView.AdapterDataObserver() {
				override fun onChanged() {
					refreshes++
				}
			},
		)

		manager.show()

		// While hidden the view missed refreshActions(), so its buttons would show old states.
		assertThat(manager.overlayView).isSameInstanceAs(windowManager.added[0])
		assertThat(refreshes).isEqualTo(1)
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

	/**
	 * Records adds and removals, and can fail the next adds or each immediate removal; the rest goes to
	 * the real window manager. With [failAfterAdd], a failing add reaches the real window manager first.
	 */
	private class RecordingWindowManager(
		private val real: WindowManager,
		var addFailures: Int = 0,
		var removeFailure: RuntimeException? = null,
		private val failAfterAdd: Boolean = false,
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
				if (failAfterAdd) real.addView(view, params)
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
