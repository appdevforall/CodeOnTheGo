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

import androidx.annotation.StringRes
import org.appdevforall.codeonthego.R

/** What the editor should do with one PackageInstaller status broadcast. */
sealed interface InstallationOutcome {
	/** The app was installed and should be launched. */
	data class Success(
		val packageName: String,
	) : InstallationOutcome

	/**
	 * Nothing for the editor to do: the system confirm screen was opened, Quick Build
	 * owns this result, or the broadcast was malformed.
	 */
	object NoAction : InstallationOutcome

	/** The install failed; [messageRes] explains why to the user. */
	sealed class Failure(
		@param:StringRes val messageRes: Int,
	) : InstallationOutcome {
		object Aborted : Failure(R.string.msg_install_failed_aborted)

		object Blocked : Failure(R.string.msg_install_failed_blocked)

		data class Conflict(
			val packageName: String?,
		) : Failure(R.string.msg_install_failed_conflict)

		object Incompatible : Failure(R.string.msg_install_failed_incompatible)

		/** A higher versionCode of the app is already installed. */
		object Downgrade : Failure(R.string.msg_install_failed_downgrade)

		/** The manifest requires a `uses-library` this device does not have. */
		object MissingSharedLibrary : Failure(R.string.msg_install_failed_missing_shared_library)

		/** The app's minSdk is higher than this device's API level. */
		object DeviceSdkTooOld : Failure(R.string.msg_install_failed_older_sdk)

		/** The APK has native code for none of this device's ABIs. */
		object NoMatchingAbi : Failure(R.string.msg_install_failed_no_matching_abis)

		/** The manifest requires a `uses-feature` this device does not have. */
		object MissingFeature : Failure(R.string.msg_install_failed_missing_feature)

		object Invalid : Failure(R.string.msg_install_failed_invalid)

		object Storage : Failure(R.string.msg_install_failed_storage)

		object Timeout : Failure(R.string.msg_install_failed_timeout)

		object Unknown : Failure(R.string.msg_install_failed_unknown)
	}
}
