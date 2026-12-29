package org.appdevforall.sqlitedebugger

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ClientLinkTest {
	/** A Binder of another process, which can die. */
	private class RemoteBinder(
		private val dead: Boolean = false,
	) : Binder() {
		val recipients = mutableListOf<IBinder.DeathRecipient>()

		override fun linkToDeath(
			recipient: IBinder.DeathRecipient,
			flags: Int,
		) {
			if (dead) throw DeadObjectException()
			recipients += recipient
		}

		fun die() = recipients.forEach { it.binderDied() }
	}

	private val lost = mutableListOf<Boolean>()
	private val link = ClientLink { lost += it }

	@Test
	fun `the end of the process is reported, and its return`() {
		val first = RemoteBinder()
		link.connect(first)
		link.connect(first)
		assertThat(first.recipients).hasSize(1)

		first.die()
		link.connect(RemoteBinder())

		assertThat(lost).containsExactly(false, true, false).inOrder()
	}

	@Test
	fun `a late report of an earlier process's end is ignored`() {
		val first = RemoteBinder()
		link.connect(first)
		link.connect(RemoteBinder())

		first.die()

		assertThat(lost).containsExactly(false, false)
	}

	@Test
	fun `a process that ended before it could be linked is lost`() {
		link.connect(RemoteBinder(dead = true))

		assertThat(lost).containsExactly(true)
	}
}
