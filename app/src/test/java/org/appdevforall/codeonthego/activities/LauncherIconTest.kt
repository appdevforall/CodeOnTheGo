package org.appdevforall.codeonthego.activities

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.IdeComponents
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The launcher shows the app's own icon while Instant Hide is not engaged (F2128), and a stealth icon
 * opens a screen whose splash shows no IDE logo (F2152).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LauncherIconTest {
	private val context: Context = ApplicationProvider.getApplicationContext()

	@Test
	fun `the default launcher entry shows the app's icon`() {
		val alias = ComponentName(context, "org.appdevforall.codeonthego.activities.SplashActivity")
		val info = context.packageManager.getActivityInfo(alias, 0)

		assertThat(info.iconResource).isEqualTo(R.mipmap.ic_launcher_cogo)
	}

	@Test
	fun `the exit turns on the activity the real icon opens`() {
		// IdeComponents names it as a string: :security can't see the app module's classes.
		val alias = ComponentName(context, "org.appdevforall.codeonthego.activities.SplashActivity")
		val info = context.packageManager.getActivityInfo(alias, 0)

		assertThat(info.targetActivity).isEqualTo(IdeComponents.LAUNCHER_ACTIVITY)
	}

	@Test
	fun `the stealth icons open a screen whose splash shows no IDE logo`() {
		// Android paints the starting window from the opened activity's theme before any app code runs.
		for (i in 1..5) {
			val alias = ComponentName(context, "org.appdevforall.codeonthego.StealthAliasActivity$i")
			val info = context.packageManager.getActivityInfo(alias, PackageManager.MATCH_DISABLED_COMPONENTS)

			assertThat(info.targetActivity).isEqualTo(StealthSplashActivity::class.java.name)
		}
		val splash = context.packageManager.getActivityInfo(ComponentName(context, StealthSplashActivity::class.java), 0)
		assertThat(splash.theme).isEqualTo(R.style.AppTheme_Splash_Stealth)
		// Nothing of the IDE starts: its process is the disguise's.
		assertThat(splash.processName).isEqualTo(context.packageName + ":disguise")
	}
}
