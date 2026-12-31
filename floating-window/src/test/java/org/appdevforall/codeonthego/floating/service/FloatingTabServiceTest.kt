package org.appdevforall.codeonthego.floating.service

import android.content.Context
import android.view.View
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.floating.model.DockableContent
import org.appdevforall.codeonthego.floating.model.DockingManager
import org.appdevforall.codeonthego.floating.window.FloatingWindowHost
import org.appdevforall.codeonthego.floating.window.WindowBounds
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class FloatingTabServiceTest {
	private val content = FakeContent()

	@After
	fun tearDown() {
		DockingManager.remove(content.id)
	}

	/** ADFA-6249: on Android 11 (30), the window's context could not be made, so the tab closed. */
	@Test
	@Config(sdk = [30, 33])
	fun `an undocked tab gets a window`() {
		val service = Robolectric.buildService(FloatingTabService::class.java).create()
		try {
			DockingManager.undock(content, WindowBounds(0, 0, 600, 400))

			assertThat(content.viewsCreated).isEqualTo(1)
			assertThat(DockingManager.isFloating(content.id)).isTrue()
		} finally {
			service.destroy()
		}
	}

	private class FakeContent : DockableContent {
		var viewsCreated = 0

		override val id = "tab"
		override val title = "Tab"

		override fun onCreateView(
			context: Context,
			host: FloatingWindowHost,
		): View {
			viewsCreated++
			return View(context)
		}
	}
}
