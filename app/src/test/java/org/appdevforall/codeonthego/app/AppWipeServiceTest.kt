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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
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
	fun `the wipe fast-deletes Gradle's folders and shreds the IDE's cg folder`() {
		val project = File(context.cacheDir, "wipe-plan-test/MyApp").apply { mkdirs() }
		File(project, "settings.gradle.kts").writeText("")
		val isCache = AppWipeService(context).buildPlan().isSecureTargetCache

		assertThat(isCache(File(project, ".gradle").apply { mkdirs() })).isTrue()
		assertThat(isCache(File(project, "build").apply { mkdirs() })).isTrue()
		assertThat(isCache(File(project, ".cg").apply { mkdirs() })).isFalse()
	}
}
