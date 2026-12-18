package org.appdevforall.codeonthego.utils

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.view.ContextThemeWrapper
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Before deleting projects the IDE names each one, so a stray tap can't delete the wrong
 * project unnoticed (ADFA-6317).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class DeleteProjectsDialogTest {
	private lateinit var context: Context

	@Before
	fun setUp() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		context = ContextThemeWrapper(activity, R.style.Theme_AndroidIDE_Material3)
	}

	@Test
	fun givenTwoSelectedProjects_whenAskingToDeleteThem_thenTheMessageNamesExactlyThoseTwo() {
		val message = deleteProjectsMessage(context.resources, listOf("WeatherNow", "TodoList"))

		assertThat(message.lines())
			.containsExactly(
				"Delete these 2 projects? This can't be undone.",
				"",
				"• WeatherNow",
				"• TodoList",
			).inOrder()
	}

	@Test
	fun givenOneProject_whenAskingToDeleteIt_thenTheMessageNamesIt() {
		val message = deleteProjectsMessage(context.resources, listOf("WeatherNow"))

		assertThat(message.lines())
			.containsExactly(
				"Delete this project? This can't be undone.",
				"",
				"• WeatherNow",
			).inOrder()
	}

	@Test
	fun givenTheDeleteDialog_whenTappingCancel_thenNothingIsDeleted() {
		var deletes = 0
		val dialog = deleteProjectsDialog(context, listOf("WeatherNow")) { deletes++ }.show()

		val cancel = dialog.getButton(DialogInterface.BUTTON_NEGATIVE)
		assertThat(cancel.text.toString()).isEqualTo("Cancel")
		cancel.performClick()
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(deletes).isEqualTo(0)
		assertThat(dialog.isShowing).isFalse()
	}

	@Test
	fun givenTheDeleteDialog_whenTappingDelete_thenTheProjectsAreDeletedOnce() {
		var deletes = 0
		val dialog = deleteProjectsDialog(context, listOf("WeatherNow")) { deletes++ }.show()

		val delete = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
		assertThat(delete.text.toString()).isEqualTo("Delete")
		delete.performClick()
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(deletes).isEqualTo(1)
	}
}
