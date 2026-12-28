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
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Bundle
import androidx.core.os.BundleCompat
import org.appdevforall.codeonthego.services.InstallationResultReceiver
import org.slf4j.LoggerFactory

/**
 * Handles result of APK installation.
 *
 * @author Akash Yadav
 */
object InstallationResultHandler {
	private val log = LoggerFactory.getLogger(InstallationResultHandler::class.java)

	/** EXTRA_STATUS default; 0 would read a missing status as STATUS_SUCCESS. */
	private const val STATUS_MISSING = Int.MIN_VALUE

	private const val REASON_PREFIX = "INSTALL_FAILED_"

	@JvmStatic
	fun onResult(
		context: Activity?,
		intent: Intent?,
	): InstallationOutcome {
		if (context == null || intent == null || intent.action != InstallationResultReceiver.ACTION_INSTALL_STATUS) {
			log.warn("Invalid broadcast received. action={}", intent?.action)
			return InstallationOutcome.NoAction
		}

		log.debug("onResult: intent={}, intent.extras={}", intent, intent.extras)

		val extras =
			intent.extras
				?: run {
					log.warn("Invalid intent received in broadcast")
					return InstallationOutcome.NoAction
				}

		val packageName = extras.getString(PackageInstaller.EXTRA_PACKAGE_NAME)
		val status = extras.getInt(PackageInstaller.EXTRA_STATUS, STATUS_MISSING)
		val message = extras.getString(PackageInstaller.EXTRA_STATUS_MESSAGE)
		val quickBuild = extras.getBoolean(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, false)

		return when (status) {
			PackageInstaller.STATUS_PENDING_USER_ACTION -> {
				val confirm = BundleCompat.getParcelable(extras, Intent.EXTRA_INTENT, Intent::class.java)
				if (confirm == null) {
					log.error("PENDING_USER_ACTION without a confirmation intent: extras={}", extras)
					failure(PackageInstaller.STATUS_FAILURE, extras)
				} else {
					// Never suppressed for Quick Build: only CoGo can raise the confirm screen.
					confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
					log.debug("startingActivity: intent={}, intent.extras={}", confirm, confirm.extras)
					context.startActivity(confirm)
					InstallationOutcome.NoAction
				}
			}

			PackageInstaller.STATUS_SUCCESS -> {
				success(packageName, quickBuild)
			}

			else -> {
				log.error("Package installation failed with status code {} and message {}", status, message)
				failure(status, extras)
			}
		}
	}

	private fun success(
		packageName: String?,
		quickBuild: Boolean,
	): InstallationOutcome {
		if (quickBuild) {
			// A Quick Build proxy-app install (ADFA-4128): the session switches to the proxy
			// app itself on provisioning success, so launching here would launch it twice.
			log.info("Package {} installed; post-install launch suppressed (Quick Build)", packageName)
			return InstallationOutcome.NoAction
		}
		if (packageName.isNullOrBlank()) {
			log.warn("Package installed, but the broadcast carried no package name to launch")
			return InstallationOutcome.NoAction
		}
		log.info("Package {} installed successfully", packageName)
		return InstallationOutcome.Success(packageName)
	}

	private fun failure(
		status: Int,
		extras: Bundle,
	): InstallationOutcome {
		if (extras.getBoolean(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, false)) {
			// InstallationEventFlow receives this same broadcast and reports the failure itself.
			log.info("Install failure (status {}) left to Quick Build", status)
			return InstallationOutcome.NoAction
		}
		return failureForReason(extras.getString(PackageInstaller.EXTRA_STATUS_MESSAGE))
			?: failureFor(status, extras.getString(PackageInstaller.EXTRA_PACKAGE_NAME))
	}

	/**
	 * The failure named by the INSTALL_FAILED_* code that opens PackageInstaller's status message,
	 * when it is one the public status cannot tell apart: a downgrade arrives as
	 * STATUS_FAILURE_INVALID on some devices, and every incompatibility as one status. The message
	 * format is not public API, so anything unrecognised falls back to the status.
	 *
	 * @param message the broadcast's EXTRA_STATUS_MESSAGE, if any.
	 * @return the matching failure, or null to fall back to the status.
	 */
	private fun failureForReason(message: String?): InstallationOutcome.Failure? {
		val reason = message?.takeIf { it.startsWith(REASON_PREFIX) }?.substringBefore(':')?.trim()
		return when (reason) {
			"INSTALL_FAILED_VERSION_DOWNGRADE" -> InstallationOutcome.Failure.Downgrade
			"INSTALL_FAILED_MISSING_SHARED_LIBRARY" -> InstallationOutcome.Failure.MissingSharedLibrary
			"INSTALL_FAILED_OLDER_SDK" -> InstallationOutcome.Failure.DeviceSdkTooOld
			"INSTALL_FAILED_NO_MATCHING_ABIS" -> InstallationOutcome.Failure.NoMatchingAbi
			"INSTALL_FAILED_MISSING_FEATURE" -> InstallationOutcome.Failure.MissingFeature
			else -> null
		}
	}

	// STATUS_FAILURE_TIMEOUT is a compile-time constant; platforms that predate it never send it.
	@SuppressLint("InlinedApi")
	private fun failureFor(
		status: Int,
		packageName: String?,
	): InstallationOutcome.Failure =
		when (status) {
			PackageInstaller.STATUS_FAILURE_ABORTED -> {
				InstallationOutcome.Failure.Aborted
			}

			PackageInstaller.STATUS_FAILURE_BLOCKED -> {
				InstallationOutcome.Failure.Blocked
			}

			PackageInstaller.STATUS_FAILURE_CONFLICT -> {
				InstallationOutcome.Failure.Conflict(packageName?.takeIf { it.isNotBlank() })
			}

			PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
				InstallationOutcome.Failure.Incompatible
			}

			PackageInstaller.STATUS_FAILURE_INVALID -> {
				InstallationOutcome.Failure.Invalid
			}

			PackageInstaller.STATUS_FAILURE_STORAGE -> {
				InstallationOutcome.Failure.Storage
			}

			PackageInstaller.STATUS_FAILURE_TIMEOUT -> {
				InstallationOutcome.Failure.Timeout
			}

			// STATUS_FAILURE, a missing status, and any code newer than this build.
			else -> {
				InstallationOutcome.Failure.Unknown
			}
		}

	/**
	 * Returns the conflicting package name when an ordinary (non-Quick-Build) install fails with
	 * [PackageInstaller.STATUS_FAILURE_CONFLICT], so the caller can prompt the user to uninstall
	 * the app signed with a different key.
	 */
	@JvmStatic
	fun conflictPackage(intent: Intent?): String? {
		if (intent == null || intent.action != InstallationResultReceiver.ACTION_INSTALL_STATUS) {
			return null
		}
		val extras = intent.extras ?: return null
		if (extras.getInt(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE) != PackageInstaller.STATUS_FAILURE_CONFLICT) {
			return null
		}
		if (extras.getBoolean(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, false)) {
			return null
		}
		return extras.getString(PackageInstaller.EXTRA_PACKAGE_NAME)?.takeIf { it.isNotBlank() }
	}

	@JvmStatic
	fun createUninstallIntent(packageName: String): Intent = Intent(Intent.ACTION_DELETE, Uri.fromParts("package", packageName, null))
}
