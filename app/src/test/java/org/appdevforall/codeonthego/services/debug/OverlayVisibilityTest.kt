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
	private val editor = mockk<BaseEditorActivity>(relaxed = true)
	private val otherScreen = mockk<Activity>(relaxed = true)

	@Test
	fun anAttachedVmShowsTheOverlayOutsideCoGo() {
		assertThat(shouldShowOverlay(null, cogoInFront = false, isAttached = true)).isTrue()
	}

	@Test
	fun anAttachedVmShowsTheOverlayOverTheEditor() {
		assertThat(shouldShowOverlay(editor, cogoInFront = true, isAttached = true)).isTrue()
	}

	@Test
	fun otherCoGoScreensHideTheOverlay() {
		assertThat(shouldShowOverlay(otherScreen, cogoInFront = true, isAttached = true)).isFalse()
	}

	@Test
	fun theLastCoGoScreenDoesNotHideTheOverlayWhileCoGoIsInTheBackground() {
		assertThat(shouldShowOverlay(otherScreen, cogoInFront = false, isAttached = true)).isTrue()
	}

	@Test
	fun noAttachedVmHidesTheOverlay() {
		assertThat(shouldShowOverlay(editor, cogoInFront = true, isAttached = false)).isFalse()
		assertThat(shouldShowOverlay(null, cogoInFront = false, isAttached = false)).isFalse()
	}
}
