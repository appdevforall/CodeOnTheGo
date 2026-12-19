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

package org.appdevforall.codeonthego.app

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.security.LauncherAliasManager
import org.appdevforall.codeonthego.security.WipeManager
import org.appdevforall.codeonthego.security.WipeResult
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AppWipeServiceTest {
	private val context: Context = ApplicationProvider.getApplicationContext()

	@Test
	fun `the wipe deletes the relocated build output and Quick Build's scratch`() {
		val targets = AppWipeService(context).buildPlan().fastDeleteTargets

		assertThat(targets).containsAtLeast(
			File(context.noBackupFilesDir, "gradle-build"),
			File(context.noBackupFilesDir, "quickbuild-scratch"),
		)
	}

	@Test
	fun `the wipe deletes the launcher shortcuts' id key`() {
		val targets = AppWipeService(context).buildPlan().secureTargets
		assertThat(targets).contains(File(context.noBackupFilesDir, "quote.key"))
	}

	@Test
	fun `a wipe conceals the launcher shortcuts before the alias swap and before the teardown`() {
		mockkObject(InstantHide, LauncherAliasManager, WipeManager)
		try {
			SecurityPreferences.isHiddenStateActive = false
			var hiddenAtConceal: Boolean? = null
			every { InstantHide.conceal(any()) } answers { hiddenAtConceal = SecurityPreferences.isHiddenStateActive }
			every { InstantHide.hideOutsideActivities(any()) } just Runs
			every { InstantHide.showDisguise(any(), any()) } just Runs
			every { LauncherAliasManager.setStealthMode(any(), any()) } just Runs
			every { WipeManager.wipe(any(), any(), any(), any()) } returns WipeResult(true, 0, 0, 0, emptyList())
			val activity = Robolectric.buildActivity(Activity::class.java).get()

			AppWipeService(context).trigger(activity)

			verify(timeout = 5_000) { WipeManager.wipe(any(), any(), any(), any()) }
			verifyOrder {
				InstantHide.conceal(any())
				LauncherAliasManager.setStealthMode(any(), true)
				WipeManager.wipe(any(), any(), any(), any())
			}
			// The hidden flag is set first, so a failure from here on leaves the install hidden.
			assertThat(hiddenAtConceal).isTrue()
		} finally {
			SecurityPreferences.isHiddenStateActive = false
			unmockkObject(InstantHide, LauncherAliasManager, WipeManager)
		}
	}
}
