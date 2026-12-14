package com.itsaky.androidide.floating.window

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.floating.model.DockableContent
import com.itsaky.androidide.floating.model.DockingManager
import com.itsaky.androidide.floating.model.FloatingTab
import org.appdevforall.codeonthego.floating.window.SafeWindowArea
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FloatingWindowBoundsTest {
	private val context: Context = ApplicationProvider.getApplicationContext()
	private var area = SafeWindowArea.fromDisplayAndInsets(1080, 2400, 0, 80, 0, 120)
	private var window: FloatingWindow? = null

	@After
	fun tearDown() {
		window?.dismiss()
		DockingManager.remove(CONTENT_ID)
	}

	private fun showWindow(bounds: WindowBounds = WindowBounds(100, 600, 600, 800)): FloatingWindow {
		val content =
			object : DockableContent {
				override val id = CONTENT_ID
				override val title = "Test"

				override fun onCreateView(
					context: Context,
					host: FloatingWindowHost,
				): View = View(context)
			}
		DockingManager.undock(content, bounds)
		val tab = FloatingTab(content, FloatingWindowState(bounds))
		return FloatingWindow(context, tab) { area }.also {
			window = it
			it.show()
			idle()
		}
	}

	private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))

	@Test
	fun `maximize fills exactly the area between the bars`() {
		val window = showWindow()

		window.toggleMaximize()
		idle()

		assertThat(window.currentBounds).isEqualTo(WindowBounds(0, 80, 1080, 2200))
	}

	@Test
	fun `drag past the bottom stops above the navigation bar`() {
		val window = showWindow()

		window.moveBy(0f, 5000f)

		val bounds = window.currentBounds
		assertThat(bounds.y + bounds.height).isEqualTo(2280)
	}

	@Test
	fun `resize past the bottom stops above the navigation bar`() {
		val window = showWindow()

		window.resizeBy(0f, 5000f)

		val bounds = window.currentBounds
		assertThat(bounds.y + bounds.height).isEqualTo(2280)
	}

	@Test
	fun `after rotation the window is re-fitted into the new area`() {
		val window = showWindow(WindowBounds(100, 1400, 900, 800))

		area = SafeWindowArea.fromDisplayAndInsets(2400, 1080, 0, 80, 120, 0)
		window.onViewportChanged()
		idle()

		val bounds = window.currentBounds
		assertThat(bounds.y + bounds.height).isAtMost(1080)
		assertThat(bounds.x + bounds.width).isAtMost(2280)
		assertThat(DockingManager.find(CONTENT_ID)?.state?.bounds).isEqualTo(bounds)
	}

	@Test
	fun `maximized window refills the new area after rotation`() {
		val window = showWindow()
		window.toggleMaximize()
		idle()

		area = SafeWindowArea.fromDisplayAndInsets(2400, 1080, 0, 80, 120, 0)
		window.onViewportChanged()
		idle()

		assertThat(window.currentBounds).isEqualTo(WindowBounds(0, 80, 2280, 1000))
	}

	@Test
	fun `rotating mid-restore fits the restored window into the new area`() {
		val window = showWindow(WindowBounds(100, 600, 600, 800))
		window.toggleMaximize()
		idle()

		window.toggleMaximize()
		area = landscape
		window.onViewportChanged()
		idle()

		val expected = WindowBounds(100, 280, 600, 800)
		assertThat(window.currentBounds).isEqualTo(expected)
		assertThat(DockingManager.find(CONTENT_ID)?.state?.bounds).isEqualTo(expected)
		assertThat(DockingManager.find(CONTENT_ID)?.state?.mode).isEqualTo(WindowMode.NORMAL)
	}

	@Test
	fun `rotating mid-minimize keeps the bubble in the new area`() {
		val window = showWindow()
		window.toggleMaximize()
		idle()

		window.minimize()
		area = SafeWindowArea.fromDisplayAndInsets(2400, 1080, 0, 200, 120, 0)
		window.onViewportChanged()
		idle()

		val density = context.resources.displayMetrics.density
		val bubble = WindowBounds(0, 200, (200 * density).roundToInt(), (52 * density).roundToInt())
		assertThat(window.currentBounds).isEqualTo(bubble)
		assertThat(DockingManager.find(CONTENT_ID)?.state?.mode).isEqualTo(WindowMode.MINIMIZED)
	}

	@Test
	fun `rotating during the close fade still closes the window`() {
		val window = showWindow()

		window.close()
		area = landscape
		window.onViewportChanged()
		idle()

		assertThat(DockingManager.find(CONTENT_ID)).isNull()
	}

	@Test
	fun `overlay is laid out in absolute screen coordinates and still fits the keyboard`() {
		val params = OverlayLayoutParams.create(FloatingWindowState(WindowBounds(0, 80, 10, 10)), false)

		assertThat(params.flags and WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN).isNotEqualTo(0)
		assertThat(params.fitInsetsTypes).isEqualTo(WindowInsets.Type.ime())
	}

	private companion object {
		val landscape = SafeWindowArea.fromDisplayAndInsets(2400, 1080, 0, 80, 120, 0)
		const val CONTENT_ID = "floating-window-bounds-test"
	}
}
