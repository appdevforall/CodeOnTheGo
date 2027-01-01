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

import android.content.Context
import android.content.pm.ActivityInfo
import android.widget.Button
import android.widget.ImageView
import androidx.core.view.isVisible
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.appdevforall.codeonthego.resources.R as ResR

/** The page that shows the icon to look for while the IDE is hidden (ADFA-6510). */
@RunWith(RobolectricTestRunner::class)
class StealthIconActivityTest {
	private val context: Context = RuntimeEnvironment.getApplication()

	@Before
	fun mount() {
		InstantHide.state =
			object : HideState {
				override val armed = true
				override val wipeArmed = false
				override var hidden = false
				override var threeFingerTap = SecurityPreferences.TAP_NOT_SEEN

				override fun neutralized(context: Context) = false
			}
	}

	@After
	fun unmount() {
		InstantHide.state = PreferencesHideState
	}

	private fun icon() =
		Robolectric
			.buildActivity(StealthIconActivity::class.java)
			.setup()
			.get()
			.findViewById<ImageView>(R.id.icon)

	@Test
	fun `the page shows the icon of this phone's stealth alias`() {
		// The aliases are in :app's manifest, each with an icon of its own.
		val icons =
			listOf(
				R.drawable.ic_launcher_stealth_1,
				R.drawable.ic_launcher_stealth_2,
				R.drawable.ic_launcher_stealth_3,
				R.drawable.ic_launcher_stealth_4,
				R.drawable.ic_launcher_stealth_5,
			)
		icons.forEachIndexed { i, icon ->
			val alias = "org.appdevforall.codeonthego.StealthAliasActivity${i + 1}"
			shadowOf(context.packageManager).addOrUpdateActivity(
				ActivityInfo().apply {
					packageName = context.packageName
					name = alias
					this.icon = icon
				},
			)
		}

		assertThat(shadowOf(icon().drawable).createdFromResId).isEqualTo(icons[LauncherAliasManager.getStealthVariationIndex(context)])
	}

	@Test
	fun `an icon that cannot be read leaves no gap`() {
		check(LauncherAliasManager.stealthIcon(context) == 0)
		assertThat(icon().isVisible).isFalse()
	}

	@Test
	fun `the button ends the page, and goes on to the phone's own gestures when the rehearsal saw them`() {
		for (taken in listOf(false, true)) {
			PhoneGestures.record(taken)
			val page =
				Robolectric
					.buildActivity(StealthIconActivity::class.java)
					.setup()
					.recreate()
					.get()
			val button = page.findViewById<Button>(R.id.done)
			val label = if (taken) ResR.string.phone_gestures_next else ResR.string.phone_gestures_done
			assertThat(button.text).isEqualTo(context.getString(label))

			button.performClick()
			assertThat(page.isFinishing).isTrue()
			val next = shadowOf(page).nextStartedActivity?.component?.className
			assertThat(next).isEqualTo(if (taken) PhoneGesturesActivity::class.java.name else null)
		}
	}
}
