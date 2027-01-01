package org.appdevforall.sqlitedebugger

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.sqlitedebugger.engine.ConditionNotice
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class ConditionNoticesTest {
	private val calls = mutableListOf<String>()
	private val looper = shadowOf(Looper.getMainLooper())
	private val notices =
		ConditionNotices(
			Handler(Looper.getMainLooper()),
			object : NoticeView {
				override fun show(notice: ConditionNotice) {
					calls += "${notice.breakpointId} ${notice.stuck}"
				}

				override fun hide() {
					calls += "hide"
				}
			},
		)

	private fun seconds(count: Long) = looper.idleFor(count, TimeUnit.SECONDS)

	@Test
	fun `a condition that ended is shown for a while, one that did not until it ends`() {
		notices(ConditionNotice(11, 1, 1000, "main", false))
		seconds(5)
		assertThat(calls).containsExactly("1 false")
		seconds(6)
		assertThat(calls).containsExactly("1 false", "hide").inOrder()

		calls.clear()
		notices(ConditionNotice(12, 2, 1000, "main", true, "Names.f(F.kt:4)"))
		notices(ConditionNotice(11, 1, 1000, "main", false))
		seconds(60)
		assertThat(calls).containsExactly("2 true", "2 true")
		notices(ConditionNotice(12, 2, 1000, "main", false))
		seconds(11)
		assertThat(calls).containsExactly("2 true", "2 true", "2 false", "hide").inOrder()
	}

	@Test
	fun `a wait for the network comes with advice`() {
		notices(ConditionNotice(1, 5, 1000, "t", true, null, network = true))
		assertThat(notices.take().single()).contains("a connect and a read timeout")
		notices(ConditionNotice(2, 5, 1000, "t", true))
		assertThat(notices.take().single()).doesNotContain("timeout")
	}

	@Test
	fun `the window stays until the last thread goes on`() {
		for (run in 1L..2L) notices(ConditionNotice(run, 5, 1000, "t", true))
		notices(ConditionNotice(1, 5, 1000, "t", false))
		seconds(60)
		assertThat(calls.last()).isEqualTo("5 true")
		notices(ConditionNotice(2, 5, 1000, "t", false))
		seconds(11)
		assertThat(calls.last()).isEqualTo("hide")
	}

	@Test
	fun `one that the user turned off is hidden as it ends`() {
		notices(ConditionNotice(12, 2, 0, "main", true))
		notices(ConditionNotice(12, 2, 0, "main", false))
		seconds(0)
		assertThat(calls).containsExactly("2 true", "hide").inOrder()
		assertThat(notices.take()).hasSize(1)
	}

	@Test
	fun `a client is told once`() {
		notices(ConditionNotice(12, 2, 1000, "main", true, "Names.f(F.kt:4)"))
		notices(ConditionNotice(11, 1, 1000, "main", false))
		val (stuck, ended) = notices.take()
		assertThat(stuck).contains("main waits for it, at Names.f(F.kt:4). The breakpoint is off now.")
		assertThat(ended).contains("breakpoint 1 took longer than 1000 ms")
		assertThat(notices.take()).isEmpty()
	}

	@Test
	fun `the window shows over the app's screen`() {
		val screens = AppScreens()
		val window = NoticeWindow(ApplicationProvider.getApplicationContext(), screens)
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		screens.onActivityCreated(activity, null)

		fun texts() =
			(shadowOf(activity.windowManager) as ShadowWindowManagerImpl)
				.views
				.filterIsInstance<TextView>()
				.map { it.text.toString() }
		window.show(ConditionNotice(12, 2, 1000, "main", true, "Names.f(F.kt:4)"))
		assertThat(texts().single()).contains("SQL breakpoint 2 does not end, and the app waits at Names.f(F.kt:4).")
		window.show(ConditionNotice(12, 2, 1000, "main", false))
		assertThat(texts()).containsExactly("SQL breakpoint 2 was turned off: its condition took longer than 1000 ms.")
		window.hide()
		assertThat(texts()).isEmpty()
	}
}
