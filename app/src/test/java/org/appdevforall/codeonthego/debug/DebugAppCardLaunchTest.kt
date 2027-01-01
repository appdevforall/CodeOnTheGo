package org.appdevforall.codeonthego.debug

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.lsp.java.debug.JdwpOptions
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast

/** The Debug app card and the launch that waits for it (ADFA-7162). */
@RunWith(RobolectricTestRunner::class)
class DebugAppCardLaunchTest {
	private val app = ApplicationProvider.getApplicationContext<Application>()
	private val scope = CoroutineScope(Dispatchers.Main.immediate)
	private val packages =
		mockk<PackageManager>(relaxed = true) {
			every { getLaunchIntentForPackage(any()) } returns Intent(Intent.ACTION_MAIN)
		}
	private val context =
		object : ContextWrapper(app) {
			override fun getPackageManager() = packages

			override fun getApplicationContext(): Context = app
		}
	private val current = DebugLauncher::class.java.getDeclaredField("current").apply { isAccessible = true }

	@After
	fun tearDown() {
		runBlocking { DebugAppCard.dismiss() }
		scope.cancel()
		// The launcher outlives this test: a launch left here would refuse the app or the launch of a later test.
		assertThat(await { !DebugLauncher.isLaunching }).isTrue()
		current.set(null, null)
		unmockkAll()
	}

	@Test
	fun `the card is finishing by the time its launch goes on`() {
		var finishing: Boolean? = null
		var card: DebugAppActivity? = null
		scope.launch {
			DebugAppCard.ask(context, "com.example")
			finishing = card?.isFinishing
		}
		val controller = Robolectric.buildActivity(DebugAppActivity::class.java, nextCard()).setup()
		card = controller.get()

		card.findViewById<View>(R.id.debugNow).performClick()
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(finishing).isTrue()
		controller.destroy()
	}

	@Test
	fun `a card closes when another launch went on without it, but not when that launch asks again`() {
		for (askAgain in listOf(true, false)) {
			scope.launch { DebugAppCard.ask(context, "com.example") }
			val controller = Robolectric.buildActivity(DebugAppActivity::class.java, nextCard()).setup()
			runBlocking { DebugAppCard.dismiss() }

			controller.pause()
			if (askAgain) {
				scope.launch { DebugAppCard.ask(context, "com.example") }
				controller.newIntent(nextCard())
			}
			controller.resume()

			assertThat(controller.get().isFinishing).isEqualTo(!askAgain)
			controller.pause().stop().destroy()
		}
	}

	@Test
	fun `a launch whose card nobody answers does not block the next one`() {
		val first = launchUntilCard()
		assertThat(DebugLauncher.isLaunching).isFalse()

		val second = launchUntilCard()

		assertThat(await { first.isCompleted }).isTrue()
		assertThat(runBlocking { first.await() }).isFalse()
		assertThat(second.isCompleted).isFalse()
	}

	@Test
	fun `a launch that breaks says so, and the next one can run`() {
		val broken =
			object : ContextWrapper(app) {
				override fun getSystemService(name: String): Any? {
					check(name != ACTIVITY_SERVICE) { "broken" }
					return super.getSystemService(name)
				}

				override fun getApplicationContext(): Context = this
			}
		val caller =
			object : ContextWrapper(app) {
				override fun getPackageManager() = packages

				override fun getApplicationContext(): Context = broken
			}
		mockkObject(DebugAppCard)
		every { DebugAppCard.shouldShow(any(), any()) } returns false

		val launch = scope.async { DebugLauncher.launch(caller, "com.example") }

		assertThat(await { launch.isCompleted }).isTrue()
		assertThat(runBlocking { launch.await() }).isFalse()
		assertThat(ShadowToast.getTextOfLatestToast()).contains("could not reach the app")
		assertThat(DebugLauncher.isLaunching).isFalse()
	}

	@Test
	fun `a launch that fails early leaves the debugged app alone, and a session that has ended forgets its app`() {
		mockkObject(DebugAppCard, TargetRuntimeMessages)
		every { DebugAppCard.shouldShow(any(), any()) } returns false
		val session = mockk<DebugSession>(relaxed = true)
		current.set(null, session)
		for ((state, times) in listOf(DebugSession.State.ATTACHED to 0, DebugSession.State.ENDED to 1)) {
			every { session.state } returns state
			// The app is not installed here, so the launch fails before it touches the session.
			val launch = scope.async { DebugLauncher.launch(context, "com.example") }
			assertThat(await { launch.isCompleted }).isTrue()
			verify(exactly = times) { TargetRuntimeMessages.forgetApp() }
		}
		verify(exactly = 0) { session.end() }
	}

	@Test
	fun `the app starts without the screens it had before`() {
		mockkObject(DebugAppCard, TargetRuntimeMessages, JdwpOptions)
		every { DebugAppCard.shouldShow(any(), any()) } returns false
		every { JdwpOptions.activeJdwpPort() } returns 1
		coEvery { TargetRuntimeMessages.exitApp(any(), any()) } returns DebugSession.EndReply.GONE
		val runtime =
			ProviderInfo().apply {
				name = "Runtime"
				packageName = "com.example"
				authority = "com.example.cotg-target-runtime"
				applicationInfo = ApplicationInfo().apply { packageName = "com.example" }
			}
		shadowOf(app.packageManager).addOrUpdateProvider(runtime)

		scope.async { DebugLauncher.launch(context, "com.example") }

		assertThat(await { shadowOf(app).peekNextStartedActivity() != null }).isTrue()
		val flags = shadowOf(app).nextStartedActivity.flags
		assertThat(flags and Intent.FLAG_ACTIVITY_CLEAR_TASK).isNotEqualTo(0)
		assertThat(flags and Intent.FLAG_ACTIVITY_NEW_TASK).isNotEqualTo(0)
	}

	@Test
	fun `the card and each control on it answer a long press with help`() {
		val card = Intent(app, DebugAppActivity::class.java).putExtra(DebugAppActivity.EXTRA_PACKAGE, "com.example")
		val controller = Robolectric.buildActivity(DebugAppActivity::class.java, card).setup()

		// Not the help itself: TooltipManager reads the documentation database of a device.
		for (id in listOf(R.id.card, R.id.dontAsk, R.id.openSettings, R.id.debugNow, R.id.cancel)) {
			val view = controller.get().findViewById<View>(id)
			assertWithMessage(app.resources.getResourceEntryName(id)).that(view.isLongClickable).isTrue()
		}
		controller.destroy()
	}

	@Test
	fun `Debug now on a card that no launch waits for says what to do`() {
		// As Android restores it after CoGo's process was killed while Settings was in front.
		val restored = Intent(app, DebugAppActivity::class.java).putExtra(DebugAppActivity.EXTRA_PACKAGE, "com.example")
		val controller = Robolectric.buildActivity(DebugAppActivity::class.java, restored).setup()

		controller.get().findViewById<View>(R.id.cancel).performClick()
		assertThat(ShadowToast.getLatestToast()).isNull()

		controller.get().findViewById<View>(R.id.debugNow).performClick()
		assertThat(ShadowToast.getTextOfLatestToast()).contains("tap Debug")
		// The place of the icon.
		assertThat(ShadowToast.getTextOfLatestToast()).doesNotContain("^1")
		controller.destroy()
	}

	private fun launchUntilCard(): Deferred<Boolean> {
		val launch = scope.async { DebugLauncher.launch(context, "com.example") }
		assertThat(await { shadowOf(app).peekNextStartedActivity() != null }).isTrue()
		nextCard()
		return launch
	}

	private fun nextCard(): Intent {
		val intent = shadowOf(app).nextStartedActivity
		assertThat(intent.component?.className).isEqualTo(DebugAppActivity::class.java.name)
		return intent
	}

	private fun await(condition: () -> Boolean): Boolean {
		val deadline = System.nanoTime() + 5_000_000_000
		while (!condition() && System.nanoTime() < deadline) {
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
		return condition()
	}
}
