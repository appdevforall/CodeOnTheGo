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
import android.util.Log
import androidx.annotation.VisibleForTesting
import org.appdevforall.codeonthego.BuildConfig
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.GradleCacheDirs
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.security.LauncherAliasManager
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.security.NeutralizationMarker
import org.appdevforall.codeonthego.security.SecurityOverride
import org.appdevforall.codeonthego.security.WipePlan
import org.appdevforall.codeonthego.security.WipeService
import org.appdevforall.codeonthego.security.Wiper
import java.io.File
import java.security.KeyStore

/**
 * The `:app` implementation of [WipeService] (ADFA-6510). The trigger marks the install wiped and starts
 * the disguise, whose own process runs [Wiper]: it ends every other process of the app, this one
 * included, then destroys what [plan] names. Honours the `/sdcard/Download/CodeOnTheGo.nowipe` dry-run
 * override (debug-only dev/QA scaffold; remove before GA).
 */
class AppWipeService(
	private val app: Context,
) : WipeService {
	override fun trigger(activity: Activity) {
		// The /sdcard/Download/CodeOnTheGo.nowipe override is honoured only in debug builds, so a
		// dropped file can never silently no-op a real wipe in a release build (F02).
		val dryRun = BuildConfig.DEBUG && SecurityOverride.isWipeDryRun()
		// A real wipe logs nothing, not even a failure here: the stack trace would name the wipe.
		val quiet = !dryRun
		if (!dryRun) {
			// First, on disk: however the wipe ends, the install is the disguise for good, and the
			// disguise wipes it again each time it starts (Wiper).
			Neutralization.markNeutralized(app)
			NeutralizationMarker.write(app)
		}
		runCatching { SecurityPreferences.isHiddenStateActive = true }
			.onFailure { e -> if (!quiet) Log.w(TAG, "Failed to record the hidden state", e) }
		runCatching { LauncherAliasManager.setStealthMode(activity, true, quiet) }
		// As a hide does: the floating windows draw over other apps and would show the IDE over the
		// disguise until its process ends this one.
		InstantHide.hideOutsideActivities(app, quiet)
		showDisguise(activity, dryRun)
	}

	/** Starts the wipe in this process. A test replaces it. */
	@VisibleForTesting
	internal var startWipe: (app: Context, dryRun: Boolean) -> Unit = Wiper::start

	/**
	 * Starts the disguise, which wipes in its own process. If it cannot start, the wipe runs here, behind
	 * the IDE screen it leaves up.
	 */
	@VisibleForTesting
	internal fun showDisguise(
		activity: Activity,
		dryRun: Boolean,
	) {
		runCatching { InstantHide.showDisguise(activity, Wiper.intent(activity, dryRun), quiet = !dryRun) }
			.onFailure { e ->
				if (dryRun) Log.w(TAG, "Failed to show the disguise", e)
				startWipe(app, dryRun)
			}
	}

	override fun plan(): WipePlan {
		val db = app.getDatabasePath(RECENTS_DB)
		val deviceProtected = runCatching { app.createDeviceProtectedStorageContext().dataDir }.getOrNull()

		// Android/data, Android/obb and Android/media hold the app's files on shared storage. The last has no
		// replacement for an app's own folder.
		@Suppress("DEPRECATION")
		val shared =
			runCatching {
				(app.getExternalFilesDirs(null).map { it?.ownFolder() } + app.obbDirs + app.externalMediaDirs)
			}.getOrNull().orEmpty()
		return WipePlan(
			// The user's work, overwritten before it goes: the projects folder, the crash log beside it
			// (its stack traces name projects and files) and the Recents DB, which names the projects. The
			// build and .gradle folders Gradle makes in each project are deleted without the overwrite,
			// which would take minutes on a large workspace for nothing of the user's.
			secureTargets =
				listOf(projectsRoot(), CredentialProtectedApplicationLoader.crashLog()) +
					listOf(db, File(db.path + "-wal"), File(db.path + "-shm")),
			isSecureTargetCache = GradleCacheDirs::isCache,
			// Then everything else the app keeps: the settings, the saved Git login, the terminal's home and
			// prefix, the code indexes, the build output, the plugins and their data, the caches.
			emptied = (listOf(app.dataDir) + listOfNotNull(deviceProtected) + shared).filterNotNull().distinct(),
			keep = setOf(NeutralizationMarker.pipFile(app), NeutralizationMarker.pip2File(app)),
			forgetKeys = ::forgetKeys,
		)
	}

	// Android/data/<package>, which holds files/ and cache/: the app's own folder, when it is named for it.
	private fun File.ownFolder(): File = parentFile?.takeIf { it.name == app.packageName } ?: this

	/** Deletes every Keystore key the app holds, so what they encrypted, the saved Git login, can never be read. */
	private fun forgetKeys() {
		val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
		keyStore.aliases().toList().forEach { alias -> runCatching { keyStore.deleteEntry(alias) } }
	}

	companion object {
		private const val TAG = "AppWipeService"
		private const val RECENTS_DB = "RecentProject_database"
	}
}
