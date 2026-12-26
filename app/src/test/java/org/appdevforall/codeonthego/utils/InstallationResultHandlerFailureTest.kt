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

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.services.InstallationResultReceiver
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ADFA-1685: an ordinary install failure must reach the editor as an
 * [InstallationOutcome.Failure] naming the reason, instead of being dropped silently.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class InstallationResultHandlerFailureTest {
	private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

	private fun installIntent(
		status: Int?,
		packageName: String? = "com.example.userapp",
		suppress: Boolean = false,
	): Intent =
		Intent(InstallationResultReceiver.ACTION_INSTALL_STATUS).apply {
			if (status != null) {
				putExtra(PackageInstaller.EXTRA_STATUS, status)
			}
			if (packageName != null) {
				putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, packageName)
			}
			if (suppress) {
				putExtra(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, true)
			}
		}

	@SuppressLint("InlinedApi")
	@Test
	fun `each failure status maps to its own outcome`() {
		val expected =
			mapOf(
				PackageInstaller.STATUS_FAILURE_ABORTED to InstallationOutcome.Failure.Aborted,
				PackageInstaller.STATUS_FAILURE_BLOCKED to InstallationOutcome.Failure.Blocked,
				PackageInstaller.STATUS_FAILURE_CONFLICT to InstallationOutcome.Failure.Conflict("com.example.userapp"),
				PackageInstaller.STATUS_FAILURE_INCOMPATIBLE to InstallationOutcome.Failure.Incompatible,
				PackageInstaller.STATUS_FAILURE_INVALID to InstallationOutcome.Failure.Invalid,
				PackageInstaller.STATUS_FAILURE_STORAGE to InstallationOutcome.Failure.Storage,
				PackageInstaller.STATUS_FAILURE_TIMEOUT to InstallationOutcome.Failure.Timeout,
				PackageInstaller.STATUS_FAILURE to InstallationOutcome.Failure.Unknown,
			)
		val activity = activity()

		for ((status, outcome) in expected) {
			assertWithMessage("status %s", status)
				.that(InstallationResultHandler.onResult(activity, installIntent(status)))
				.isEqualTo(outcome)
		}
	}

	@Test
	fun `each failure carries its own message`() {
		assertThat(InstallationOutcome.Failure.Aborted.messageRes).isEqualTo(R.string.msg_install_failed_aborted)
		assertThat(InstallationOutcome.Failure.Blocked.messageRes).isEqualTo(R.string.msg_install_failed_blocked)
		assertThat(InstallationOutcome.Failure.Conflict(null).messageRes).isEqualTo(R.string.msg_install_failed_conflict)
		assertThat(InstallationOutcome.Failure.Incompatible.messageRes).isEqualTo(R.string.msg_install_failed_incompatible)
		assertThat(InstallationOutcome.Failure.Invalid.messageRes).isEqualTo(R.string.msg_install_failed_invalid)
		assertThat(InstallationOutcome.Failure.Storage.messageRes).isEqualTo(R.string.msg_install_failed_storage)
		assertThat(InstallationOutcome.Failure.Timeout.messageRes).isEqualTo(R.string.msg_install_failed_timeout)
		assertThat(InstallationOutcome.Failure.Unknown.messageRes).isEqualTo(R.string.msg_install_failed_unknown)
	}

	@Test
	fun `a conflict without a package name carries no package to uninstall`() {
		val outcome =
			InstallationResultHandler.onResult(
				activity(),
				installIntent(PackageInstaller.STATUS_FAILURE_CONFLICT, packageName = ""),
			)

		assertThat(outcome).isEqualTo(InstallationOutcome.Failure.Conflict(null))
	}

	@Test
	fun `a missing status is a failure, not a success`() {
		val outcome = InstallationResultHandler.onResult(activity(), installIntent(status = null))

		assertThat(outcome).isEqualTo(InstallationOutcome.Failure.Unknown)
	}

	@Test
	fun `an unrecognised status code is an unknown failure`() {
		val outcome = InstallationResultHandler.onResult(activity(), installIntent(status = 999))

		assertThat(outcome).isEqualTo(InstallationOutcome.Failure.Unknown)
	}

	@Test
	fun `a suppress-tagged failure is left to Quick Build`() {
		val outcome =
			InstallationResultHandler.onResult(
				activity(),
				installIntent(PackageInstaller.STATUS_FAILURE_STORAGE, suppress = true),
			)

		assertThat(outcome).isEqualTo(InstallationOutcome.NoAction)
	}

	@Test
	fun `a pending-user-action without a confirm intent is a failure`() {
		val outcome =
			InstallationResultHandler.onResult(
				activity(),
				installIntent(PackageInstaller.STATUS_PENDING_USER_ACTION),
			)

		assertThat(outcome).isEqualTo(InstallationOutcome.Failure.Unknown)
	}

	@Test
	fun `a suppress-tagged pending-user-action without a confirm intent is left to Quick Build`() {
		val outcome =
			InstallationResultHandler.onResult(
				activity(),
				installIntent(PackageInstaller.STATUS_PENDING_USER_ACTION, suppress = true),
			)

		assertThat(outcome).isEqualTo(InstallationOutcome.NoAction)
	}

	@Test
	fun `a success without a package name has nothing to launch`() {
		val outcome =
			InstallationResultHandler.onResult(
				activity(),
				installIntent(PackageInstaller.STATUS_SUCCESS, packageName = null),
			)

		assertThat(outcome).isEqualTo(InstallationOutcome.NoAction)
	}

	@Test
	fun `a broadcast with another action is ignored`() {
		val intent =
			installIntent(PackageInstaller.STATUS_FAILURE_STORAGE).setAction("com.example.OTHER")

		assertThat(InstallationResultHandler.onResult(activity(), intent)).isEqualTo(InstallationOutcome.NoAction)
		assertThat(InstallationResultHandler.onResult(activity(), null)).isEqualTo(InstallationOutcome.NoAction)
	}
}
