package org.appdevforall.codeonthego.preferences

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.UserManager
import androidx.preference.PreferenceManager
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.NeutralizationMarker
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.appdevforall.codeonthego.managers.PreferenceManager as IdePreferenceManager

/** The security settings before and after the first unlock after a boot (F1819). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SecuritySettingsUnlockTest.TestApp::class)
class SecuritySettingsUnlockTest {
	open class TestApp : BaseApplication()

	private val app: BaseApplication = RuntimeEnvironment.getApplication() as BaseApplication
	private val userManager = shadowOf(app.getSystemService(UserManager::class.java))

	@Before
	fun clean() {
		userManager.setUserUnlocked(true)
		androidx.preference.PreferenceManager
			.getDefaultSharedPreferences(app)
			.edit()
			.clear()
			.commit()
		NeutralizationMarker.pipFile(app).delete()
		NeutralizationMarker.pip2File(app).delete()
	}

	@After
	fun unlock() {
		userManager.setUserUnlocked(true)
	}

	// As after a boot: this process has not seen the phone unlocked.
	private fun lock() {
		userManager.setUserUnlocked(false)
		SecurityPreferences.forgetUnlock()
	}

	@Test
	fun `once the phone is unlocked it is not asked again`() {
		// Android 9 and 10 ask the system each time, and the triggers read the settings on every touch (F2136).
		assertThat(SecurityPreferences.readable).isTrue()

		// No phone locks a process's user again; this one would be asked again if it were not kept.
		userManager.setUserUnlocked(false)

		assertThat(SecurityPreferences.readable).isTrue()
	}

	@Test
	fun `before the unlock every flag reads false and a write is dropped`() {
		SecurityPreferences.instantWipeEnabled = true
		lock()

		assertThat(SecurityPreferences.readable).isFalse()
		assertThat(SecurityPreferences.instantWipeEnabled).isFalse()
		SecurityPreferences.instantHideEnabled = true
		SecurityPreferences.isHiddenStateActive = true

		userManager.setUserUnlocked(true)
		assertThat(SecurityPreferences.instantWipeEnabled).isTrue()
		assertThat(SecurityPreferences.instantHideEnabled).isFalse()
		assertThat(SecurityPreferences.isHiddenStateActive).isFalse()
	}

	@Test
	fun `after the unlock the flags are the real settings, not a store opened before it`() {
		// What BaseApplication keeps for a process started before the unlock: a store on other storage.
		BaseApplication::class.java.getDeclaredField("_prefManager").apply {
			isAccessible = true
			set(app, IdePreferenceManager(app, "opened-before-unlock"))
		}

		SecurityPreferences.instantWipeEnabled = true
		SecurityPreferences.isHiddenStateActive = true

		val real = PreferenceManager.getDefaultSharedPreferences(app)
		assertThat(real.getBoolean(SecurityPreferences.INSTANT_WIPE, false)).isTrue()
		assertThat(real.getBoolean(SecurityPreferences.IS_HIDDEN_STATE, false)).isTrue()
	}

	@Test
	fun `the tamper check answers no until the settings can be read`() {
		showOnly("org.appdevforall.codeonthego.StealthAliasActivity1")
		assertThat(NeutralizationMarker.isTampered(app)).isTrue()

		lock()
		assertThat(NeutralizationMarker.isTampered(app)).isFalse()
	}

	private fun showOnly(stealthAlias: String) {
		setAlias(app, "org.appdevforall.codeonthego.activities.SplashActivity", false)
		setAlias(app, stealthAlias, true)
	}

	private fun setAlias(
		context: Context,
		name: String,
		enabled: Boolean,
	) = context.packageManager.setComponentEnabledSetting(
		ComponentName(context, name),
		if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
		PackageManager.DONT_KILL_APP,
	)
}
