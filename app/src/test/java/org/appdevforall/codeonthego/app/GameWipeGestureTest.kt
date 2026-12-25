package org.appdevforall.codeonthego.app

import android.app.Activity
import androidx.preference.PreferenceManager
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.CryptogramActivity
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.security.WipePlan
import org.appdevforall.codeonthego.security.WipeService
import org.appdevforall.codeonthego.security.WipeServiceProvider
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The game's own wipe gesture (ADFA-6510). On a wiped install it must do nothing: the game's process read
 * the settings before the wipe deleted them, and a trigger writes the hidden flag, which would write them
 * all back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = GameWipeGestureTest.TestApp::class)
class GameWipeGestureTest {
	class TestApp :
		BaseApplication(),
		WipeServiceProvider {
		val triggers = mutableListOf<Activity>()
		override val wipeService: WipeService =
			object : WipeService {
				override fun trigger(activity: Activity) {
					triggers += activity
				}

				override fun plan() = WipePlan(secureTargets = emptyList(), emptied = emptyList(), keep = emptySet())
			}
	}

	private val app get() = RuntimeEnvironment.getApplication() as TestApp

	@After
	fun clean() {
		PreferenceManager
			.getDefaultSharedPreferences(app)
			.edit()
			.clear()
			.commit()
	}

	// What a full circle on the game calls.
	private fun circle(game: CryptogramActivity) =
		CryptogramActivity::class.java.getDeclaredMethod("triggerInstantWipe").run {
			isAccessible = true
			invoke(game)
		}

	@Test
	fun `the game's circle wipes, but not again on a wiped install`() {
		SecurityPreferences.instantWipeEnabled = true
		val game = Robolectric.buildActivity(CryptogramActivity::class.java).setup().get()

		circle(game)
		assertThat(app.triggers).hasSize(1)

		Neutralization.markNeutralized(app)
		circle(game)
		assertThat(app.triggers).hasSize(1)
	}
}
