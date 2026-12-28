package org.appdevforall.codeonthego.utils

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
 * ADFA-1685: the public status alone can point the user at the wrong fix (a version downgrade
 * arrives as STATUS_FAILURE_INVALID on some devices, which reads as "rebuild"), so the
 * platform's INSTALL_FAILED_* reason in EXTRA_STATUS_MESSAGE names the failure when it is one
 * the editor can explain.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class InstallationResultHandlerReasonTest {
	private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

	private fun failureIntent(
		status: Int,
		message: String?,
		suppress: Boolean = false,
	): Intent =
		Intent(InstallationResultReceiver.ACTION_INSTALL_STATUS).apply {
			putExtra(PackageInstaller.EXTRA_STATUS, status)
			putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, "com.example.userapp")
			if (message != null) {
				putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, message)
			}
			if (suppress) {
				putExtra(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, true)
			}
		}

	private fun outcomeOf(
		status: Int,
		message: String?,
	) = InstallationResultHandler.onResult(activity(), failureIntent(status, message))

	@Test
	fun `a downgrade is reported as a downgrade whichever status carries it`() {
		val message = "INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected: Update version code 1 is older than current 2"

		for (status in listOf(PackageInstaller.STATUS_FAILURE_INVALID, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)) {
			assertWithMessage("status %s", status)
				.that(outcomeOf(status, message))
				.isEqualTo(InstallationOutcome.Failure.Downgrade)
		}
	}

	@Test
	fun `each incompatibility reason maps to its own outcome`() {
		val expected =
			mapOf(
				"INSTALL_FAILED_MISSING_SHARED_LIBRARY: Reconcile failed: Package com.example.userapp requires " +
					"unavailable shared library com.example.missing; failing!" to
					InstallationOutcome.Failure.MissingSharedLibrary,
				"INSTALL_FAILED_OLDER_SDK: Requires newer sdk version #37 (current version is #36)" to
					InstallationOutcome.Failure.DeviceSdkTooOld,
				"INSTALL_FAILED_NO_MATCHING_ABIS: Failed to extract native libraries, res=-113" to
					InstallationOutcome.Failure.NoMatchingAbi,
				"INSTALL_FAILED_MISSING_FEATURE: Package com.example.userapp requires unavailable feature " +
					"android.hardware.nfc; failing!" to InstallationOutcome.Failure.MissingFeature,
			)

		for ((message, outcome) in expected) {
			assertWithMessage(message)
				.that(outcomeOf(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, message))
				.isEqualTo(outcome)
		}
	}

	@Test
	fun `each refined failure carries its own message`() {
		assertThat(InstallationOutcome.Failure.Downgrade.messageRes).isEqualTo(R.string.msg_install_failed_downgrade)
		assertThat(InstallationOutcome.Failure.MissingSharedLibrary.messageRes)
			.isEqualTo(R.string.msg_install_failed_missing_shared_library)
		assertThat(InstallationOutcome.Failure.DeviceSdkTooOld.messageRes).isEqualTo(R.string.msg_install_failed_older_sdk)
		assertThat(InstallationOutcome.Failure.NoMatchingAbi.messageRes).isEqualTo(R.string.msg_install_failed_no_matching_abis)
		assertThat(InstallationOutcome.Failure.MissingFeature.messageRes).isEqualTo(R.string.msg_install_failed_missing_feature)
	}

	@Test
	fun `a reason the editor cannot explain falls back to the status`() {
		val outcome = outcomeOf(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, "INSTALL_FAILED_SOMETHING_NEW: detail")

		assertThat(outcome).isEqualTo(InstallationOutcome.Failure.Incompatible)
	}

	@Test
	fun `a failure without a status message falls back to the status`() {
		assertThat(outcomeOf(PackageInstaller.STATUS_FAILURE_INVALID, null)).isEqualTo(InstallationOutcome.Failure.Invalid)
	}

	@Test
	fun `a reason code only counts at the start of the message`() {
		val outcome =
			outcomeOf(PackageInstaller.STATUS_FAILURE_INVALID, "Parse error mentioning INSTALL_FAILED_VERSION_DOWNGRADE later on")

		assertThat(outcome).isEqualTo(InstallationOutcome.Failure.Invalid)
	}

	@Test
	fun `a suppress-tagged downgrade is left to Quick Build`() {
		val intent =
			failureIntent(
				PackageInstaller.STATUS_FAILURE_INVALID,
				"INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected",
				suppress = true,
			)

		assertThat(InstallationResultHandler.onResult(activity(), intent)).isEqualTo(InstallationOutcome.NoAction)
	}
}
