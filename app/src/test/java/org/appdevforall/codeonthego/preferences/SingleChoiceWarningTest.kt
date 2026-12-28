package org.appdevforall.codeonthego.preferences

import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.parcelize.Parcelize
import org.appdevforall.codeonthego.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** A choice's warning shows in the dialog only while that choice is selected (ADFA-4146). */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SingleChoiceWarningTest {
	private val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_AndroidIDE)

	@Test
	fun `the warning follows the selection`() {
		val dialog = open(selected = 0)
		assertThat(dialog.shownWarning()).isNull()

		dialog.select(1)
		assertThat(dialog.shownWarning()).isEqualTo("Slow")

		dialog.select(0)
		assertThat(dialog.shownWarning()).isNull()
	}

	@Test
	fun `a choice saved earlier shows its warning when the dialog opens`() {
		assertThat(open(selected = 1).shownWarning()).isEqualTo("Slow")
	}

	@Test
	fun `a dialog with no warning to show leaves no gap for one`() {
		val panel = open(selected = 0).findViewById<View>(androidx.appcompat.R.id.customPanel)!!

		assertThat(panel.visibility).isEqualTo(View.GONE)
	}

	@Test
	fun `on a short screen the list shrinks so the warning and the buttons stay in view`() {
		val dialog = open(selected = 1)
		val height = 300
		val decor = dialog.window!!.decorView
		decor.measure(
			View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST),
		)
		decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)

		assertThat(dialog.getButton(AlertDialog.BUTTON_POSITIVE).bottomIn(decor)).isAtMost(height)
		assertThat(dialog.findViewById<View>(R.id.choice_warning)!!.bottomIn(decor)).isAtMost(height)
	}

	private fun View.bottomIn(ancestor: View): Int {
		val bounds = Rect(0, 0, width, height)
		(ancestor as ViewGroup).offsetDescendantRectToMyCoords(this, bounds)
		return bounds.bottom
	}

	private fun open(selected: Int): AlertDialog {
		Choices(selected).click(Preference(context))
		shadowOf(Looper.getMainLooper()).idle()
		return ShadowDialog.getLatestDialog() as AlertDialog
	}

	private fun AlertDialog.select(position: Int) {
		listView.performItemClick(null, position, position.toLong())
	}

	private fun AlertDialog.shownWarning(): String? = findViewById<TextView>(R.id.choice_warning)!!.takeIf { it.isShown }?.text?.toString()

	@Parcelize
	private class Choices(
		private val selected: Int,
		override val key: String = "choices",
		override val title: Int = R.string.app_name,
	) : SingleChoicePreference() {
		fun click(preference: Preference) = onPreferenceClick(preference)

		override fun getEntries(preference: Preference) =
			Array(8) { PreferenceChoices.Entry("Choice $it", it == selected, it, warning = if (it == 1) "Slow" else null) }
	}
}
