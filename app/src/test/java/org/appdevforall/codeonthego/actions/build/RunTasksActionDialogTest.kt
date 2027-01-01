package org.appdevforall.codeonthego.actions.build

import android.os.Bundle
import android.os.Looper
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.fragments.RunTasksDialogFragment
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.quickbuild.FakeBuildService
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * ADFA-7592: `execAction` runs on a background thread and `postExec` shows the dialog later on the
 * main thread, so a second tap or the editor closing can land between the two.
 *
 * The action casts its context to [EditorHandlerActivity], which is too heavy to start here. A mock
 * stands in for it and answers from a real [FragmentActivity], so the fragment manager is real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = RunTasksActionDialogTest.TestApp::class)
class RunTasksActionDialogTest {
	open class TestApp : BaseApplication()

	private lateinit var controller: ActivityController<FragmentActivity>
	private lateinit var data: ActionData
	private lateinit var action: RunTasksAction

	@Before
	fun setUp() {
		controller = Robolectric.buildActivity(FragmentActivity::class.java)
		val host = controller.get()
		host.setTheme(R.style.Theme_AndroidIDE)
		controller.setup()

		val editor = mockk<EditorHandlerActivity>(relaxed = true)
		every { editor.supportFragmentManager } answers { host.supportFragmentManager }
		every { editor.isFinishing } answers { host.isFinishing }
		every { editor.isDestroyed } answers { host.isDestroyed }
		data = ActionData.create(editor)
		action = newAction()

		Lookup.getDefault().update(
			BuildService.KEY_BUILD_SERVICE,
			FakeBuildService(busyAtRead = { false }, userVisible = false),
		)
	}

	@After
	fun tearDown() {
		Lookup.getDefault().unregister(BuildService.KEY_BUILD_SERVICE)
	}

	private fun newAction() = RunTasksAction(ApplicationProvider.getApplicationContext(), 0)

	private fun exec(action: RunTasksAction = this.action): Any = runBlocking { action.execAction(data) }

	private fun idle() = shadowOf(Looper.getMainLooper()).idle()

	private fun dialogs(): List<RunTasksDialogFragment> =
		controller
			.get()
			.supportFragmentManager
			.fragments
			.filterIsInstance<RunTasksDialogFragment>()

	@Test
	fun `a second tap before the first dialog is attached opens one dialog`() {
		val first = exec()
		val second = exec()

		action.postExec(data, first)
		action.postExec(data, second)
		idle()

		assertThat(dialogs()).containsExactly(first)
	}

	@Test
	fun `a re-registered action does not open a second dialog`() {
		val replacement = newAction()
		val first = exec()
		val second = exec(replacement)

		action.postExec(data, first)
		replacement.postExec(data, second)
		idle()

		assertThat(dialogs()).containsExactly(first)
	}

	@Test
	fun `an editor destroyed before the dialog is shown opens nothing`() {
		val result = exec()
		controller.pause().stop().destroy()

		action.postExec(data, result)
		idle()

		assertThat(dialogs()).isEmpty()
	}

	@Test
	fun `an editor that is finishing opens nothing`() {
		val result = exec()
		controller.get().finish()

		action.postExec(data, result)
		idle()

		assertThat(dialogs()).isEmpty()
	}

	@Test
	fun `an editor whose state is already saved opens nothing`() {
		val result = exec()
		controller.pause().stop().saveInstanceState(Bundle())

		action.postExec(data, result)
		idle()

		assertThat(dialogs()).isEmpty()
	}

	@Test
	fun `the dialog opens and opens again after it was closed`() {
		val first = exec() as RunTasksDialogFragment
		action.postExec(data, first)
		idle()
		assertThat(first.dialog?.isShowing).isTrue()

		first.dismiss()
		idle()
		assertThat(dialogs()).isEmpty()

		val second = exec() as RunTasksDialogFragment
		action.postExec(data, second)
		idle()
		assertThat(dialogs()).containsExactly(second)
		assertThat(second.dialog?.isShowing).isTrue()
	}

	@Test
	fun `destroying the action closes the open dialog`() {
		action.postExec(data, exec())
		idle()
		assertThat(dialogs()).hasSize(1)

		action.destroy()
		idle()

		assertThat(dialogs()).isEmpty()
	}
}
