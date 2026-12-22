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
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.preferences.internal.GeneralPreferences
import org.appdevforall.codeonthego.preferences.internal.GitPreferences
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.FileUtil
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
	fun `the wipe deletes the terminal's home folder`() {
		val saved = Environment.HOME
		Environment.HOME = File(context.filesDir, "home")
		try {
			assertThat(AppWipeService(context).buildPlan().fastDeleteTargets).contains(File(context.filesDir, "home"))
		} finally {
			Environment.HOME = saved
		}
	}

	@Test
	fun `the wipe deletes the terminal's home folder even when the folders were not set up`() {
		val saved = Environment.HOME
		Environment.HOME = null
		try {
			assertThat(AppWipeService(context).buildPlan().fastDeleteTargets).contains(File(context.filesDir, "home"))
		} finally {
			Environment.HOME = saved
		}
	}

	@Test
	fun `the wipe deletes the cache, and the terminal's prefix last, set up or not`() {
		val saved = Environment.PREFIX
		try {
			// Its etc holds the system git config, and its tmp can hold a clone.
			Environment.PREFIX = File(context.filesDir, "usr")
			val targets = AppWipeService(context).buildPlan().fastDeleteTargets
			assertThat(targets).contains(context.cacheDir)
			assertThat(targets.last()).isEqualTo(File(context.filesDir, "usr"))
			Environment.PREFIX = null
			assertThat(AppWipeService(context).buildPlan().fastDeleteTargets.last()).isEqualTo(File(context.filesDir, "usr"))
		} finally {
			Environment.PREFIX = saved
		}
	}

	@Test
	fun `the wipe shreds the crash log, whose stack traces name projects and files`() {
		assertThat(AppWipeService(context).buildPlan().secureTargets)
			.contains(File(FileUtil.getExternalStorageDir(), "idelog.txt"))
	}

	@Test
	fun `the wipe deletes the plugins without overwriting the code they still run`() {
		val plan = AppWipeService(context).buildPlan()
		// Each plugin's files, data and secrets are in its folder there.
		assertThat(plan.fastDeleteTargets).contains(File(context.filesDir, "plugins"))
		// Loaded plugins run code mapped from it: overwriting it in place would crash the app mid-wipe.
		assertThat(plan.secureTargets).doesNotContain(File(context.filesDir, "plugins"))
	}

	@Test
	fun `the wipe deletes the databases, whose code indexes name the user's classes and projects`() {
		val plan = AppWipeService(context).buildPlan()
		assertThat(plan.fastDeleteTargets).contains(context.getDatabasePath("jvm_module_output_symbol_index.db").parentFile)
	}

	@Test
	fun `the wipe deletes install staging without overwriting what an install may still read`() {
		val plan = AppWipeService(context).buildPlan()
		// It can hold a plugin built from the user's project.
		assertThat(plan.fastDeleteTargets).contains(File(context.filesDir, "temp"))
		// An install may have it mapped: overwriting it in place would crash the app mid-wipe.
		assertThat(plan.secureTargets).doesNotContain(File(context.filesDir, "temp"))
	}

	@Test
	fun `the wipe deletes the plugins' bookkeeping, icons and libraries, which name the user's plugins`() {
		val plan = AppWipeService(context).buildPlan()
		assertThat(plan.fastDeleteTargets).containsAtLeast(
			File(context.filesDir, "plugin_states.properties"),
			File(context.filesDir, "plugin_crash_counts.properties"),
			File(context.dataDir, "app_plugin_icons"),
			File(context.dataDir, "app_plugin_build_libs"),
			File(context.dataDir, "app_plugin_native_libs"),
		)
	}

	@Test
	fun `settings written back during the shred are cleared at its end`() {
		val service = AppWipeService(context)
		service.clearAccounts()
		// A plugin still running in this process, for one.
		prefs("AgentPrefs").edit().putString("last_prompt", "fix /sdcard/CodeOnTheGoProjects/MyApp").commit()

		service.teardown(dryRun = false).clearPreferences()

		assertThat(prefs("AgentPrefs").all).isEmpty()
	}

	@Test
	fun `the wipe deletes the projects folder even when the folders were not set up`() {
		val saved = Environment.PROJECTS_DIR
		Environment.PROJECTS_DIR = null
		try {
			assertThat(AppWipeService(context).buildPlan().secureTargets).contains(projectsRoot())
		} finally {
			Environment.PROJECTS_DIR = saved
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

	// What a wipe must remove: the Git login as GitCredentialsManager stores it (saving goes through the
	// Android Keystore, which Robolectric lacks), settings that name the user's work, Quick Build's
	// history, a plugin's secrets, and a file a plugin opened under a name of its choosing.
	private fun seedAccounts() {
		context
			.getSharedPreferences("git_credentials_prefs", Context.MODE_PRIVATE)
			.edit()
			.apply { listOf("git_username_iv", "git_username_data", "git_token_iv", "git_token_data").forEach { putString(it, "x") } }
			.commit()
		GitPreferences.userName = "Ada"
		GitPreferences.userEmail = "ada@example.com"
		GeneralPreferences.lastOpenedProject = "/sdcard/CodeOnTheGoProjects/MyApp"
		PreferenceManager
			.getDefaultSharedPreferences(context)
			.edit()
			.putString(EditorHandlerActivity.PREF_KEY_OPEN_FILES_CACHE, "/sdcard/CodeOnTheGoProjects/MyApp/Secret.kt")
			.commit()
		prefs("quick_build_mode").edit().putBoolean("/sdcard/CodeOnTheGoProjects/MyApp::hasUsedQuickBuild", true).commit()
		prefs("plugin_org.example.ai_secrets").edit().putString("api_token", "x").commit()
		prefs("AgentPrefs").edit().putString("last_prompt", "fix /sdcard/CodeOnTheGoProjects/MyApp").commit()
	}

	private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)

	@Test
	fun `a wipe clears every settings file but the main one, whose other settings it keeps`() {
		seedAccounts()
		// The main file holds the security settings, which the wipe blanks last.
		PreferenceManager
			.getDefaultSharedPreferences(context)
			.edit()
			.putBoolean("unrelated", true)
			.commit()

		AppWipeService(context).clearAccounts()

		listOf("git_credentials_prefs", "quick_build_mode", "plugin_org.example.ai_secrets", "AgentPrefs").forEach {
			assertWithMessage(it).that(prefs(it).all).isEmpty()
		}
		assertThat(PreferenceManager.getDefaultSharedPreferences(context).getBoolean("unrelated", false)).isTrue()
	}

	@Test
	fun `a wipe removes the settings that name the user's work from the real settings`() {
		seedAccounts()

		AppWipeService(context).clearAccounts()

		assertThat(GitPreferences.userName).isNull()
		assertThat(GeneralPreferences.lastOpenedProject).isEqualTo(GeneralPreferences.NO_OPENED_PROJECT)
		// The real settings, which prefManager may not be over in a process started before the first unlock.
		assertThat(PreferenceManager.getDefaultSharedPreferences(context).all.keys).containsNoneOf(
			GitPreferences.GIT_USER_NAME,
			GitPreferences.GIT_USER_EMAIL,
			GeneralPreferences.LAST_OPENED_PROJECT,
			EditorHandlerActivity.PREF_KEY_OPEN_FILES_CACHE,
		)
	}

	@Test
	fun `clearing the accounts logs nothing`() {
		seedAccounts()
		ShadowLog.clear()

		AppWipeService(context).clearAccounts()

		// A real wipe leaves no line in logcat: the event bus logs a settings event that nothing hears.
		assertThat(ShadowLog.getLogs()).isEmpty()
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
