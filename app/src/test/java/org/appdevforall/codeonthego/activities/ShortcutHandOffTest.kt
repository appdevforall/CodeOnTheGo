package org.appdevforall.codeonthego.activities

import android.content.Context
import android.content.Intent
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.appdevforall.codeonthego.api.ActionContextProvider
import org.appdevforall.codeonthego.deeplink.PendingDeepLinkOpen
import org.appdevforall.codeonthego.models.DeepLinkOpenRequest
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The hand-off after setup (ADFA-3010): with no editor, a shortcut goes to MainActivity, moved to the
 * front without finishing the screens above it, and replaces a project switch an editor that is
 * closing still holds, so that switch does not open over the shortcut's screen.
 */
@RunWith(RobolectricTestRunner::class)
class ShortcutHandOffTest {
	private val pending = PendingDeepLinkOpen()
	private val closingEditor = Any()
	private var startedKoin = false

	@Before
	fun setUp() {
		val binding = module { single { pending } }
		val existing = GlobalContext.getOrNull()
		if (existing == null) {
			startedKoin = true
			startKoin { modules(binding) }
		} else {
			existing.loadModules(listOf(binding), allowOverride = true)
		}
		mockkStatic("org.appdevforall.codeonthego.activities.SetupStateKt")
		every { any<Context>().isIdeSetupComplete() } returns true
		mockkObject(ActionContextProvider)
		every { ActionContextProvider.getLiveActivity() } returns null
		pending.arm(closingEditor, DeepLinkOpenRequest("/projects/B", null))
	}

	@After
	fun tearDown() {
		unmockkAll()
		if (startedKoin) {
			stopKoin()
			startedKoin = false
		}
	}

	private fun fire(): Intent {
		val controller = Robolectric.buildActivity(ShortcutActivity::class.java, Intent(ShortcutRequest.ACTION_CREATE_PROJECT)).create()
		return shadowOf(controller.get()).nextStartedActivity
	}

	@Test
	fun `with no editor, the shortcut reaches MainActivity and replaces a pending project switch`() {
		every { ActionContextProvider.hasEditorInstance() } returns false

		val started = fire()

		assertThat(started.component?.className).isEqualTo(MainActivity::class.java.name)
		assertThat(started.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).isNotEqualTo(0)
		assertThat(started.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP).isEqualTo(0)
		assertThat(pending.drainArmedBy(closingEditor)).isNull()
	}

	@Test
	fun `with an editor, the shortcut goes to it and leaves its pending switch for it to replace`() {
		every { ActionContextProvider.hasEditorInstance() } returns true

		val started = fire()

		assertThat(started.component?.className).isEqualTo(org.appdevforall.codeonthego.activities.editor.EditorActivityKt::class.java.name)
		assertThat(pending.drainArmedBy(closingEditor)?.projectRoot).isEqualTo("/projects/B")
	}
}
