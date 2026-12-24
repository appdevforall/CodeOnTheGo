package org.appdevforall.codeonthego.activities

import android.app.Application
import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.IdeComponents
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The launcher shows the app's own icon while Instant Hide is not engaged (F2128). */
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
}
