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

package org.appdevforall.codeonthego.utils

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.services.InstallationResultReceiver
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class InstallationResultHandlerConflictTest {
	private fun installIntent(
		status: Int,
		packageName: String? = "com.example.userapp",
		suppress: Boolean = false,
	): Intent =
		Intent(InstallationResultReceiver.ACTION_INSTALL_STATUS).apply {
			putExtra(PackageInstaller.EXTRA_STATUS, status)
			if (packageName != null) {
				putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, packageName)
			}
			if (suppress) {
				putExtra(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, true)
			}
		}

	@Test
	fun `conflict status returns the conflicting package name`() {
		val intent = installIntent(PackageInstaller.STATUS_FAILURE_CONFLICT)

		assertThat(InstallationResultHandler.conflictPackage(intent)).isEqualTo("com.example.userapp")
	}

	@Test
	fun `suppress-tagged conflict returns null so Quick Build owns its own conflict flow`() {
		val intent = installIntent(PackageInstaller.STATUS_FAILURE_CONFLICT, suppress = true)

		assertThat(InstallationResultHandler.conflictPackage(intent)).isNull()
	}

	@Test
	fun `non-conflict failures return null`() {
		val intent = installIntent(PackageInstaller.STATUS_FAILURE_STORAGE)

		assertThat(InstallationResultHandler.conflictPackage(intent)).isNull()
	}

	@Test
	fun `conflict without package name returns null`() {
		val intent = installIntent(PackageInstaller.STATUS_FAILURE_CONFLICT, packageName = "")

		assertThat(InstallationResultHandler.conflictPackage(intent)).isNull()
	}

	@Test
	fun `createUninstallIntent targets the package with ACTION_DELETE`() {
		val intent = InstallationResultHandler.createUninstallIntent("com.example.userapp")

		assertThat(intent.action).isEqualTo(Intent.ACTION_DELETE)
		assertThat(intent.data?.toString()).isEqualTo("package:com.example.userapp")
	}
}
