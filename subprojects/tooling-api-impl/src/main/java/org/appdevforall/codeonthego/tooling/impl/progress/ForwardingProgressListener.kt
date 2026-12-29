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

package org.appdevforall.codeonthego.tooling.impl.progress

import org.appdevforall.codeonthego.tooling.api.IToolingApiClient
import org.appdevforall.codeonthego.tooling.events.internal.DefaultOperationDescriptor
import org.appdevforall.codeonthego.tooling.events.transform.TransformCountEvent
import org.appdevforall.codeonthego.tooling.impl.Main
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.ProgressEvent
import org.gradle.tooling.events.ProgressListener
import org.gradle.tooling.events.StartEvent
import org.gradle.tooling.events.StatusEvent
import org.gradle.tooling.events.configuration.ProjectConfigurationFinishEvent
import org.gradle.tooling.events.configuration.ProjectConfigurationProgressEvent
import org.gradle.tooling.events.configuration.ProjectConfigurationStartEvent
import org.gradle.tooling.events.download.FileDownloadOperationDescriptor
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskProgressEvent
import org.gradle.tooling.events.task.TaskStartEvent
import org.gradle.tooling.events.test.TestFinishEvent
import org.gradle.tooling.events.test.TestProgressEvent
import org.gradle.tooling.events.test.TestStartEvent
import org.gradle.tooling.events.work.WorkItemFinishEvent
import org.gradle.tooling.events.work.WorkItemProgressEvent
import org.gradle.tooling.events.work.WorkItemStartEvent
import org.slf4j.LoggerFactory
import java.util.concurrent.Future

/**
 * A [ProgressListener] which forwards its events to [IToolingApiClient], and reports the library
 * transforms its launcher's run, a sync or a build, has finished so far (ADFA-7442). Those come from
 * [TransformCacheCounter], not from transform events, which these transforms never produce.
 * @author Akash Yadav
 */
class ForwardingProgressListener internal constructor(
	countAdded: () -> Int,
	schedule: (periodMs: Long, task: Runnable) -> Future<*>,
) : ProgressListener {
	// Counted from here, before the run starts, so that its first transforms count.
	constructor() : this(TransformCacheCounter.forThisProcess()::added, TransformCountPoller.sharedTimer)

	private val transformCounts =
		TransformCountPoller(
			countAdded = countAdded,
			send = { count ->
				Main.client?.onProgressEvent(TransformCountEvent(count, DISPLAY_NAME, System.currentTimeMillis(), DESCRIPTOR))
			},
			schedule = schedule,
		)

	override fun statusChanged(event: ProgressEvent?) {
		if (event == null || Main.client == null) {
			return
		}

		// Polls only once the run has started: a launcher that never runs never reaches flush().
		transformCounts.start()

		// File download progress event must not be sent
		if (event.descriptor is FileDownloadOperationDescriptor) {
			return
		}

		val ideEvent: org.appdevforall.codeonthego.tooling.events.ProgressEvent =
			when (event) {
				is ProjectConfigurationProgressEvent -> {
					when (event) {
						is ProjectConfigurationStartEvent -> EventTransformer.projectConfigurationStart(event)
						is ProjectConfigurationFinishEvent -> EventTransformer.projectConfigurationFinish(event)
						else -> EventTransformer.projectConfigurationProgress(event)
					}
				}

				is TaskProgressEvent -> {
					when (event) {
						is TaskStartEvent -> EventTransformer.taskStart(event)
						is TaskFinishEvent -> EventTransformer.taskFinish(event)
						else -> EventTransformer.taskProgress(event)
					}
				}

				is TestProgressEvent -> {
					when (event) {
						is TestStartEvent -> EventTransformer.testStart(event)
						is TestFinishEvent -> EventTransformer.testFinish(event)
						else -> EventTransformer.testProgress(event)
					}
				}

				is WorkItemProgressEvent -> {
					when (event) {
						is WorkItemStartEvent -> EventTransformer.workStart(event)
						is WorkItemFinishEvent -> EventTransformer.workFinish(event)
						else -> EventTransformer.workProgress(event)
					}
				}

				is StatusEvent -> {
					EventTransformer.statusEvent(event)
				}

				else -> {
					when (event) {
						is StartEvent -> EventTransformer.start(event)
						is FinishEvent -> EventTransformer.finish(event)
						else -> EventTransformer.progress(event)
					}
				}
			}

		Main.client?.onProgressEvent(ideEvent)
	}

	/** Sends the last count and stops polling; call before the run's result is reported. */
	fun flush() {
		try {
			transformCounts.stop()
		} catch (err: Exception) {
			log.warn("Could not send the final transform count", err)
		}
	}

	private companion object {
		const val DISPLAY_NAME = "Library transforms"
		val DESCRIPTOR = DefaultOperationDescriptor(name = "transforms", displayName = DISPLAY_NAME)
		val log = LoggerFactory.getLogger(ForwardingProgressListener::class.java)
	}
}
