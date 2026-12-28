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

import android.Manifest
import android.app.job.JobScheduler
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** How the job that keeps a wipe running is scheduled (ADFA-6510). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class WipeJobTest {
	private val context: Context = RuntimeEnvironment.getApplication()
	private val scheduler = context.getSystemService(JobScheduler::class.java)

	@Test
	fun `the job is expedited, so it runs at once`() {
		assertThat(WipeJob.schedule(context)).isTrue()

		assertThat(scheduler.getPendingJob(WipeJob.JOB_ID)!!.isExpedited).isTrue()
	}

	@Test
	fun `without quota for an expedited job, a plain one is scheduled with no wait`() {
		shadowOf(scheduler).failExpeditedJob(true)

		assertThat(WipeJob.schedule(context)).isTrue()

		val job = scheduler.getPendingJob(WipeJob.JOB_ID)!!
		assertThat(job.isExpedited).isFalse()
		assertThat(job.maxExecutionDelayMillis).isEqualTo(0L)
	}

	@Test
	@Config(sdk = [Build.VERSION_CODES.R])
	fun `before Android 12, which has no expedited job, a plain one is scheduled with no wait`() {
		assertThat(WipeJob.schedule(context)).isTrue()

		assertThat(scheduler.getPendingJob(WipeJob.JOB_ID)!!.maxExecutionDelayMillis).isEqualTo(0L)
	}

	@Test
	@Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
	fun `the job outlives a restart, with the permission Android asks for that`() {
		assertThat(WipeJob.schedule(context)).isTrue()

		assertThat(scheduler.getPendingJob(WipeJob.JOB_ID)!!.isPersisted).isTrue()
		val permissions = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
		assertThat(permissions).asList().contains(Manifest.permission.RECEIVE_BOOT_COMPLETED)
	}

	@Test
	fun `without quota for an expedited job, the plain one outlives a restart too`() {
		shadowOf(scheduler).failExpeditedJob(true)

		assertThat(WipeJob.schedule(context)).isTrue()

		assertThat(scheduler.getPendingJob(WipeJob.JOB_ID)!!.isPersisted).isTrue()
	}

	@Test
	fun `a job the system refuses is reported, not thrown`() {
		shadowOf(scheduler).failOnJob(WipeJob.JOB_ID)

		assertThat(WipeJob.schedule(context)).isFalse()
	}
}
