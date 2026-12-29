package org.appdevforall.codeonthego.fragments

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import androidx.fragment.app.FragmentActivity
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** At font scale 2.0 the closing text and the OK button covered the crash message (ADFA-7896). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CrashReportLayoutTest {
	@Test
	@Config(fontScale = 1.0f)
	fun `the message fits without scrolling at the normal font size`() {
		val root = showCrashReport()

		assertMessageClearsClosingText(root)
		assertThat(root.messageScroll().canScrollVertically(1)).isFalse()
	}

	@Test
	@Config(fontScale = 2.0f)
	fun `the message stays clear of the closing text at font scale 2`() = assertMessageClearsClosingText(showCrashReport())

	@Test
	@Config(fontScale = 2.0f)
	fun `the end of the message can be scrolled into view at font scale 2`() = assertScrollsToTheEnd(showCrashReport())

	@Test
	@Config(fontScale = 2.0f, qualifiers = "w640dp-h360dp-land-xhdpi")
	fun `the end of the message can be scrolled into view in landscape at font scale 2`() {
		val root = showCrashReport()

		assertMessageClearsClosingText(root)
		assertScrollsToTheEnd(root)
	}

	private fun showCrashReport(): View {
		val controller = Robolectric.buildActivity(FragmentActivity::class.java)
		val activity = controller.get()
		activity.setTheme(com.google.android.material.R.style.Theme_Material3_DayNight_NoActionBar)
		controller.setup()
		activity.supportFragmentManager
			.beginTransaction()
			.replace(android.R.id.content, CrashReportFragment.newInstance())
			.commitNow()
		shadowOf(Looper.getMainLooper()).idle()
		return activity.findViewById<View>(android.R.id.content).also(::saveScreenshot)
	}

	private fun assertMessageClearsClosingText(root: View) {
		val message = root.visibleBounds(R.id.crash_subtitle)
		val closingText = root.visibleBounds(R.id.tv_close_page)
		val button = root.visibleBounds(R.id.btn_okay)

		assertThat(message.height()).isGreaterThan(0)
		assertThat(message.bottom).isAtMost(closingText.top)
		assertThat(closingText.bottom).isAtMost(button.top)
	}

	private fun assertScrollsToTheEnd(root: View) {
		val scroll = root.messageScroll()
		assertThat(scroll.canScrollVertically(1)).isTrue()

		scroll.fullScroll(View.FOCUS_DOWN)
		scroll.scrollTo(0, scroll.getChildAt(0).height)

		val message = root.findViewById<View>(R.id.crash_subtitle)
		assertThat(message.bottom - scroll.scrollY).isAtMost(scroll.height)
	}

	private fun View.messageScroll(): ScrollView = findViewById(R.id.crash_message_scroll)

	private fun View.visibleBounds(id: Int): Rect = Rect().also { assertThat(findViewById<View>(id).getGlobalVisibleRect(it)).isTrue() }

	private fun saveScreenshot(root: View) {
		val dir = System.getenv("CRASH_SHOTS") ?: return
		val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
		Canvas(bitmap).apply { drawColor(-1) }.let(root::draw)
		val metrics = root.resources.configuration
		File(dir, "crash-${metrics.fontScale}-${metrics.screenWidthDp}.png").outputStream().use {
			bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
		}
	}
}
