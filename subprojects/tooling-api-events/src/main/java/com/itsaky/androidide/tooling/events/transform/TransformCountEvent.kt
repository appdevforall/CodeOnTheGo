package com.itsaky.androidide.tooling.events.transform

import com.itsaky.androidide.tooling.events.OperationDescriptor
import com.itsaky.androidide.tooling.events.ProgressEvent

/** Library transforms finished so far in the running sync or build, counted from Gradle's transform caches (ADFA-7442). */
class TransformCountEvent(
	val count: Int,
	override val displayName: String,
	override val eventTime: Long,
	override val descriptor: OperationDescriptor,
) : ProgressEvent()
