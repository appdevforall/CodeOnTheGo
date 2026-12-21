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
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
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
import org.appdevforall.codeonthego.security.SecurityOverride
import org.appdevforall.codeonthego.security.WipeManager
import org.appdevforall.codeonthego.security.WipeResult
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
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
	fun `a wipe conceals the launcher shortcuts quietly, before the alias swap and before the teardown`() {
		triggerMocked(dryRun = false) { hiddenAtConceal ->
			verifyOrder {
				InstantHide.conceal(any(), true)
				LauncherAliasManager.setStealthMode(any(), true, any())
				WipeManager.wipe(any(), any(), any(), any())
			}
			// The hidden flag is set first, so a failure from here on leaves the install hidden.
			assertThat(hiddenAtConceal).isTrue()
		}
	}

	@Test
	fun `a dry run conceals the launcher shortcuts with their failure logs on`() {
		triggerMocked(dryRun = true) {
			verify { InstantHide.conceal(any(), false) }
		}
	}

	/** Runs a wipe with its hide steps and [WipeManager] mocked; [assertions] gets the hidden flag the conceal saw. */
	private fun triggerMocked(
		dryRun: Boolean,
		assertions: (hiddenAtConceal: Boolean?) -> Unit,
	) {
		mockkObject(InstantHide, LauncherAliasManager, WipeManager, SecurityOverride)
		try {
			SecurityPreferences.isHiddenStateActive = false
			var hiddenAtConceal: Boolean? = null
			every { SecurityOverride.isWipeDryRun() } returns dryRun
			every { InstantHide.conceal(any(), any()) } answers { hiddenAtConceal = SecurityPreferences.isHiddenStateActive }
			every { InstantHide.hideOutsideActivities(any(), any()) } just Runs
			every { InstantHide.showDisguise(any(), any(), any()) } just Runs
			every { LauncherAliasManager.setStealthMode(any(), any(), any()) } just Runs
			every { WipeManager.wipe(any(), any(), any(), any()) } returns WipeResult(true, 0, 0, 0, emptyList())
			val activity = Robolectric.buildActivity(Activity::class.java).get()

			AppWipeService(context).trigger(activity)

			verify(timeout = 5_000) { WipeManager.wipe(any(), any(), any(), any()) }
			assertions(hiddenAtConceal)
		} finally {
			SecurityPreferences.isHiddenStateActive = false
			unmockkObject(InstantHide, LauncherAliasManager, WipeManager, SecurityOverride)
		}
	}

	@Test
	fun `the wipe fast-deletes Gradle's folders and shreds the IDE's cg folder`() {
		val project = File(context.cacheDir, "wipe-plan-test/MyApp").apply { mkdirs() }
		File(project, "settings.gradle.kts").writeText("")
		val isCache = AppWipeService(context).buildPlan().isSecureTargetCache

		assertThat(isCache(File(project, ".gradle").apply { mkdirs() })).isTrue()
		assertThat(isCache(File(project, "build").apply { mkdirs() })).isTrue()
		assertThat(isCache(File(project, ".cg").apply { mkdirs() })).isFalse()
	}

	@Test
	fun `a disguise that cannot start does not throw, and is logged only when not quiet`() {
		val activity = Robolectric.buildActivity(NoDisguiseActivity::class.java).setup().get()
		val service = AppWipeService(context)

		fun logs() = ShadowLog.getLogsForTag("AppWipeService").map { it.msg }

		// A throw here would leave trigger() before it starts the wipe.
		service.showDisguise(activity, quiet = true)
		assertThat(logs()).isEmpty()
		// The same failure, not quiet, is logged: the call above did fail.
		service.showDisguise(activity, quiet = false)
		assertThat(logs()).containsExactly("Failed to show the disguise")
	}

	class NoDisguiseActivity : Activity() {
		override fun startActivity(
			intent: Intent?,
			options: Bundle?,
		): Unit = throw ActivityNotFoundException("no disguise")
	}
}
