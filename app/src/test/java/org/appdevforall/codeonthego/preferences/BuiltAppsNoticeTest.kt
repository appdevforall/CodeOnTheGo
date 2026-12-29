package org.appdevforall.codeonthego.preferences

import android.app.Application
import android.content.Context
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
	fun `the warnings sit below the switch, under a heading that names the feature`() {
		assertThat(SecurityPreferencesScreen().children.map { it.javaClass })
			.containsExactly(EmergencyHidingConfig::class.java, SecurityWarnings::class.java)
			.inOrder()
		assertThat(EmergencyHidingConfig().children.map { it.javaClass }).containsExactly(InstantHide::class.java)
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
	}

	@Test
	fun `the notice says to uninstall the apps the user built, and is not a button`() {
		val row = BuiltAppsNotice().onCreateView(context)

		assertThat(row.summary.toString()).isEqualTo(context.getString(R.string.idepref_security_builtApps_summary))
		assertThat(row.isSelectable).isFalse()
	}

	@Test
	fun `the notice names the projects folder that stays in view, and is not a button`() {
		val row = ProjectsFolderNotice().onCreateView(context)

		assertThat(row.summary.toString()).contains(Environment.PROJECTS_FOLDER)
		assertThat(row.isSelectable).isFalse()
	}
}
