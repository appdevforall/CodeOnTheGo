package org.appdevforall.codeonthego.preferences

import android.app.Application
import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.TextView
import androidx.preference.PreferenceViewHolder
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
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
	fun `the security page ends with the notice, below the switches`() {
		assertThat(EmergencyHidingConfig().children.map { it.javaClass })
			.containsExactly(InstantHide::class.java, InstantWipe::class.java, DialogsWarning::class.java, BuiltAppsNotice::class.java)
			.inOrder()
	}

	@Test
	fun `the notice says to uninstall the apps the user built, and is not a button`() {
		val row = BuiltAppsNotice().onCreateView(context)

		assertThat(row.summary.toString()).isEqualTo(context.getString(R.string.idepref_security_builtApps_summary))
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
}
