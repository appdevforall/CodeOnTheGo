package org.appdevforall.codeonthego.shortcuts

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.actions.main.DeleteProjectAction
import org.appdevforall.codeonthego.actions.main.DocsAction
import org.appdevforall.codeonthego.utils.MainScreenActions
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RegisteredActionsTest {
	private fun action(
		id: String,
		label: String,
		where: ActionItem.Location = ActionItem.Location.EDITOR_TOOLBAR,
	): ActionItem =
		mockk(relaxed = true) {
			every { this@mockk.id } returns id
			every { this@mockk.label } returns label
			every { location } returns where
		}

	// registeredActions() blocks on the main thread, which is this test's thread, so it runs on
	// another one while the main looper is pumped here.
	private fun callRegisteredActions(): List<Pair<String, String>> {
		var result: List<Pair<String, String>>? = null
		val worker = thread { result = registeredActions() }
		while (worker.isAlive) {
			shadowOf(Looper.getMainLooper()).idle()
			worker.join(10)
		}
		return checkNotNull(result)
	}

	@Test
	fun actionsStayListedAfterTheEditorClearsThem() {
		val registry = ActionsRegistry.getInstance()
		registry.registerAction(action("test.keymap.toolbarAction", "Toolbar action"))
		SeenActions.remember(registry)

		// What EditorActivityActions does when the editor pauses.
		registry.clearActions(ActionItem.Location.EDITOR_TOOLBAR)

		assertThat(callRegisteredActions()).contains("test.keymap.toolbarAction" to "Toolbar action")
	}

	@Test
	fun mainScreenActionsStayListedAfterTheMainScreenClearsThem() {
		MainScreenActions.register(ApplicationProvider.getApplicationContext<Context>())

		// What MainActivity.onPause does.
		MainScreenActions.clear()

		assertThat(callRegisteredActions().map { it.first }).containsAtLeast(DeleteProjectAction.ID, DocsAction.ID)
	}

	@Test
	fun fileTreeActionsAreNotListed() {
		val registry = ActionsRegistry.getInstance()
		registry.registerAction(action("test.keymap.treeAction", "Tree action", ActionItem.Location.EDITOR_FILE_TREE))
		SeenActions.remember(registry)

		assertThat(callRegisteredActions().map { it.first }).doesNotContain("test.keymap.treeAction")
	}

	@Test
	fun liveActionsAreListed() {
		ActionsRegistry.getInstance().registerAction(action("test.keymap.liveAction", "Live action"))

		assertThat(callRegisteredActions()).contains("test.keymap.liveAction" to "Live action")
	}
}
