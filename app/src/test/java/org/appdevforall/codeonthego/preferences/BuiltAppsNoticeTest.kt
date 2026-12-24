package org.appdevforall.codeonthego.preferences

import android.app.Application
import android.content.Context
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
			.containsExactly(InstantHide::class.java, DialogsWarning::class.java, BuiltAppsNotice::class.java)
			.inOrder()
	}

	@Test
	fun `the notice says to uninstall the apps the user built, and is not a button`() {
		val row = BuiltAppsNotice().onCreateView(context)

		assertThat(row.summary.toString()).isEqualTo(context.getString(R.string.idepref_security_builtApps_summary))
		assertThat(row.isSelectable).isFalse()
	}
}
