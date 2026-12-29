package org.appdevforall.codeonthego.preferences

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceViewHolder
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.google.android.material.R as MaterialR

/** The security page's warning to close a dialog or menu before the gesture. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DialogsWarningTest {
	private val context: Context =
		ContextThemeWrapper(ApplicationProvider.getApplicationContext(), MaterialR.style.Theme_Material3_DayNight)

	@Test
	fun `the warning says to close a dialog first, and is not a button`() {
		val row = DialogsWarning().onCreateView(context)

		assertThat(row.title.toString()).isEqualTo(context.getString(R.string.idepref_security_dialogs_title))
		assertThat(row.summary.toString()).isEqualTo(context.getString(R.string.idepref_security_dialogs_summary))
		assertThat(row.isSelectable).isFalse()
	}

	@Test
	fun `the warning is bold and red, with all its lines`() = checkBoldRed()

	// The theme's error color is pink there; the warning stays red, light enough to read on the dark background.
	@Test
	@Config(qualifiers = "night")
	fun `the warning is red in dark mode too`() {
		val dark = ContextCompat.getColor(context, R.color.security_warning)
		assertThat(Color.red(dark)).isGreaterThan(2 * Color.green(dark))
		assertThat(Color.luminance(dark)).isGreaterThan(0.2f)
		checkBoldRed()
	}

	private fun checkBoldRed() {
		val view = LayoutInflater.from(context).inflate(androidx.preference.R.layout.preference_material, null)
		val title = view.findViewById<TextView>(android.R.id.title)
		val summary = view.findViewById<TextView>(android.R.id.summary)
		val red = ContextCompat.getColor(context, R.color.security_warning)
		check(summary.currentTextColor != red && summary.typeface?.isBold != true) { "the standard row is already red and bold" }

		DialogsWarning().onCreateView(context).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))

		for (text in listOf(title, summary)) {
			assertThat(text.currentTextColor).isEqualTo(red)
			assertThat(text.typeface.style and Typeface.BOLD).isEqualTo(Typeface.BOLD)
		}
		assertThat(summary.maxLines).isEqualTo(Int.MAX_VALUE)
	}
}
