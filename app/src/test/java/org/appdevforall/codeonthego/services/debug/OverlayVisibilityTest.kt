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

	@Test
	fun withoutShizuku_anAttachedVmShowsTheOverlayOutsideCoGo() {
		assertThat(shouldShowOverlay(ForegroundAppState.EMPTY, null, target, isAttached = true, directDebug = true)).isTrue()
	}

	@Test
	fun withoutShizuku_anAttachedVmShowsTheOverlayOverTheEditor() {
		assertThat(shouldShowOverlay(ForegroundAppState.EMPTY, editor, target, isAttached = true, directDebug = true)).isTrue()
	}

	@Test
	fun withoutShizuku_otherCoGoScreensHideTheOverlay() {
		assertThat(shouldShowOverlay(ForegroundAppState.EMPTY, otherScreen, target, isAttached = true, directDebug = true)).isFalse()
	}

	@Test
	fun withoutShizuku_noAttachedVmHidesTheOverlay() {
		assertThat(shouldShowOverlay(ForegroundAppState.EMPTY, null, target, isAttached = false, directDebug = true)).isFalse()
	}

	@Test
	fun experimentOff_anEmptyStateHidesTheOverlayAsBefore() {
		assertThat(shouldShowOverlay(ForegroundAppState.EMPTY, null, target, isAttached = true, directDebug = false)).isFalse()
		assertThat(shouldShowOverlay(ForegroundAppState.EMPTY, editor, target, isAttached = true, directDebug = false)).isFalse()
	}

	@Test
	fun withShizuku_theForegroundAppStillDecides() {
		assertThat(shouldShowOverlay(targetInFront, null, target, isAttached = false, directDebug = false)).isTrue()
		assertThat(shouldShowOverlay(launcherInFront, null, target, isAttached = true, directDebug = false)).isFalse()
	}
}
