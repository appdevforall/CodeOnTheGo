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

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build

/**
 * Keeps Instant Wipe (ADFA-6510) running once the game leaves the screen. A process with no screen in front
 * is cached, and Android freezes a cached process within seconds (on every phone from Android 14): the wipe
 * would stop until the game came back. While the system runs a job, its process is not cached, and nothing
 * shows; a foreground service, the other way, must post a notification, which names the app.
 *
 * It runs in the wiper's process ([WiperService]), and starts the wipe there itself, so the wipe also
 * runs when the wiper was not loaded or its message was lost: the trigger and the wiper schedule it either
 * way, and [Wiper.start] runs one wipe however often it is called.
 *
 * It outlives a restart: a wipe the phone's power-off cut short goes on once the user has unlocked the
 * phone, without the game being opened. So a wipe that has run to its end takes it off ([cancel]).
 */
class WipeJob : JobService() {
	override fun onStartJob(params: JobParameters?): Boolean {
		val app = applicationContext
		Thread({
			// Scheduled only for a real wipe.
			runCatching { Wiper.start(app, dryRun = false) }
			runCatching { Wiper.awaitEnd() }
			jobFinished(params, false)
		}, "WipeJob").start()
		return true
	}

	// Stopped before the wipe ended, its time up: the wipe is not done, so the job runs again.
	override fun onStopJob(params: JobParameters?): Boolean = true

	companion object {
		internal const val JOB_ID = 0x6510

		/**
		 * Takes the job off, once a wipe has run to its end: one the system stopped waits minutes or hours to
		 * run again, across a restart too, and would then delete what the user has made since.
		 */
		fun cancel(context: Context) {
			runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
		}

		/**
		 * Schedules the job: expedited, so it runs at once, or, without quota for one or before Android 12,
		 * a plain job with no wait. Returns whether it is scheduled. Never throws: the trigger has a wipe to
		 * start whatever happens here.
		 */
		fun schedule(context: Context): Boolean =
			runCatching {
				val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
				val job = JobInfo.Builder(JOB_ID, ComponentName(context, WipeJob::class.java)).setPersisted(true)
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
					val expedited = runCatching { scheduler.schedule(job.setExpedited(true).build()) }.getOrNull()
					if (expedited == JobScheduler.RESULT_SUCCESS) return true
					job.setExpedited(false)
				}
				scheduler.schedule(job.setOverrideDeadline(0).build()) == JobScheduler.RESULT_SUCCESS
			}.getOrDefault(false)
	}
}
