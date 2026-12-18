package org.appdevforall.codeonthego.activities.editor

import android.content.Intent
import androidx.appcompat.app.AlertDialog
import androidx.core.content.IntentCompat
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.databinding.ActivityEditorBinding
import org.appdevforall.codeonthego.databinding.ContentEditorBinding
import org.appdevforall.codeonthego.deeplink.ConsumedRequests
import org.appdevforall.codeonthego.deeplink.PendingDeepLinkOpen
import org.appdevforall.codeonthego.models.DeepLinkOpenRequest
import org.appdevforall.codeonthego.models.EditorIntentExtras
import org.appdevforall.codeonthego.models.PendingFileRequest
import org.appdevforall.codeonthego.models.ShortcutRequest
import org.appdevforall.codeonthego.projects.IProjectManager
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
 * Also covers what a shortcut does with the open project's own file request when it supersedes a link
 * still resolving, which had captured that request: applied or kept for the project, dropped once the
 * project has synced if the shortcut leaves it.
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
	private val projectManager = mockk<IProjectManager>(relaxed = true)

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

	private fun field(name: String) = EditorHandlerActivity::class.java.getDeclaredField(name).apply { isAccessible = true }

	private fun deliver(
		activity: EditorHandlerActivity,
		request: ShortcutRequest,
	) {
		// Protected in Kotlin, so not callable from this package directly.
		EditorHandlerActivity::class.java
			.getDeclaredMethod("onNewIntent", Intent::class.java)
			.apply { isAccessible = true }
			.invoke(activity, Intent().putExtra(ShortcutRequest.EXTRA_KEY, request))
	}

	/**
	 * An editor showing A with the close dialog up for a switch to B: what onNewIntent captured and
	 * confirmProjectClose set when the switch arrived. [answered] is a "Save and close" still saving.
	 * [captured] is a switch that arrived as a link, which captures the staying project; a shortcut's
	 * switch captures nothing. [plainClose] is the dialog of a plain close (no callback) with a deep
	 * link to B still resolving under it, which captured the staying project.
	 */
	private fun editorAskingToSwitchToB(
		answered: Boolean,
		captured: Boolean = true,
		plainClose: Boolean = false,
	): Triple<EditorHandlerActivity, Any, AlertDialog> {
		val (activity, owner) = editorSwitchingToB(committed = false)
		pending.drainArmedBy(owner)
		val dialog = mockk<AlertDialog>(relaxed = true)
		every { dialog.isShowing } returns true
		field("activeProjectCloseDialog").set(activity, dialog)
		field("confirmCloseInProgress").setBoolean(activity, true)
		field("closeDialogAnswered").setBoolean(activity, answered)
		if (captured) {
			field("capturedPendingFileRequestBeforeSwitch").setBoolean(activity, true)
			field("stayingProjectPathBeforeSwitch").set(activity, projectA)
		}
		val armB: () -> Unit = { pending.arm(owner, DeepLinkOpenRequest(projectB, null, true, projectA)) }
		field("pendingCloseCallback").set(activity, if (plainClose) null else armB)
		return Triple(activity, owner, dialog)
	}

	@Test
	fun `with the close dialog up, a shortcut for the open project declines the switch and closes the dialog`() {
		val (activity, owner, dialog) = editorAskingToSwitchToB(answered = false)

		deliver(activity, ShortcutRequest.OpenRecent(projectA))

		verify { dialog.dismiss() }
		assertThat(field("activeProjectCloseDialog").get(activity)).isNull()
		assertThat(field("pendingCloseCallback").get(activity)).isNull()
		assertThat(field("confirmCloseInProgress").getBoolean(activity)).isFalse()
		assertThat(pending.drainArmedBy(owner)).isNull()
		assertThat(activity.intent.getStringExtra(EditorIntentExtras.EXTRA_PROJECT_PATH)).isEqualTo(projectA)
	}

	@Test
	fun `with the close dialog up for a shortcut's switch, a shortcut for the open project declines it and leaves the intent alone`() {
		val (activity, owner, dialog) = editorAskingToSwitchToB(answered = false, captured = false)

		deliver(activity, ShortcutRequest.OpenRecent(projectA))

		verify { dialog.dismiss() }
		assertThat(field("pendingCloseCallback").get(activity)).isNull()
		assertThat(pending.drainArmedBy(owner)).isNull()
		assertThat(activity.intent.hasExtra(EditorIntentExtras.EXTRA_PROJECT_PATH)).isFalse()
	}

	@Test
	@Suppress("UNCHECKED_CAST")
	fun `with the close dialog up, a shortcut for another project replaces the switch and keeps the dialog`() {
		val (activity, owner, dialog) = editorAskingToSwitchToB(answered = false)

		deliver(activity, ShortcutRequest.OpenRecent("/projects/C"))

		verify(exactly = 0) { dialog.dismiss() }
		(field("pendingCloseCallback").get(activity) as () -> Unit).invoke()
		assertThat(pending.drainArmedBy(owner)?.projectRoot).isEqualTo("/projects/C")
	}

	@Test
	fun `while Save and close is saving, a shortcut for the open project leaves the close alone`() {
		val (activity, _, dialog) = editorAskingToSwitchToB(answered = true)

		deliver(activity, ShortcutRequest.OpenRecent(projectA))

		verify(exactly = 0) { dialog.dismiss() }
		assertThat(field("pendingCloseCallback").get(activity)).isNotNull()
		assertThat(field("confirmCloseInProgress").getBoolean(activity)).isTrue()
	}

	@Test
	fun `with a plain close dialog up, a shortcut for the open project restores what a resolving link captured`() {
		// A still syncing, so the restored request stays armed for postProjectInit.
		every { projectManager.workspace } returns null
		val (activity, _, dialog) = editorAskingToSwitchToB(answered = false, plainClose = true)
		// A's own file request, waiting for its sync, which the link captured before replacing the intent.
		val stayingRequest = PendingFileRequest("src/A.kt", "3", null)
		field("pendingFileRequestBeforeSwitch").set(activity, stayingRequest)

		deliver(activity, ShortcutRequest.OpenRecent(projectA))

		verify { dialog.dismiss() }
		assertThat(activity.intent.getStringExtra(EditorIntentExtras.EXTRA_PROJECT_PATH)).isEqualTo(projectA)
		assertThat(
			IntentCompat.getParcelableExtra(activity.intent, PendingFileRequest.EXTRA_KEY, PendingFileRequest::class.java),
		).isEqualTo(stayingRequest)
		assertThat(field("capturedPendingFileRequestBeforeSwitch").getBoolean(activity)).isFalse()
	}

	private fun armedRequest(activity: EditorHandlerActivity) =
		IntentCompat.getParcelableExtra(activity.intent, PendingFileRequest.EXTRA_KEY, PendingFileRequest::class.java)

	/** The file requests the editor has acted on (BaseEditorActivity's, protected). */
	private fun consumed(activity: EditorHandlerActivity): List<*> {
		val requests =
			BaseEditorActivity::class.java
				.getDeclaredField("consumedFileRequests")
				.apply { isAccessible = true }
				.get(activity) as ConsumedRequests<*>
		return requests.toSavedList()
	}

	@Test
	fun `a restored file request is applied at once when the open project's sync already finished`() {
		every { projectManager.workspace } returns mockk(relaxed = true)
		val (activity, _, _) = editorAskingToSwitchToB(answered = false, plainClose = true)
		val stayingRequest = PendingFileRequest("src/A.kt", "3", null)
		field("pendingFileRequestBeforeSwitch").set(activity, stayingRequest)

		deliver(activity, ShortcutRequest.OpenRecent(projectA))

		// Applied and drained: left armed, it would wait for a sync that already happened and replay on
		// a later, unrelated one.
		assertThat(armedRequest(activity)).isNull()
		assertThat(consumed(activity)).contains(stayingRequest)
	}

	@Test
	fun `declining a switch with the project ready applies the staying project's restored file request`() {
		every { projectManager.workspace } returns mockk(relaxed = true)
		val (activity, _, _) = editorAskingToSwitchToB(answered = false)
		val stayingRequest = PendingFileRequest("src/A.kt", "3", null)
		field("pendingFileRequestBeforeSwitch").set(activity, stayingRequest)

		deliver(activity, ShortcutRequest.OpenRecent(projectA))

		assertThat(armedRequest(activity)).isNull()
		assertThat(consumed(activity)).contains(stayingRequest)
	}

	/**
	 * An editor showing A with no close dialog up, and a link to B still resolving that captured A's own
	 * file request when it replaced the intent. [withViews] false is an editor whose views are gone, so a
	 * shortcut that leaves A hands off at once instead of showing the close dialog.
	 */
	private fun editorWithLinkResolving(
		stayingRequest: PendingFileRequest,
		withViews: Boolean = true,
	): EditorHandlerActivity {
		val (activity, owner) = editorSwitchingToB(committed = false)
		pending.drainArmedBy(owner)
		if (!withViews) activity._binding = null
		field("capturedPendingFileRequestBeforeSwitch").setBoolean(activity, true)
		field("stayingProjectPathBeforeSwitch").set(activity, projectA)
		field("pendingFileRequestBeforeSwitch").set(activity, stayingRequest)
		return activity
	}

	@Test
	fun `with no close dialog, a shortcut for the open project applies the request a resolving link captured`() {
		every { projectManager.workspace } returns mockk(relaxed = true)
		val stayingRequest = PendingFileRequest("src/A.kt", "3", null)
		val activity = editorWithLinkResolving(stayingRequest)

		deliver(activity, ShortcutRequest.OpenRecent(projectA))

		// Applied and drained: left armed, it would wait for a sync that already happened and replay on
		// a later, unrelated one.
		assertThat(armedRequest(activity)).isNull()
		assertThat(consumed(activity)).contains(stayingRequest)
	}

	@Test
	fun `with no close dialog and the open project still syncing, a shortcut for it leaves that request armed`() {
		every { projectManager.workspace } returns null
		val stayingRequest = PendingFileRequest("src/A.kt", "3", null)
		val activity = editorWithLinkResolving(stayingRequest)

		deliver(activity, ShortcutRequest.OpenRecent(projectA))

		assertThat(armedRequest(activity)).isEqualTo(stayingRequest)
		assertThat(consumed(activity)).doesNotContain(stayingRequest)
	}

	@Test
	fun `a shortcut that leaves a synced project drops the request a resolving link captured`() {
		every { projectManager.workspace } returns mockk(relaxed = true)
		for (leaving in listOf(ShortcutRequest.CreateProject, ShortcutRequest.OpenProjectList, ShortcutRequest.OpenRecent("/projects/C"))) {
			val stayingRequest = PendingFileRequest("src/A.kt", "3", null)
			val activity = editorWithLinkResolving(stayingRequest, withViews = false)

			deliver(activity, leaving)

			assertThat(armedRequest(activity)).isNull()
			assertThat(consumed(activity)).contains(stayingRequest)
		}
	}

	@Test
	fun `a shortcut that leaves a project still syncing keeps the request a resolving link captured`() {
		every { projectManager.workspace } returns null
		for (leaving in listOf(ShortcutRequest.CreateProject, ShortcutRequest.OpenProjectList, ShortcutRequest.OpenRecent("/projects/C"))) {
			val stayingRequest = PendingFileRequest("src/A.kt", "3", null)
			val activity = editorWithLinkResolving(stayingRequest, withViews = false)

			deliver(activity, leaving)

			// postProjectInit applies it if the user stays in A.
			assertThat(armedRequest(activity)).isEqualTo(stayingRequest)
		}
	}
}
