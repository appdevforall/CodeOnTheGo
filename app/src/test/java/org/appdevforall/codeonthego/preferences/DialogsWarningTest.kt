package org.appdevforall.codeonthego.preferences

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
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

/** The security page's warning to close a popup menu before the gesture. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DialogsWarningTest {
	private val context: Context =
		ContextThemeWrapper(ApplicationProvider.getApplicationContext(), MaterialR.style.Theme_Material3_DayNight)

	@Test
	fun `the warning says to close a menu first, and is not a button`() {
		val row = DialogsWarning(2).onCreateView(context)

		assertThat(row.title.toString()).isEqualTo("2. " + context.getString(R.string.idepref_security_dialogs_title))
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

		DialogsWarning(2).onCreateView(context).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))

		for (text in listOf(title, summary)) {
			assertThat(text.isBoldIn(red)).isTrue()
		}
		assertThat(summary.maxLines).isEqualTo(Int.MAX_VALUE)
	}
}

/** Whether all of the text is bold and has [color], from its spans. */
internal fun TextView.isBoldIn(color: Int): Boolean {
	val all = text as? Spanned ?: return false
	return listOf(
		all.getSpans(0, all.length, ForegroundColorSpan::class.java).filter { it.foregroundColor == color },
		all.getSpans(0, all.length, StyleSpan::class.java).filter { it.style == Typeface.BOLD },
	).all { spans -> spans.any { all.getSpanStart(it) == 0 && all.getSpanEnd(it) == all.length } }
}
