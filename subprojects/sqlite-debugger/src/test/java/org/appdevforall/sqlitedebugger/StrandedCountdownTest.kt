package org.appdevforall.sqlitedebugger

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class StrandedCountdownTest {
	private class Warning(
		private val fails: Boolean = false,
	) : CountdownWarning {
		val calls = mutableListOf<String>()

		override fun prepare(seconds: Int) {
			calls += "prepare $seconds"
		}

		override fun show(secondsLeft: Int) {
			calls += "$secondsLeft"
			if (fails) throw OutOfMemoryError("test")
		}

		override fun hide() {
			calls += "hide"
		}
	}

	private val looper = shadowOf(Looper.getMainLooper())
	private val handler = Handler(Looper.getMainLooper())
	private val killed = CountDownLatch(1)
	private val crash = StrandedCrash(kill = { killed.countDown() }, killAfterMs = 0)

	private fun seconds(count: Long) = looper.idleFor(count, TimeUnit.SECONDS)

	/** Runs the main looper until the countdown throws; Robolectric rethrows what a message threw. */
	private fun crashNote(): String {
		val thrown = assertThrows(Throwable::class.java) { seconds(1) }
		return generateSequence(thrown) { it.cause }.filterIsInstance<CodeOnTheGoClosedError>().first().message!!
	}

	@Test
	fun `counts down each second, then crashes with a note and kills the process`() {
		val warning = Warning()
		val countdown = StrandedCountdown(handler, warning, crash)
		countdown.prepare()
		countdown.onStranded(true)

		seconds(29)
		assertThat(warning.calls).isEqualTo(listOf("prepare 30") + (30 downTo 1).map { "$it" })
		assertThat(killed.count).isEqualTo(1)

		assertThat(crashNote()).contains("Code on the Go closed")
		assertThat(killed.await(10, TimeUnit.SECONDS)).isTrue()
	}

	@Test
	fun `ends when the app is no longer stranded, and starts again at 30`() {
		val warning = Warning()
		val countdown = StrandedCountdown(handler, warning, crash)
		countdown.onStranded(true)
		seconds(2)

		countdown.onStranded(false)
		seconds(60)
		countdown.onStranded(true)
		seconds(1)

		assertThat(warning.calls).containsExactly("30", "29", "28", "hide", "30", "29").inOrder()
	}

	@Test
	fun `a warning that cannot be shown does not end the countdown`() {
		val countdown = StrandedCountdown(handler, Warning(fails = true), crash)
		countdown.onStranded(true)
		seconds(29)

		assertThat(crashNote()).contains("Code on the Go closed")
	}

	@Test
	fun `the window is over the activity on the screen, and gone when hidden`() {
		val screens = AppScreens()
		val window = CountdownWindow(ApplicationProvider.getApplicationContext(), screens)
		window.prepare(30)
		// No activity: nothing to show it over, and no failure.
		window.show(30)
		val shown = Robolectric.buildActivity(Activity::class.java).setup().get()
		screens.onActivityCreated(shown, null)
		// Created, with no window on the screen yet.
		screens.onActivityCreated(Robolectric.buildActivity(Activity::class.java).create().get(), null)

		window.show(29)

		assertThat(texts(shown)).hasSize(1)
		assertThat(texts(shown).single()).contains("29 s")
		window.show(28)
		assertThat(texts(shown).single()).contains("28 s")

		window.hide()
		assertThat(texts(shown)).isEmpty()
	}

	@Test
	fun `the window follows a font size that changes after it was prepared`() {
		val screens = AppScreens()
		val window = CountdownWindow(ApplicationProvider.getApplicationContext(), screens)
		window.prepare(30)
		val before = Robolectric.buildActivity(Activity::class.java).setup().get()
		screens.onActivityCreated(before, null)
		window.show(30)
		val normal = views(before).single().textSize
		window.hide()

		RuntimeEnvironment.setFontScale(2f)
		val after = Robolectric.buildActivity(Activity::class.java).setup().get()
		screens.onActivityCreated(after, null)
		window.show(29)

		assertThat(views(after).single().textSize).isGreaterThan(normal * 1.5f)
		assertThat(views(after).single().layoutParams.width).isEqualTo(ViewGroup.LayoutParams.MATCH_PARENT)
	}

	@Test
	fun `a window that Android took away with its activity can be hidden and shown again`() {
		val screens = AppScreens()
		val window = CountdownWindow(ApplicationProvider.getApplicationContext(), screens)
		window.prepare(30)
		val turned = Robolectric.buildActivity(Activity::class.java).setup().get()
		screens.onActivityCreated(turned, null)
		window.show(30)
		turned.windowManager.removeViewImmediate(views(turned).single())
		screens.onActivityDestroyed(turned)
		val next = Robolectric.buildActivity(Activity::class.java).setup().get()
		screens.onActivityCreated(next, null)

		window.show(29)

		assertThat(texts(next).single()).contains("29 s")
	}

	private fun texts(activity: Activity): List<String> = views(activity).map { it.text.toString() }

	private fun views(activity: Activity): List<TextView> {
		val views: List<View> = (shadowOf(activity.windowManager) as ShadowWindowManagerImpl).views
		return views.filterIsInstance<TextView>()
	}
}
