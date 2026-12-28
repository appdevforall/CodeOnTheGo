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

package org.appdevforall.codeonthego.security

import android.app.Activity
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class WiperTest {
	@get:Rule val tmp = TemporaryFolder()

	private val context: Context = RuntimeEnvironment.getApplication()
	private val disguiseProcess = context.packageName + ":disguise"

	private val originalName = DisguiseProcess.processName
	private val originalKillIde = DisguiseProcess.killIde
	private val originalRun = Wiper.run
	private val originalWiped = Wiper.wiped
	private val originalKeepRunning = Wiper.keepRunning
	private val originalHandOff = Wiper.handOff
	private val originalNewThread = Wiper.newThread

	// The contexts the keep-running job was scheduled for.
	private val kept = LinkedBlockingQueue<Context>()

	// One entry per wipe run: whether it was a dry run. Wipes run on threads of their own.
	private val runs = LinkedBlockingQueue<Boolean>()

	@Before
	fun fake() {
		DisguiseProcess.processName = { disguiseProcess }
		DisguiseProcess.killIde = { _, _ -> }
		Wiper.run = { _, dryRun -> runs.put(dryRun) }
		Wiper.wiped = { false }
		Wiper.keepRunning = { kept.put(it) }
		// No wiper answers: the disguise wipes itself.
		Wiper.handOff = { false }
	}

	@After
	fun restore() {
		DisguiseProcess.processName = originalName
		DisguiseProcess.killIde = originalKillIde
		Wiper.run = originalRun
		Wiper.wiped = originalWiped
		Wiper.keepRunning = originalKeepRunning
		Wiper.handOff = originalHandOff
		Wiper.newThread = originalNewThread
		Wiper.started.set(false)
		Wiper.ended = CountDownLatch(1)
	}

	private fun showDisguise(intent: Intent) = Robolectric.buildActivity(CryptogramActivity::class.java, intent).setup()

	private fun nextRun(): Boolean? = runs.poll(5, TimeUnit.SECONDS)

	// Long enough for a wipe that was going to start to have started.
	private fun noRun(): Boolean? = runs.poll(500, TimeUnit.MILLISECONDS)

	@Test
	fun `a disguise started for a wipe runs it`() {
		showDisguise(Wiper.intent(context, dryRun = false))

		assertThat(nextRun()).isFalse()
	}

	@Test
	fun `a disguise started for a wipe schedules the job that keeps it running`() {
		showDisguise(Wiper.intent(context, dryRun = false))

		assertThat(kept.poll(5, TimeUnit.SECONDS)).isNotNull()
	}

	@Test
	fun `a disguise started for a wipe hands it to the wiper, and runs none itself when the wiper takes it`() {
		val handed = LinkedBlockingQueue<Context>()
		Wiper.handOff = {
			handed.put(it)
			true
		}

		showDisguise(Wiper.intent(context, dryRun = false))

		assertThat(handed.poll(5, TimeUnit.SECONDS)).isNotNull()
		assertThat(noRun()).isNull()
		assertThat(kept).isEmpty()
	}

	@Test
	fun `a disguise whose hand-off fails wipes itself`() {
		Wiper.handOff = { error("binder died") }

		showDisguise(Wiper.intent(context, dryRun = false))

		assertThat(nextRun()).isFalse()
	}

	@Test
	fun `a game started for a wipe the wiper runs knows the install is wiped, though its check said not`() {
		Wiper.handOff = { true }
		val check = Neutralization.check
		// The markers the IDE wrote cannot be read here.
		Neutralization.check = { false }
		try {
			val activity = showDisguise(Wiper.intent(context, dryRun = false)).get()

			val deadline = System.currentTimeMillis() + 5_000
			while (!Neutralization.isKnownWiped(activity) && System.currentTimeMillis() < deadline) Thread.sleep(10)

			assertThat(Neutralization.isKnownWiped(activity)).isTrue()
		} finally {
			Neutralization.check = check
		}
	}

	@Test
	fun `a dry run is never handed to the wiper`() {
		var handed = false
		Wiper.handOff = {
			handed = true
			true
		}

		showDisguise(Wiper.intent(context, dryRun = true))

		assertThat(nextRun()).isTrue()
		assertThat(handed).isFalse()
	}

	@Test
	fun `a disguise started for a dry run runs one, with no job`() {
		showDisguise(Wiper.intent(context, dryRun = true))

		assertThat(nextRun()).isTrue()
		assertThat(kept.poll(500, TimeUnit.MILLISECONDS)).isNull()
	}

	@Test
	fun `the wipe job starts the wipe, and ends only once the wipe has`() {
		val release = CountDownLatch(1)
		Wiper.run = { _, dryRun ->
			runs.put(dryRun)
			release.await()
		}
		val job = Robolectric.buildService(WipeJob::class.java).create().get()
		val before = Thread.getAllStackTraces().keys

		assertThat(job.onStartJob(null)).isTrue()
		assertThat(nextRun()).isFalse()
		// The job's thread waits for the wipe to end: a finish from here on would be a bug, not a slow thread.
		val waiter = { (Thread.getAllStackTraces().keys - before).firstOrNull { it.name == "WipeJob" } }
		val waitDeadline = System.currentTimeMillis() + 5_000
		while (waiter()?.state != Thread.State.WAITING && System.currentTimeMillis() < waitDeadline) Thread.sleep(10)
		assertThat(waiter()?.state).isEqualTo(Thread.State.WAITING)
		assertThat(shadowOf(job).isJobFinished).isFalse()

		release.countDown()
		val deadline = System.currentTimeMillis() + 5_000
		while (!shadowOf(job).isJobFinished && System.currentTimeMillis() < deadline) Thread.sleep(10)
		assertThat(shadowOf(job).isJobFinished).isTrue()
		assertThat(shadowOf(job).isRescheduleNeeded).isFalse()
	}

	@Test
	fun `a wipe job the system stops before the wipe ends runs again`() {
		val job = Robolectric.buildService(WipeJob::class.java).create().get()

		assertThat(job.onStopJob(null)).isTrue()
	}

	/** An app whose wipe is [plan]. */
	private inner class WipedApp(
		private val plan: () -> WipePlan,
	) : ContextWrapper(context),
		WipeServiceProvider {
		override val wipeService =
			object : WipeService {
				override fun trigger(activity: Activity) = Unit

				override fun plan() = plan.invoke()
			}
	}

	private fun jobAfterWipe(
		dryRun: Boolean,
		plan: () -> WipePlan,
	): JobInfo? {
		WipeJob.schedule(context)
		originalRun(WipedApp(plan), dryRun)
		return context.getSystemService(JobScheduler::class.java).getPendingJob(WipeJob.JOB_ID)
	}

	@Test
	fun `a wipe that ran to its end leaves no job to wipe again after a restart`() {
		val projects = tmp.newFolder("Projects").also { File(it, "App.kt").writeText("secret") }

		val job = jobAfterWipe(dryRun = false) { WipePlan(listOf(projects), emptied = emptyList(), keep = emptySet()) }

		assertThat(projects.exists()).isFalse()
		assertThat(job).isNull()
	}

	@Test
	fun `a wipe that failed, or a dry run, leaves a real wipe's job to run`() {
		assertThat(jobAfterWipe(dryRun = false) { error("no plan") }).isNotNull()
		assertThat(jobAfterWipe(dryRun = true) { WipePlan(emptyList(), emptyList(), emptySet()) }).isNotNull()
	}

	@Test
	fun `a disguise on a wiped install wipes again, unasked, to finish a wipe cut short`() {
		Wiper.wiped = { true }

		showDisguise(InstantHide.disguiseIntent(context))

		assertThat(nextRun()).isFalse()
	}

	@Test
	fun `a hide wipes nothing`() {
		showDisguise(InstantHide.newDisguiseIntent(context))

		assertThat(noRun()).isNull()
	}

	@Test
	fun `no wipe runs in the IDE's process`() {
		DisguiseProcess.processName = { context.packageName }

		showDisguise(Wiper.intent(context, dryRun = false))

		assertThat(noRun()).isNull()
	}

	@Test
	fun `a real wipe runs once in a process, and dry runs as often as asked`() {
		Wiper.start(context, dryRun = false)
		Wiper.start(context, dryRun = false)
		Wiper.start(context, dryRun = true)
		Wiper.start(context, dryRun = true)

		assertThat(listOf(nextRun(), nextRun(), nextRun())).containsExactly(false, true, true)
		assertThat(noRun()).isNull()
	}

	@Test
	fun `the other processes are killed before the plan is read, and again and again until the wipe ends`() {
		val kills = AtomicInteger()
		var killsAtPlan = 0
		var killsDuringWipe = 0

		Wiper.runWipe(
			dryRun = false,
			killOthers = { kills.incrementAndGet() },
			plan = {
				killsAtPlan = kills.get()
				WipePlan(
					secureTargets = emptyList(),
					emptied = emptyList(),
					keep = emptySet(),
					forgetKeys = {
						val start = kills.get()
						// Until the reaper has run three times, however slow the machine, or five seconds pass.
						val deadline = System.currentTimeMillis() + 5_000
						while (kills.get() - start < 3 && System.currentTimeMillis() < deadline) Thread.sleep(5)
						killsDuringWipe = kills.get() - start
					},
				)
			},
			reapEveryMs = 10,
			log = {},
		)
		val atEnd = kills.get()
		Thread.sleep(200)

		assertThat(killsAtPlan).isAtLeast(1)
		assertThat(killsDuringWipe).isAtLeast(3)
		// The reaper may be mid-kill as the wipe returns; after that it stops.
		assertThat(kills.get()).isAtMost(atEnd + 1)
	}

	@Test
	fun `a wipe whose thread can't be made runs on the caller's, and ends`() {
		Wiper.newThread = { wipe ->
			object : Thread(wipe) {
				override fun start(): Unit = throw OutOfMemoryError("unable to create native thread")
			}
		}

		Wiper.start(context, dryRun = false)

		assertThat(runs.poll()).isFalse()
		assertThat(Wiper.ended.count).isEqualTo(0)
	}

	@Test
	fun `a reaper that can't start leaves the wipe to run`() {
		var planned = false

		Wiper.runWipe(
			dryRun = false,
			killOthers = {},
			plan = {
				planned = true
				WipePlan(secureTargets = emptyList(), emptied = emptyList(), keep = emptySet())
			},
			startThread = { throw OutOfMemoryError("unable to create native thread") },
			log = {},
		)

		assertThat(planned).isTrue()
	}

	@Test
	fun `a plan that throws still ends the reaper`() {
		val kills = AtomicInteger()

		runCatching {
			Wiper.runWipe(false, { kills.incrementAndGet() }, { throw IllegalStateException("no plan") }, reapEveryMs = 10, log = {})
		}
		val atEnd = kills.get()
		Thread.sleep(200)

		assertThat(kills.get()).isAtMost(atEnd + 1)
	}
}
