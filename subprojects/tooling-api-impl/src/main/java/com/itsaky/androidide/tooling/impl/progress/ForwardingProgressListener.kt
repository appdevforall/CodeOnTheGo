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

package com.itsaky.androidide.tooling.impl.progress

import com.itsaky.androidide.tooling.api.IToolingApiClient
import com.itsaky.androidide.tooling.events.internal.DefaultOperationDescriptor
import com.itsaky.androidide.tooling.events.transform.TransformCountEvent
import com.itsaky.androidide.tooling.impl.Main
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
import org.gradle.tooling.events.transform.TransformFinishEvent
import org.gradle.tooling.events.transform.TransformProgressEvent
import org.gradle.tooling.events.transform.TransformSuccessResult
import org.gradle.tooling.events.work.WorkItemFinishEvent
import org.gradle.tooling.events.work.WorkItemProgressEvent
import org.gradle.tooling.events.work.WorkItemStartEvent
import org.slf4j.LoggerFactory
import java.util.concurrent.Future

/**
 * A [ProgressListener] which forwards its events to [IToolingApiClient], except transform events: those
 * are counted per launcher, so per sync or build (ADFA-7442).
 * @author Akash Yadav
 */
class ForwardingProgressListener internal constructor(
	nowMs: () -> Long,
	schedule: (delayMs: Long, task: Runnable) -> Future<*>,
) : ProgressListener {
	constructor() : this(TransformCountThrottle.systemClock, TransformCountThrottle.sharedTimer)

	private val transformCounts =
		TransformCountThrottle(
			send = { count ->
				Main.client?.onProgressEvent(TransformCountEvent(count, DISPLAY_NAME, System.currentTimeMillis(), DESCRIPTOR))
			},
			nowMs = nowMs,
			schedule = schedule,
		)

	override fun statusChanged(event: ProgressEvent?) {
		if (event == null || Main.client == null) {
			return
		}

		// File download progress event must not be sent
		if (event.descriptor is FileDownloadOperationDescriptor) {
			return
		}

		if (event is TransformProgressEvent) {
			if (event is TransformFinishEvent && event.result is TransformSuccessResult) {
				transformCounts.onTransformFinished()
			}
			return
		}

		val ideEvent: com.itsaky.androidide.tooling.events.ProgressEvent =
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

	/** Sends the held count and stops later sends; call before the run's result is reported. */
	fun flush() {
		try {
			transformCounts.flush()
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
