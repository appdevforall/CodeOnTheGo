package com.itsaky.androidide.utils

import android.content.DialogInterface
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.resources.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * ADFA-7374: at font scale 2.0 the close-project dialog cut its stacked button labels off, because Material's dialog
 * button style is single-line. The app's dialog themes must let the labels wrap, for both ways a dialog is built.
 */
@RunWith(RobolectricTestRunner::class)
class DialogButtonWrapTest {
	private fun activity(): AppCompatActivity {
		val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
		controller.get().setTheme(R.style.Theme_AndroidIDE)
		return controller.setup().get()
	}

	private fun assertButtonsWrap(dialog: AlertDialog) {
		for (which in listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL)) {
			val button = dialog.getButton(which)
			assertThat(button.text.toString()).isNotEmpty()
			assertThat(button.maxLines).isGreaterThan(1)
		}
	}

	private fun <T : MaterialAlertDialogBuilder> T.closeProjectButtons(): T =
		apply {
			setTitle(R.string.title_confirm_project_close)
			setPositiveButton(R.string.save_and_close, null)
			setNegativeButton(R.string.cancel_project_text, null)
			setNeutralButton(R.string.close_without_saving, null)
		}

	@Test
	fun `newMaterialDialogBuilder buttons can wrap`() {
		val dialog = DialogUtils.newMaterialDialogBuilder(activity()).closeProjectButtons().show()
		assertButtonsWrap(dialog)
	}

	@Test
	fun `a plain MaterialAlertDialogBuilder under the app theme also wraps`() {
		val dialog = MaterialAlertDialogBuilder(activity()).closeProjectButtons().show()
		assertButtonsWrap(dialog)
	}
}
