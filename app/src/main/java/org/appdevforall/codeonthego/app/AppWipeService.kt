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
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import com.termux.app.TermuxService
import com.termux.shared.termux.TermuxConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.BuildConfig
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.git.core.GitCredentialsManager
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.preferences.internal.GeneralPreferences
import org.appdevforall.codeonthego.preferences.internal.GitPreferences
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.quickbuild.EnvironmentQuickBuildPaths
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.security.AppProcessKiller
import org.appdevforall.codeonthego.security.GradleCacheDirs
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.security.LauncherAliasManager
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.security.NeutralizationMarker
import org.appdevforall.codeonthego.security.SecurityOverride
import org.appdevforall.codeonthego.security.WipeManager
import org.appdevforall.codeonthego.security.WipePlan
import org.appdevforall.codeonthego.security.WipeService
import org.appdevforall.codeonthego.security.WipeTeardown
import org.appdevforall.codeonthego.services.builder.BuildOutputLocation
import org.appdevforall.codeonthego.utils.Environment
import java.io.File
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * The `:app` implementation of [WipeService] (ADFA-6510). It resolves the real on-device paths, tears
 * down the IDE's runtime holds, presents the disguise, and runs [WipeManager] on the app-scoped
 * coroutine with [Dispatchers.IO] (which outlives the activity it finishes). Honours the
 * `/sdcard/Download/CodeOnTheGo.nowipe` dry-run override (debug-only dev/QA scaffold; remove before GA).
 */
class AppWipeService(
	private val app: Context,
) : WipeService {
	// Guards against a second circle (on the just-shown disguise) starting a concurrent wipe before the
	// first finishes blanking the prefs.
	private val gate = WipeGate()

	override fun trigger(activity: Activity) {
		// The /sdcard/Download/CodeOnTheGo.nowipe override is honoured only in debug builds, so a
		// dropped file can never silently no-op a real wipe in a release build (F02).
		val dryRun = BuildConfig.DEBUG && SecurityOverride.isWipeDryRun()
		if (!gate.tryStart()) return
		// The install is neutralized from here on. The answer kept in memory must say so before the
		// wipe's last step clears the hidden flag (ADFA-7585).
		if (!dryRun) Neutralization.markNeutralized(app)

		// Present the disguise immediately (reuse Instant Hide's presentation): the Code Breaker game
		// covers the screen while the destroy pass runs behind it. Shown in dry-run too, so the whole
		// flow is exercised; the exit gesture restores it since dry-run writes no marker.
		// Nothing from here to launchWipe may throw: the gate is taken and the install counts as
		// neutralized, so a throw would leave the work in place, with later gestures stopped at the gate.
		// A real wipe logs nothing, not even a failure here: the stack trace would name the wipe.
		val quiet = !dryRun
		runCatching { SecurityPreferences.isHiddenStateActive = true }
			.onFailure { e -> if (!quiet) Log.w(TAG, "Failed to record the hidden state", e) }
		runCatching { LauncherAliasManager.setStealthMode(activity, true, quiet) }
		// As a hide does: floating windows and notifications outlive the activity and would show the IDE
		// over the disguise until the teardown below reaches them.
		InstantHide.hideOutsideActivities(app, quiet)
		showDisguise(activity, quiet)

		// File IO + build cancel: off the main thread, on the app scope so it survives the finished activity.
		// The cast holds: IDEApplication creates this service with itself.
		gate.launchWipe((app as IDEApplication).coroutineScope, dryRun) {
			try {
				runWipe(dryRun)
			} finally {
				if (!dryRun) {
					Neutralization.markWipeEnded(app)
					CredentialProtectedApplicationLoader.wipeEnded()
				}
			}
		}
	}

	/**
	 * Shows the disguise. If it cannot start, the failure is caught so that the wipe still starts; [quiet]
	 * drops its log. The IDE screen then stays up while the wipe runs: finishing it would resume another
	 * IDE screen, whose own redirect to the disguise is not guarded and would fail the same way. A later
	 * resume of the screen left up, before the wipe ends, can still do that.
	 */
	@VisibleForTesting
	internal fun showDisguise(
		activity: Activity,
		quiet: Boolean,
	) {
		runCatching { InstantHide.showDisguise(activity, InstantHide.newDisguiseIntent(activity), quiet) }
			.onFailure { e -> if (!quiet) Log.w(TAG, "Failed to show the disguise", e) }
	}

	private suspend fun runWipe(dryRun: Boolean) {
		runCatching { Environment.init(app) }
		// WipeManager logs in a dry run only: a real wipe leaves no line in logcat.
		val result = WipeManager.wipe(buildPlan(), teardown(dryRun), dryRun) { line -> Log.w(TAG, line) }
		if (dryRun) {
			// Advisory in dry-run only (QA). A real wipe shows nothing user-visible: a toast would
			// pop over the disguise and announce the wipe to anyone watching the seized device (F01).
			withContext(Dispatchers.Main) {
				Toast
					.makeText(
						app,
						"Instant Wipe dry run: ${result.enumeratedTargets.size} target(s), nothing deleted",
						Toast.LENGTH_LONG,
					).show()
			}
		}
	}

	@VisibleForTesting
	internal fun buildPlan(): WipePlan {
		val db = app.getDatabasePath(RECENTS_DB)
		val dbFiles = listOf(db, File(db.path + "-wal"), File(db.path + "-shm"))
		return WipePlan(
			// The user's source plus the small Recents DB files (sensitive metadata: project
			// names/paths). The DB is closed first in a real wipe (see teardown), so shredding its files
			// carries no open-fd hazard. The build and .gradle folders Gradle makes inside each project
			// are fast-deleted so the shred stays fast on a multi-GB workspace. The IDE's .cg folder is
			// shredded: it is small, and its editor state names the user's files.
			// The crash log beside the projects folder holds stack traces, which name projects and files.
			secureTargets = listOf(projectsRoot(), CredentialProtectedApplicationLoader.crashLog()) + dbFiles,
			isSecureTargetCache = GradleCacheDirs::isCache,
			// The terminal's home folder: the user's shell history, SSH keys, git config and anything
			// cloned there, with the IDE's own folder and Gradle's beside them. A wiped install never runs
			// the IDE again, so the SDK in it need not survive. Build output lives outside the projects
			// since ADFA-4930, and Quick Build's scratch beside it; both hold the compiled app, and the
			// build output's folder names carry the project names. The plugins keep their files, data and
			// secrets in theirs; it is deleted, not overwritten, as the plugins still loaded run code
			// mapped from it, and overwriting that would crash the app partway through the wipe. The
			// databases folder holds the code indexes, which name the user's classes and projects; it goes
			// after the shred of the Recents DB in it. Install staging (`temp`) can hold a plugin built from
			// the user's project; it is deleted, not overwritten, as an install may still be reading it. The
			// plugins' state, crash counts, icons and native libraries name them (deleted, not overwritten:
			// the libraries are mapped). The cache holds the build's log. The terminal's prefix goes last, as it is large and almost all
			// packages: the system git config (`git config --system`) is in its etc, and its tmp can hold
			// a clone.
			fastDeleteTargets =
				listOf(Environment.HOME ?: File(app.filesDir, "home")) +
					File(app.noBackupFilesDir, BuildOutputLocation.DIR_NAME) +
					EnvironmentQuickBuildPaths(app).projectScratchRoot +
					File(app.filesDir, "plugins") +
					db.parentFile!! +
					File(app.filesDir, "temp") +
					File(app.filesDir, "plugin_states.properties") +
					File(app.filesDir, "plugin_crash_counts.properties") +
					File(app.dataDir, "app_plugin_icons") +
					File(app.dataDir, "app_plugin_build_libs") +
					File(app.dataDir, "app_plugin_native_libs") +
					app.cacheDir +
					(Environment.PREFIX ?: File(app.filesDir, "usr")),
			markerFiles = listOf(NeutralizationMarker.pipFile(app), NeutralizationMarker.pip2File(app)),
		)
	}

	/**
	 * Removes what opens the user's accounts or names their work outside the wiped folders: the saved Git
	 * login, the settings that name a project, a file or the Git author, every other settings file, and
	 * every Keystore key the app holds, so no copy of a secret left on the flash can be read. Each is on
	 * disk when this returns. A real wipe runs it once the other processes are gone and the project is
	 * closed, before the shred, which can run for minutes, and again after it.
	 */
	internal fun clearAccounts() {
		runCatching { GitCredentialsManager(app).destroy() }
		runCatching {
			SecurityPreferences.wipe(
				GitPreferences.GIT_USER_NAME,
				GitPreferences.GIT_USER_EMAIL,
				GeneralPreferences.LAST_OPENED_PROJECT,
				EditorHandlerActivity.PREF_KEY_OPEN_FILES_CACHE,
				EditorHandlerActivity.PREF_KEY_OPEN_PLUGIN_TABS,
			)
		}
		// Every other settings file goes whole: Quick Build's history is keyed by project path, and a
		// plugin can keep settings and secrets under any name. The main one keeps the security settings,
		// which the wipe blanks last.
		val main = "${app.packageName}_preferences"
		File(app.filesDir.parentFile, "shared_prefs")
			.list()
			.orEmpty()
			.map { it.removeSuffix(".xml") }
			.filter { it != main }
			.forEach { name ->
				runCatching {
					app
						.getSharedPreferences(name, Context.MODE_PRIVATE)
						.edit()
						.clear()
						.commit()
				}
			}
		runCatching {
			val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
			keyStore.aliases().toList().forEach { alias -> runCatching { keyStore.deleteEntry(alias) } }
		}
	}

	internal fun teardown(dryRun: Boolean): WipeTeardown =
		object : WipeTeardown {
			override fun stopEverything() {
				// Cancel any in-progress Gradle build (async; fire-and-forget). Null when not running.
				runCatching {
					val build = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
					if (build != null && build.isBuildInProgress) build.cancelCurrentBuild()
				}
				// Stop the Termux session (delivered via startService; the service stops itself).
				runCatching {
					app.startService(
						Intent(app, TermuxService::class.java).apply {
							action = TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_STOP_SERVICE
						},
					)
				}
				// Kill the app's other processes -- the tooling server, the Gradle daemons, the Termux shells
				// and what they started -- so none writes into a target after the wipe passes it. The
				// requests above are asynchronous; this is not: it waits, up to 2 s, until they have exited.
				runCatching { AppProcessKiller.killOthers() }
				// Release the open project's in-memory state (does not touch files).
				runCatching { IProjectManager.getInstance().destroy() }
				// Close the Recents Room DB before its files are shredded, so no connection holds or
				// rewrites them. Real wipe only: afterwards the app is neutralized and the IDE -- the
				// DB's only user -- never runs again, so the now-closed cached instance is never touched.
				// Skipped in dry-run, where the app keeps running and still uses the DB.
				if (!dryRun) {
					runCatching {
						val db = RecentProjectRoomDatabase.getDatabase(app, MainScope())
						if (db.isOpen) db.close()
					}
					clearAccounts()
				}
			}

			override fun resetBookkeeping() {
				runCatching { GeneralPreferences.lastOpenedProject = GeneralPreferences.NO_OPENED_PROJECT }
			}

			override fun clearPreferences() {
				// Again: code still running in this process, a plugin's for one, can write settings back
				// during the shred.
				clearAccounts()
				SecurityPreferences.clearAll()
			}
		}

	companion object {
		private const val TAG = "AppWipeService"
		private const val RECENTS_DB = "RecentProject_database"
	}
}

/**
 * Lets one wipe run at a time. A real wipe keeps it for good: the install is neutralized, and a new
 * process makes a new one. A dry run gives it back when it ends, so QA can run another.
 */
internal class WipeGate {
	private val running = AtomicBoolean(false)

	fun tryStart(): Boolean = running.compareAndSet(false, true)

	/** Runs [wipe] on [scope], after [tryStart]. A dry run gives the gate back when it ends, however it ends. */
	fun launchWipe(
		scope: CoroutineScope,
		dryRun: Boolean,
		context: CoroutineContext = Dispatchers.IO,
		wipe: suspend () -> Unit,
	): Job =
		scope.launch(context) {
			try {
				wipe()
			} finally {
				end(dryRun)
			}
		}

	private fun end(dryRun: Boolean) {
		if (dryRun) running.set(false)
	}
}
