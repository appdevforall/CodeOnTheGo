package org.appdevforall.codeonthego.utils

import android.content.Context
import android.content.DialogInterface
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import com.google.android.material.R as MaterialR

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
			assertThat(button.ellipsize).isNull()
		}
	}

	/** The style's minWidth and start/left margins, in pixels; -1 where the style sets none. */
	private fun sizes(
		context: Context,
		styleRes: Int,
	): Map<String, Int> {
		val attrs =
			mapOf(
				"minWidth" to android.R.attr.minWidth,
				"layout_marginStart" to android.R.attr.layout_marginStart,
				"layout_marginLeft" to android.R.attr.layout_marginLeft,
			)
		val sorted = attrs.values.sorted().toIntArray()
		val values = context.obtainStyledAttributes(styleRes, sorted)
		try {
			return attrs.mapValues { (_, attr) -> values.getDimensionPixelSize(sorted.indexOf(attr), -1) }
		} finally {
			values.recycle()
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

	// The app's styles copy Material's private dimens; this catches a Material upgrade that changes them.
	@Test
	fun `the copied sizes match Material's dialog button styles`() {
		val context = activity()
		val dialog = sizes(context, R.style.Widget_AndroidIDE_Button_TextButton_Dialog)
		val flush = sizes(context, R.style.Widget_AndroidIDE_Button_TextButton_Dialog_Flush)
		assertThat(dialog).isEqualTo(sizes(context, MaterialR.style.Widget_Material3_Button_TextButton_Dialog))
		assertThat(flush).isEqualTo(sizes(context, MaterialR.style.Widget_Material3_Button_TextButton_Dialog_Flush))
		assertThat(dialog.values).doesNotContain(-1)
		assertThat(flush.values).doesNotContain(-1)
	}
}
