package org.appdevforall.codeonthego.services.debug

import android.content.Context
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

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

	@Test
	fun givenAShownOverlay_whenItIsHidden_thenTheManagerKeepsNoView() {
		val manager = manager()
		manager.show()
		assertThat(manager.overlayView).isNotNull()

		manager.hide()

		// DebuggerService keeps the manager while it runs; a view kept here would leak (ADFA-7743).
		assertThat(manager.overlayView).isNull()
	}

	@Test
	fun givenAHiddenOverlay_whenItIsShownAgain_thenItHasANewViewWithTheActions() {
		val manager = manager()
		manager.show()
		val first = manager.overlayView
		manager.hide()

		manager.show()

		val second = manager.overlayView
		assertThat(second).isNotNull()
		assertThat(second).isNotSameInstanceAs(first)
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
		val manager = manager()
		manager.show()
		manager.hide()

		manager.hide()

		assertThat(manager.overlayView).isNull()
	}
}
