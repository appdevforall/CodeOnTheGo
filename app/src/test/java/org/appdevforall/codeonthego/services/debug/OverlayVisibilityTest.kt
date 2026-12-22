package org.appdevforall.codeonthego.services.debug

import android.app.Activity
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import org.appdevforall.codeonthego.activities.editor.BaseEditorActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OverlayVisibilityTest {
	private val target = "com.example.target"
	private val editor = mockk<BaseEditorActivity>(relaxed = true)
	private val otherScreen = mockk<Activity>(relaxed = true)
	private val targetInFront = ForegroundAppState(10123, 4567, arrayOf(target))
	private val launcherInFront = ForegroundAppState(10001, 1234, arrayOf("com.example.launcher"))

	private fun show(
		state: ForegroundAppState,
		activity: Activity?,
		cogoInFront: Boolean,
		isAttached: Boolean,
		directDebug: Boolean,
	) = shouldShowOverlay(state, activity, cogoInFront, target, isAttached, directDebug)

	@Test
	fun withoutShizuku_anAttachedVmShowsTheOverlayOutsideCoGo() {
		assertThat(show(ForegroundAppState.EMPTY, null, cogoInFront = false, isAttached = true, directDebug = true)).isTrue()
	}

	@Test
	fun withoutShizuku_anAttachedVmShowsTheOverlayOverTheEditor() {
		assertThat(show(ForegroundAppState.EMPTY, editor, cogoInFront = true, isAttached = true, directDebug = true)).isTrue()
	}

	@Test
	fun withoutShizuku_otherCoGoScreensHideTheOverlay() {
		assertThat(show(ForegroundAppState.EMPTY, otherScreen, cogoInFront = true, isAttached = true, directDebug = true)).isFalse()
	}

	@Test
	fun withoutShizuku_anAttachedVmShowsTheOverlayWhenCoGoIsInTheBackground() {
		// The last resumed CoGo screen stays set while CoGo is in the background.
		assertThat(show(ForegroundAppState.EMPTY, otherScreen, cogoInFront = false, isAttached = true, directDebug = true)).isTrue()
		assertThat(show(ForegroundAppState.EMPTY, editor, cogoInFront = false, isAttached = true, directDebug = true)).isTrue()
	}

	@Test
	fun withoutShizuku_noAttachedVmHidesTheOverlay() {
		assertThat(show(ForegroundAppState.EMPTY, null, cogoInFront = false, isAttached = false, directDebug = true)).isFalse()
	}

	@Test
	fun experimentOff_anEmptyStateHidesTheOverlayAsBefore() {
		assertThat(show(ForegroundAppState.EMPTY, null, cogoInFront = false, isAttached = true, directDebug = false)).isFalse()
		assertThat(show(ForegroundAppState.EMPTY, editor, cogoInFront = true, isAttached = true, directDebug = false)).isFalse()
	}

	@Test
	fun withShizuku_theForegroundAppStillDecides() {
		assertThat(show(targetInFront, null, cogoInFront = false, isAttached = false, directDebug = false)).isTrue()
		assertThat(show(launcherInFront, null, cogoInFront = false, isAttached = true, directDebug = false)).isFalse()
	}
}
