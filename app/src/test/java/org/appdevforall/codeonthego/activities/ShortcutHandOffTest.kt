package org.appdevforall.codeonthego.activities

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.core.content.IntentCompat
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import org.appdevforall.codeonthego.api.ActionContextProvider
import org.appdevforall.codeonthego.deeplink.PendingDeepLinkOpen
import org.appdevforall.codeonthego.models.DeepLinkOpenRequest
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.ConcurrentHashMap

/**
 * The hand-off after setup (ADFA-3010): with no editor, a shortcut goes to MainActivity, moved to the
 * front without finishing the screens above it, and replaces a project switch an editor that is
 * closing still holds, so that switch does not open over the shortcut's screen. A recent project whose
 * check ends after a newer tap was handed off is not handed off at all.
 */
@RunWith(RobolectricTestRunner::class)
class ShortcutHandOffTest {
	private val pending = PendingDeepLinkOpen()
	private val closingEditor = Any()
	private var startedKoin = false
	private val recents = GatedRecents()

	@get:Rule
	val folder = TemporaryFolder()

	/** Every location is listed, but each check waits until the test opens that location's gate. */
	private class GatedRecents : RecentProjectRepository {
		private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

		fun gate(location: String): CompletableDeferred<Unit> = gates.getOrPut(location) { CompletableDeferred() }

		override suspend fun isListed(location: String): Boolean {
			gate(location).await()
			return true
		}

		override suspend fun insert(recentProject: RecentProject) = error("not used")

		override suspend fun updateLanguage(
			location: String,
			language: String,
		) = error("not used")

		override suspend fun allLocations(): Set<String> = error("not used")

		override suspend fun updateLastModified(
			location: String,
			lastModified: String,
		) = error("not used")

		override fun observeNewest(limit: Int): Flow<List<RecentProject>> = error("not used")
	}

	@Before
	fun setUp() {
		val binding =
			module {
				single { pending }
				single<RecentProjectRepository> { recents }
			}
		val existing = GlobalContext.getOrNull()
		if (existing == null) {
			startedKoin = true
			startKoin { modules(binding) }
		} else {
			existing.loadModules(listOf(binding), allowOverride = true)
		}
		mockkStatic("org.appdevforall.codeonthego.activities.SetupStateKt")
		coEvery { any<Context>().isIdeSetupComplete() } returns true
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

	// Android 9 and 10 drop REORDER_TO_FRONT when MainActivity roots the task and the new Intent
	// filterEquals the root's, so the request was lost under Preferences. Each hand-off must differ.
	@Test
	fun `each MainActivity hand-off differs from the last, so Android 9 and 10 cannot drop it`() {
		every { ActionContextProvider.hasEditorInstance() } returns false

		val first = fire()
		val second = fire()

		assertThat(first.filterEquals(second)).isFalse()
	}

	@Test
	fun `an editor hand-off carries no data`() {
		every { ActionContextProvider.hasEditorInstance() } returns true

		assertThat(fire().data).isNull()
	}

	private fun tapRecent(location: String) =
		Robolectric
			.buildActivity(
				ShortcutActivity::class.java,
				Intent(ShortcutRequest.ACTION_OPEN_RECENT).putExtra(ShortcutRequest.EXTRA_LOCATION, location),
			).create()
			.get()

	/** Opens [location]'s gate and runs the main looper until [tap]'s check has finished it. */
	private fun finishCheck(
		tap: ShortcutActivity,
		location: String,
	) {
		recents.gate(location).complete(Unit)
		val deadline = System.currentTimeMillis() + 5_000
		while (!tap.isFinishing && System.currentTimeMillis() < deadline) {
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
		assertThat(tap.isFinishing).isTrue()
	}

	@Test
	fun `a recent project whose check ends after a newer tap was handed off does not open`() {
		every { ActionContextProvider.hasEditorInstance() } returns false
		val older = folder.newFolder("older").absolutePath
		val newer = folder.newFolder("newer").absolutePath
		val olderTap = tapRecent(older)
		val newerTap = tapRecent(newer)

		finishCheck(newerTap, newer)
		val started = shadowOf(newerTap).nextStartedActivity
		assertThat(IntentCompat.getParcelableExtra(started, ShortcutRequest.EXTRA_KEY, ShortcutRequest::class.java))
			.isEqualTo(ShortcutRequest.OpenRecent(newer))

		finishCheck(olderTap, older)
		assertThat(shadowOf(olderTap).nextStartedActivity).isNull()
	}
}
