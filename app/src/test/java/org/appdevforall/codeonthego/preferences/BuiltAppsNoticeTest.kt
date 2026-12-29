package org.appdevforall.codeonthego.preferences

import android.app.Application
import android.content.Context
import android.text.Spanned
import android.text.style.BulletSpan
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.TextView
import androidx.preference.PreferenceViewHolder
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.Environment
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The security page's notice about the apps the user built. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BuiltAppsNoticeTest {
	private val context: Context = ApplicationProvider.getApplicationContext()

	@Test
	fun `the warnings sit below the switches, under a heading that names both features`() {
		assertThat(SecurityPreferencesScreen().children.map { it.javaClass })
			.containsExactly(EmergencyHidingConfig::class.java, SecurityWarnings::class.java)
			.inOrder()
		assertThat(EmergencyHidingConfig().children.map { it.javaClass })
			.containsExactly(InstantHide::class.java, InstantWipe::class.java, PinnedShortcuts::class.java)
			.inOrder()
		val warnings = SecurityWarnings()
		assertThat(warnings.children.map { it.javaClass })
			.containsExactly(
				DialogsWarning::class.java,
				ScreenReaderWarning::class.java,
				StoppedAppNotice::class.java,
				BuiltAppsNotice::class.java,
				ProjectsFolderNotice::class.java,
			).inOrder()
		assertThat(context.getString(warnings.title)).contains("Instant Hide")
		assertThat(context.getString(warnings.title)).contains("Instant Wipe")
	}

	@Test
	fun `the notice says to uninstall the apps the user built, and is not a button`() {
		val row = BuiltAppsNotice().onCreateView(context)

		assertThat(
			row.summary.toString(),
		).isEqualTo(context.getString(R.string.idepref_security_builtApps_summary, context.getString(R.string.app_name)))
		assertThat(row.isSelectable).isFalse()
	}

	@Test
	fun `the notice shows all its lines, which the standard row would cut at 10`() {
		val themed = ContextThemeWrapper(context, com.google.android.material.R.style.Theme_Material3_DayNight)
		val view = LayoutInflater.from(themed).inflate(androidx.preference.R.layout.preference_material, null)
		val summary = view.findViewById<TextView>(android.R.id.summary)
		check(summary.maxLines == 10) { "the standard row's limit changed: ${summary.maxLines}" }

		BuiltAppsNotice().onCreateView(themed).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))

		assertThat(summary.maxLines).isEqualTo(Int.MAX_VALUE)
	}

	@Test
	fun `the notice shows each limit as a bullet`() {
		val themed = ContextThemeWrapper(context, com.google.android.material.R.style.Theme_Material3_DayNight)
		val view = LayoutInflater.from(themed).inflate(androidx.preference.R.layout.preference_material, null)
		val summary = view.findViewById<TextView>(android.R.id.summary)

		BuiltAppsNotice().onCreateView(themed).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))

		val text = summary.text as Spanned
		val lines = text.toString().split('\n')
		assertThat(lines).hasSize(2)
		assertThat(lines.map { it.trim() }).isEqualTo(lines)
		val bullets = text.getSpans(0, text.length, BulletSpan::class.java)
		assertThat(bullets.map { text.getSpanStart(it) to text.getSpanEnd(it) })
			.containsExactly(
				0 to lines[0].length,
				lines[0].length + 1 to text.length,
			).inOrder()
	}

	@Test
	fun `the notice names the projects folder that stays in view, and is not a button`() {
		val row = ProjectsFolderNotice().onCreateView(context)

		assertThat(row.summary.toString()).contains(Environment.PROJECTS_FOLDER)
		assertThat(row.isSelectable).isFalse()
	}
}
