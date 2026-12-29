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
import android.util.Log
import androidx.annotation.VisibleForTesting
import org.appdevforall.codeonthego.BuildConfig
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.launchershortcuts.ShortcutIds
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.GradleCacheDirs
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.security.LauncherAliasManager
import org.appdevforall.codeonthego.security.MediaIndex
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.security.NeutralizationMarker
import org.appdevforall.codeonthego.security.SecurityOverride
import org.appdevforall.codeonthego.security.WipeJob
import org.appdevforall.codeonthego.security.WipePlan
import org.appdevforall.codeonthego.security.WipeService
import org.appdevforall.codeonthego.security.Wiper
import org.appdevforall.codeonthego.security.WiperLink
import org.appdevforall.codeonthego.security.WiperService
import java.io.File
import java.security.KeyStore

/**
 * The `:app` implementation of [WipeService] (ADFA-6510). The trigger marks the install wiped, starts
 * the disguise and tells the wiper, loaded in a process of its own ([WiperService]), which runs [Wiper]:
 * it ends every other process of the app but the game's, this one included, then destroys what [plan]
 * names. Honours the `/sdcard/Download/CodeOnTheGo.nowipe` dry-run
 * override (debug-only dev/QA scaffold; remove before GA).
 */
class AppWipeService(
	private val app: Context,
) : WipeService {
	override fun trigger(context: Context) {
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
		// The launcher shortcuts go before the alias swap, while nothing has failed yet, and before the wipe
		// deletes the recent-projects database they are built from (ADFA-7375).
		InstantHide.conceal(app, quiet)
		runCatching { LauncherAliasManager.setStealthMode(context, true, quiet) }
		// As a hide does: the floating windows draw over other apps and would show the IDE over the
		// disguise until its process ends this one.
		InstantHide.hideOutsideActivities(app, quiet)
		showDisguise(context, dryRun)
	}

	/** Starts the wipe in this process. A test replaces it. */
	@VisibleForTesting
	internal var startWipe: (app: Context, dryRun: Boolean) -> Unit = Wiper::start

	/** Schedules [WipeJob], which wipes in the wiper's process; returns whether it could. A test replaces it. */
	@VisibleForTesting
	internal var scheduleWipeJob: (Context) -> Boolean = WipeJob::schedule

	/** Tells the loaded wiper to wipe; returns whether the message went. A test replaces it. */
	@VisibleForTesting
	internal var tellWiper: () -> Boolean = WiperLink::wipe

	/**
	 * Starts the disguise, then for a real wipe tells the loaded wiper and schedules [WipeJob], which wipes
	 * in the wiper's process too, and so also when the wiper was not loaded. The disguise hands the wipe to
	 * the wiper as well, or runs it itself when the wiper does not answer. Only if none of these can does
	 * the wipe run here, behind the IDE screen it leaves up: a wipe there ends this process.
	 */
	@VisibleForTesting
	internal fun showDisguise(
		context: Context,
		dryRun: Boolean,
	) {
		// Android can refuse the game without throwing, as when the screen is off: that is no game either.
		val shown =
			runCatching { InstantHide.showDisguise(context, Wiper.intent(context, dryRun), quiet = !dryRun) }
				.onFailure { e -> if (dryRun) Log.w(TAG, "Failed to show the disguise", e) }
				.getOrDefault(false)
		// After the game is asked for: the wiper ends this process at once.
		val told = !dryRun && runCatching { tellWiper() }.getOrDefault(false)
		val scheduled = !dryRun && scheduleWipeJob(app)
		if (!shown && !told && !scheduled) startWipe(app, dryRun)
	}

	override fun plan(): WipePlan {
		val db = app.getDatabasePath(RECENTS_DB)
		return WipePlan(
			// The user's work: the projects folder, the crash log beside it (its stack traces name projects
			// and files) and the Recents DB, which names the projects. The build and .gradle folders Gradle
			// makes in each project go last, being the biggest and nothing of the user's.
			// And what the IDE was deleting outside the projects folder as it ended (OutsideDeletes).
			secureTargets =
				listOf(projectsRoot(), CredentialProtectedApplicationLoader.crashLog()) +
					listOf(db, File(db.path + "-wal"), File(db.path + "-shm")) + OutsideDeletes.pending(app) +
					// The shortcut-id key too: without it, a shortcut still pinned to the home screen cannot be
					// matched to a project (ADFA-7375).
					File(app.noBackupFilesDir, ShortcutIds.KEY_FILE_NAME),
			isSecureTargetCache = GradleCacheDirs::isCache,
			bulkDelete = { target, caches -> MediaIndex.delete(app.contentResolver, target, caches) },
			// Then everything else the app keeps: the settings, the saved Git login, the terminal's home and
			// prefix, the code indexes, the build output, the plugins and their data, the caches.
			emptied = ownFolders(app),
			keep = setOf(NeutralizationMarker.pipFile(app), NeutralizationMarker.pip2File(app)),
			// Until the folders it names are gone: a wipe cut short finds them there again.
			last = listOf(OutsideDeletes.file(app)),
			finish = { OutsideDeletes.dropGone(app) },
			forgetKeys = ::forgetKeys,
			// The settings first: the Git name and email, the last project and its open files, the plugins'
			// settings.
			first = privateFolders(app).map { File(it, "shared_prefs") },
		)
	}

	/** Deletes every Keystore key the app holds, so what they encrypted, the saved Git login, can never be read. */
	private fun forgetKeys() {
		val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
		keyStore.aliases().toList().forEach { alias -> runCatching { keyStore.deleteEntry(alias) } }
	}

	companion object {
		private const val TAG = "AppWipeService"
		private const val RECENTS_DB = "RecentProject_database"

		private fun privateFolders(app: Context): List<File> =
			listOfNotNull(app.dataDir, runCatching { app.createDeviceProtectedStorageContext().dataDir }.getOrNull()).distinct()

		/** The app's own folders, each of which a wipe empties whole, whatever is in it. */
		fun ownFolders(app: Context): List<File> {
			// Android/data, Android/obb and Android/media hold the app's files on shared storage. The last has no
			// replacement for an app's own folder.
			@Suppress("DEPRECATION")
			val shared =
				runCatching {
					// Android/data/<package>, which holds files/ and cache/: the app's own folder, when it is named for it.
					val data = app.getExternalFilesDirs(null).map { dir -> dir?.parentFile?.takeIf { it.name == app.packageName } ?: dir }
					data + app.obbDirs + app.externalMediaDirs
				}.getOrNull().orEmpty()
			return (privateFolders(app) + shared).filterNotNull().distinct()
		}
	}
}
