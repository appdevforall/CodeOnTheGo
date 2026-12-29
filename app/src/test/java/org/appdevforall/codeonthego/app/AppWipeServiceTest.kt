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
import android.app.job.JobScheduler
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.CryptogramActivity
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.security.LauncherAliasManager
import org.appdevforall.codeonthego.security.NeutralizationMarker
import org.appdevforall.codeonthego.security.SecurityOverride
import org.appdevforall.codeonthego.security.WipeJob
import org.appdevforall.codeonthego.security.WipeManager
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.FileUtil
import org.appdevforall.codeonthego.utils.WipeProjectScope
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = BaseApplication::class)
class AppWipeServiceTest {
	private val context: Context = ApplicationProvider.getApplicationContext()

	@After
	fun restore() {
		NeutralizationMarker.pipFile(context).delete()
		NeutralizationMarker.pip2File(context).delete()
	}

	private fun plan() = AppWipeService(context).plan()

	@Test
	fun `the wipe shreds the projects folder, the crash log beside it and the Recents DB`() {
		val db = context.getDatabasePath("RecentProject_database")

		assertThat(plan().secureTargets).containsAtLeast(
			projectsRoot(),
			File(FileUtil.getExternalStorageDir(), "idelog.txt"),
			db,
			File(db.path + "-wal"),
			File(db.path + "-shm"),
		)
	}

	@Test
	fun `the wipe deletes the projects folder even when the folders were not set up`() {
		val saved = Environment.PROJECTS_DIR
		Environment.PROJECTS_DIR = null
		try {
			assertThat(plan().secureTargets).contains(projectsRoot())
		} finally {
			Environment.PROJECTS_DIR = saved
		}
	}

	@Test
	fun `the wipe deletes the launcher shortcuts' id key`() {
		val targets = plan().secureTargets
		assertThat(targets).contains(File(context.noBackupFilesDir, "quote.key"))
	}

	@Test
	fun `a wipe conceals the launcher shortcuts quietly, before the alias swap and before the disguise`() {
		triggerMocked(dryRun = false) { hiddenAtConceal ->
			verifyOrder {
				InstantHide.conceal(any(), true)
				LauncherAliasManager.setStealthMode(any(), true, any())
				InstantHide.showDisguise(any(), any(), any())
			}
			// The hidden flag is set first, so a failure from here on leaves the install hidden.
			assertThat(hiddenAtConceal).isTrue()
		}
	}

	@Test
	fun `a dry run conceals the launcher shortcuts with their failure logs on`() {
		triggerMocked(dryRun = true) {
			verify { InstantHide.conceal(any(), false) }
		}
	}

	/** Runs a trigger with its hide steps mocked and the wipe itself stubbed out; [assertions] gets the hidden flag the conceal saw. */
	private fun triggerMocked(
		dryRun: Boolean,
		assertions: (hiddenAtConceal: Boolean?) -> Unit,
	) {
		mockkObject(InstantHide, LauncherAliasManager, SecurityOverride)
		try {
			SecurityPreferences.isHiddenStateActive = false
			var hiddenAtConceal: Boolean? = null
			every { SecurityOverride.isWipeDryRun() } returns dryRun
			every { InstantHide.conceal(any(), any()) } answers { hiddenAtConceal = SecurityPreferences.isHiddenStateActive }
			every { InstantHide.hideOutsideActivities(any(), any()) } just Runs
			every { InstantHide.showDisguise(any(), any(), any()) } returns true
			every { LauncherAliasManager.setStealthMode(any(), any(), any()) } just Runs
			val activity = Robolectric.buildActivity(Activity::class.java).get()

			AppWipeService(context)
				.apply {
					startWipe = { _, _ -> }
					scheduleWipeJob = { true }
					tellWiper = { true }
				}.trigger(activity)

			assertions(hiddenAtConceal)
		} finally {
			SecurityPreferences.isHiddenStateActive = false
			unmockkObject(InstantHide, LauncherAliasManager, SecurityOverride)
		}
	}

	@Test
	fun `the wipe fast-deletes Gradle's folders and shreds the IDE's cg folder`() {
		val project = File(context.cacheDir, "wipe-plan-test/MyApp").apply { mkdirs() }
		File(project, "settings.gradle.kts").writeText("")
		val isCache = plan().isSecureTargetCache

		assertThat(isCache(File(project, ".gradle").apply { mkdirs() })).isTrue()
		assertThat(isCache(File(project, "build").apply { mkdirs() })).isTrue()
		assertThat(isCache(File(project, ".cg").apply { mkdirs() })).isFalse()
	}

	@Test
	fun `the wipe empties all the app's storage, on the phone and on shared storage, and keeps only the markers`() {
		val plan = plan()

		assertThat(plan.emptied).containsAtLeast(
			context.dataDir,
			context.createDeviceProtectedStorageContext().dataDir,
			sharedFolder(),
		)
		assertThat(plan.keep).containsExactly(NeutralizationMarker.pipFile(context), NeutralizationMarker.pip2File(context))
	}

	@Test
	fun `every folder the wipe empties may hold a project while Instant Wipe is on, however its path is written`() {
		val home = File(Environment.DEFAULT_HOME, "MyApp")

		val projects = plan().emptied.map { File(it, "MyApp") } + home

		assertThat(projects.filterNot { WipeProjectScope.allows(it, wipeArmed = true) }).isEmpty()
		assertThat(WipeProjectScope.allows(File("/sdcard/Work/MyApp"), wipeArmed = true)).isFalse()
	}

	@Test
	fun `a real wipe of the plan leaves nothing of the app's own storage but the markers`() {
		// The Git login and author, a plugin's secrets, the terminal's home, a code index.
		context
			.getSharedPreferences("git_credentials_prefs", Context.MODE_PRIVATE)
			.edit()
			.putString("git_token_data", "x")
			.commit()
		PreferenceManager
			.getDefaultSharedPreferences(context)
			.edit()
			.putString("git_user_name", "Ada")
			.commit()
		context
			.getSharedPreferences("plugin_org.example.ai_secrets", Context.MODE_PRIVATE)
			.edit()
			.putString("api_token", "x")
			.commit()
		File(context.filesDir, "home/.ssh/id_ed25519").apply { parentFile!!.mkdirs() }.writeText("key")
		context.getDatabasePath("jvm_module_output_symbol_index.db").apply { parentFile!!.mkdirs() }.writeText("rows")
		File(context.getExternalFilesDir(null), "log.txt").writeText("MyApp")
		NeutralizationMarker.write(context)

		WipeManager.wipe(plan(), dryRun = false)

		val left =
			context.dataDir
				.walkTopDown()
				.filter { it.isFile }
				.toList()
		assertThat(left).containsExactly(NeutralizationMarker.pipFile(context), NeutralizationMarker.pip2File(context))
		assertThat(sharedFolder().list().orEmpty().toList()).isEmpty()
	}

	// Android/data/<package> on a phone; Robolectric puts the files folder elsewhere, beside other things.
	private fun sharedFolder(): File {
		val files = context.getExternalFilesDir(null)!!
		return files.parentFile!!.takeIf { it.name == context.packageName } ?: files
	}

	@Test
	fun `the wipe deletes what the IDE was deleting outside the projects folder as it ended`() {
		val outside = File("/sdcard/Work/App")

		val plan = OutsideDeletes.during(context, listOf(outside)) { AppWipeService(context).plan() }

		assertThat(plan.secureTargets).contains(outside)
		assertThat(AppWipeService(context).plan().secureTargets).doesNotContain(outside)
	}

	@Test
	fun `once the wipe has run, the list keeps only the folders outside the projects that survived it`() {
		val gone = File(context.cacheDir, "Gone")
		val survived = File(context.cacheDir, "Survived").apply { mkdirs() }
		runCatching { OutsideDeletes.during(context, listOf(gone, survived)) { error("ended by the wipe") } }

		AppWipeService(context).plan().finish()

		assertThat(OutsideDeletes.pending(context)).containsExactly(survived)
	}

	@Test
	fun `the wipe empties the settings first, on the phone's both storages`() {
		val plan = AppWipeService(context).plan()

		val storages = listOf(context.dataDir, context.createDeviceProtectedStorageContext().dataDir).distinct()
		assertThat(plan.first).containsExactlyElementsIn(storages.map { File(it, "shared_prefs") })
	}

	@Test
	fun `a real trigger marks the install wiped and starts the disguise for the wipe`() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

		AppWipeService(context).trigger(activity)

		assertThat(NeutralizationMarker.isWiped(context)).isTrue()
		assertThat(SecurityPreferences.isHiddenStateActive).isTrue()
		val started = shadowOf(activity).nextStartedActivity
		assertThat(started.component).isEqualTo(ComponentName(context, CryptogramActivity::class.java))
		assertThat(started.extras!!.keySet()).contains("org.appdevforall.codeonthego.security.extra.WIPE")
		assertThat(activity.isFinishing).isTrue()
		// And the job that wipes in the disguise's process too, and keeps it running.
		val jobs = context.getSystemService(JobScheduler::class.java).allPendingJobs
		assertThat(jobs.map { it.service }).containsExactly(ComponentName(context, WipeJob::class.java))
	}

	@Test
	fun `a real trigger from the Application, as from a floating window with no screen up, starts the disguise too`() {
		AppWipeService(context).trigger(context)

		assertThat(NeutralizationMarker.isWiped(context)).isTrue()
		val started = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
		assertThat(started.component).isEqualTo(ComponentName(context, CryptogramActivity::class.java))
		assertThat(started.extras!!.keySet()).contains("org.appdevforall.codeonthego.security.extra.WIPE")
	}

	@Test
	fun `a dry run schedules no job, which would wipe for real, and after a restart too`() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

		AppWipeService(context).apply { startWipe = { _, _ -> } }.showDisguise(activity, dryRun = true)

		assertThat(context.getSystemService(JobScheduler::class.java).allPendingJobs).isEmpty()
	}

	@Test
	fun `a disguise that cannot start leaves the wipe to the wiper and the job, and runs it here only if neither can`() {
		val activity = Robolectric.buildActivity(NoDisguiseActivity::class.java).setup().get()
		val runs = mutableListOf<Boolean>()
		var scheduled = true
		var told = false
		var tells = 0
		val service =
			AppWipeService(context).apply {
				startWipe = { _, dryRun -> runs += dryRun }
				scheduleWipeJob = { scheduled }
				tellWiper = {
					tells++
					told
				}
			}

		fun logs() = ShadowLog.getLogsForTag("AppWipeService").map { it.msg }
		ShadowLog.clear()

		service.showDisguise(activity, dryRun = false)
		assertThat(runs).isEmpty()

		scheduled = false
		service.showDisguise(activity, dryRun = false)
		assertThat(runs).containsExactly(false)
		assertThat(logs()).isEmpty()

		// The loaded wiper took it.
		told = true
		service.showDisguise(activity, dryRun = false)
		assertThat(runs).containsExactly(false)
		assertThat(tells).isEqualTo(3)

		// A dry run tells no wiper and schedules no job: it runs here, and logs.
		scheduled = true
		service.showDisguise(activity, dryRun = true)
		assertThat(runs).containsExactly(false, true).inOrder()
		assertThat(tells).isEqualTo(3)
		assertThat(logs()).containsExactly("Failed to show the disguise")
	}

	@Test
	fun `a disguise Android refuses without an error counts as not started`() {
		// No task of the game's: Android started nothing, as for an app with no screen on.
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		val runs = mutableListOf<Boolean>()
		val service =
			AppWipeService(context).apply {
				startWipe = { _, dryRun -> runs += dryRun }
				scheduleWipeJob = { false }
				tellWiper = { false }
			}

		service.showDisguise(activity, dryRun = false)

		assertThat(runs).containsExactly(false)
	}

	@Test
	fun `a real wipe tells the loaded wiper once the game is asked for`() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		var gameAskedFirst: Boolean? = null
		val service =
			AppWipeService(context).apply {
				startWipe = { _, _ -> }
				scheduleWipeJob = { true }
				tellWiper = {
					// Only the first call counts: a wiper told before the game is asked for is the bug.
					if (gameAskedFirst == null) gameAskedFirst = shadowOf(activity).peekNextStartedActivity() != null
					true
				}
			}

		service.showDisguise(activity, dryRun = false)

		assertThat(gameAskedFirst).isTrue()
	}

	class NoDisguiseActivity : Activity() {
		override fun startActivity(
			intent: Intent?,
			options: Bundle?,
		): Unit = throw ActivityNotFoundException("no disguise")
	}
}
