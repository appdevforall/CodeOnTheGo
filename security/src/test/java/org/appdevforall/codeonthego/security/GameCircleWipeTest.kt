/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.security

import android.app.Activity
import android.app.Application
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The game's circle (ADFA-6510) when the check for a wiped install fails. Here the settings can't be read,
 * which counts as Instant Wipe on, as an error must.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = GameCircleWipeTest.TestApp::class)
class GameCircleWipeTest {
	class TestApp :
		Application(),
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
	private val realCheck = Neutralization.check

	@After
	fun restore() {
		Neutralization.check = realCheck
	}

	// What a full circle on the game calls.
	private fun circle(game: CryptogramActivity) =
		CryptogramActivity::class.java.getDeclaredMethod("triggerInstantWipe").run {
			isAccessible = true
			invoke(game)
		}

	@Test
	fun `the game's circle wipes when the check for a wiped install fails`() {
		Neutralization.check = { error("PackageManager died") }
		val game = Robolectric.buildActivity(CryptogramActivity::class.java).setup().get()

		circle(game)

		assertThat(app.triggers).hasSize(1)
	}
}
