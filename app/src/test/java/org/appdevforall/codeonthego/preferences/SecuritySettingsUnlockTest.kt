package org.appdevforall.codeonthego.preferences

import android.os.UserManager
import androidx.preference.PreferenceManager
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.appdevforall.codeonthego.managers.PreferenceManager as IdePreferenceManager

/** Instant Hide's settings before and after the first unlock after a boot (F2124). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SecuritySettingsUnlockTest.TestApp::class)
class SecuritySettingsUnlockTest {
	open class TestApp : BaseApplication()

	private val app: BaseApplication = RuntimeEnvironment.getApplication() as BaseApplication
	private val userManager = shadowOf(app.getSystemService(UserManager::class.java))

	@Before
	fun clean() {
		userManager.setUserUnlocked(true)
		PreferenceManager
			.getDefaultSharedPreferences(app)
			.edit()
			.clear()
			.commit()
	}

	@After
	fun unlock() {
		userManager.setUserUnlocked(true)
	}

	@Test
	fun `before the unlock every flag reads false and a write is dropped`() {
		SecurityPreferences.instantHideEnabled = true
		userManager.setUserUnlocked(false)

		assertThat(SecurityPreferences.readable).isFalse()
		assertThat(SecurityPreferences.instantHideEnabled).isFalse()
		SecurityPreferences.isHiddenStateActive = true

		userManager.setUserUnlocked(true)
		assertThat(SecurityPreferences.instantHideEnabled).isTrue()
		assertThat(SecurityPreferences.isHiddenStateActive).isFalse()
	}

	@Test
	fun `after the unlock the flags are the real settings, not a store opened before it`() {
		// What BaseApplication keeps for a process started before the unlock: a store on other storage.
		BaseApplication::class.java.getDeclaredField("_prefManager").apply {
			isAccessible = true
			set(app, IdePreferenceManager(app, "opened-before-unlock"))
		}

		SecurityPreferences.instantHideEnabled = true
		SecurityPreferences.isHiddenStateActive = true

		val real = PreferenceManager.getDefaultSharedPreferences(app)
		assertThat(real.getBoolean(SecurityPreferences.INSTANT_HIDE, false)).isTrue()
		assertThat(real.getBoolean(SecurityPreferences.IS_HIDDEN_STATE, false)).isTrue()
	}
}
