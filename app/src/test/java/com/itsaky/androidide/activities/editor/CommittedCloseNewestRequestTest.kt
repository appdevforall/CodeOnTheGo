package com.itsaky.androidide.activities.editor

import android.content.Intent
import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.app.BaseApplication
import com.itsaky.androidide.databinding.ActivityEditorBinding
import com.itsaky.androidide.databinding.ContentEditorBinding
import com.itsaky.androidide.deeplink.PendingDeepLinkOpen
import com.itsaky.androidide.models.DeepLinkOpenRequest
import com.itsaky.androidide.models.EditorIntentExtras
import com.itsaky.androidide.models.PendingFileRequest
import com.itsaky.androidide.models.ShortcutRequest
import com.itsaky.androidide.projects.IProjectManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.GlobalContext.startKoin
import org.koin.core.context.GlobalContext.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The newest request wins while an editor's confirmed close is still under way (ADFA-3010). The
 * user has confirmed a switch from A to B, so B is armed, but the editor has not finished yet
 * because its floating tabs are still being closed. A request arriving then must replace B: a
 * shortcut back to A used to be taken as "A is already open" and left B to open over it.
 *
 * Uses [SameProjectDeepLinkMidSyncTest]'s approach: a built but not created activity, with a mocked
 * binding so contentOrNull is not null, and the private state and methods reached by reflection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = CommittedCloseNewestRequestTest.TestApp::class)
class CommittedCloseNewestRequestTest {
	open class TestApp : BaseApplication()

	private val pending = PendingDeepLinkOpen()
	private var startedKoin = false
	private val projectA = "/projects/A"
	private val projectB = "/projects/B"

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
		mockkObject(IProjectManager.Companion)
		val projectManager = mockk<IProjectManager>(relaxed = true)
		every { projectManager.projectDirPath } returns projectA
		every { IProjectManager.getInstance() } returns projectManager
	}

	@After
	fun tearDown() {
		unmockkAll()
		if (startedKoin) {
			stopKoin()
			startedKoin = false
		}
	}

	/** An editor showing A that has armed a switch to B, with [committed] as its closeCommitted. */
	private fun editorSwitchingToB(committed: Boolean): Pair<EditorHandlerActivity, Any> {
		val activity = Robolectric.buildActivity(EditorHandlerActivity::class.java, Intent()).get()
		val activityBinding = mockk<ActivityEditorBinding>(relaxed = true)
		ActivityEditorBinding::class.java
			.getDeclaredField("content")
			.apply { isAccessible = true }
			.set(activityBinding, mockk<ContentEditorBinding>(relaxed = true))
		activity._binding = activityBinding
		EditorHandlerActivity::class.java
			.getDeclaredField("closeCommitted")
			.apply { isAccessible = true }
			.setBoolean(activity, committed)
		val owner =
			EditorHandlerActivity::class.java
				.getDeclaredField("handoffOwner")
				.apply { isAccessible = true }
				.get(activity)!!
		pending.arm(owner, DeepLinkOpenRequest(projectB, null, true, projectA))
		return activity to owner
	}

	private fun switchTo(
		activity: EditorHandlerActivity,
		path: String,
	) {
		EditorHandlerActivity::class.java
			.getDeclaredMethod(
				"switchToProject",
				String::class.java,
				PendingFileRequest::class.java,
				String::class.java,
				Boolean::class.javaPrimitiveType,
			).apply { isAccessible = true }
			.invoke(activity, path, null, projectA, false)
	}

	@Test
	fun `after a committed close, a request for the open project replaces the armed switch`() {
		val (activity, owner) = editorSwitchingToB(committed = true)

		switchTo(activity, projectA)

		assertThat(pending.drainArmedBy(owner)?.projectRoot).isEqualTo(projectA)
	}

	@Test
	fun `after a committed close, a request for another project replaces the armed switch`() {
		val (activity, owner) = editorSwitchingToB(committed = true)

		switchTo(activity, "/projects/C")

		assertThat(pending.drainArmedBy(owner)?.projectRoot).isEqualTo("/projects/C")
	}

	@Test
	fun `after a committed close, a screen shortcut replaces the armed switch without finishing early`() {
		val (activity, owner) = editorSwitchingToB(committed = true)

		// Protected in Kotlin, so not callable from this package directly.
		EditorHandlerActivity::class.java
			.getDeclaredMethod("onNewIntent", Intent::class.java)
			.apply { isAccessible = true }
			.invoke(activity, Intent().putExtra(ShortcutRequest.EXTRA_KEY, ShortcutRequest.CreateProject))

		assertThat(pending.drainArmedBy(owner)?.shortcut).isEqualTo(ShortcutRequest.CreateProject)
		assertThat(activity.isFinishing).isFalse()
	}

	@Test
	fun `after a committed close, a shortcut does not roll the switch's bookkeeping back`() {
		val (activity, _) = editorSwitchingToB(committed = true)

		// What onNewIntent captured when the switch to B arrived; a roll-back puts it back on the intent
		// and clears it.
		fun field(name: String) = EditorHandlerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
		field("capturedPendingFileRequestBeforeSwitch").setBoolean(activity, true)
		field("stayingProjectPathBeforeSwitch").set(activity, projectA)

		EditorHandlerActivity::class.java
			.getDeclaredMethod("onNewIntent", Intent::class.java)
			.apply { isAccessible = true }
			.invoke(activity, Intent().putExtra(ShortcutRequest.EXTRA_KEY, ShortcutRequest.CreateProject))

		assertThat(activity.intent.hasExtra(EditorIntentExtras.EXTRA_PROJECT_PATH)).isFalse()
		assertThat(field("stayingProjectPathBeforeSwitch").get(activity)).isEqualTo(projectA)
	}

	@Test
	fun `with no close committed, a request for the open project leaves things as they are`() {
		val (activity, owner) = editorSwitchingToB(committed = false)

		switchTo(activity, projectA)

		assertThat(pending.drainArmedBy(owner)?.projectRoot).isEqualTo(projectB)
	}
}
