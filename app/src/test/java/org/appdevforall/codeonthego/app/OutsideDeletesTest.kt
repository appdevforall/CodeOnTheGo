package org.appdevforall.codeonthego.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.appdevforall.codeonthego.security.MediaIndex
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The list of deletes outside the projects folder that a wipe finishes (ADFA-6510). */
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class OutsideDeletesTest {
	private val context: Context = ApplicationProvider.getApplicationContext()
	private val work = File("/sdcard/Work/App")
	private val clone = File("/sdcard/Work/Clone")

	@After
	fun clean() {
		OutsideDeletes.file(context).delete()
	}

	@Test
	fun `a delete is listed while it runs, and not once it ends`() {
		val listed = OutsideDeletes.during(context, listOf(work)) { OutsideDeletes.pending(context) }

		assertThat(listed).containsExactly(work)
		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}

	@Test
	fun `a delete that fails stays listed, for the next wipe`() {
		runCatching { OutsideDeletes.during(context, listOf(work)) { error("disk") } }

		assertThat(OutsideDeletes.pending(context)).containsExactly(work)
	}

	@Test
	fun `two deletes of one folder at once leave it listed until both end`() {
		val inside = CountDownLatch(1)
		val release = CountDownLatch(1)
		val other =
			thread {
				OutsideDeletes.during(context, listOf(clone)) {
					inside.countDown()
					release.await(5, TimeUnit.SECONDS)
				}
			}
		inside.await(5, TimeUnit.SECONDS)

		OutsideDeletes.during(context, listOf(clone, work)) {}

		assertThat(OutsideDeletes.pending(context)).containsExactly(clone)
		release.countDown()
		other.join(5_000)
		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}

	@Test
	fun `a folder whose name holds a line break is listed whole, and taken off once deleted`() {
		val odd = File("/sdcard/Work/My\n/storage/emulated/0/DCIM\rX")

		val listed = OutsideDeletes.during(context, listOf(odd)) { OutsideDeletes.pending(context) }

		assertThat(listed).containsExactly(odd)
		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}

	@Test
	fun `after a wipe the list keeps the folders that survived it, and goes once none is left`() {
		val survived = File(context.cacheDir, "Survived").apply { mkdirs() }
		val gone = File(context.cacheDir, "Gone").apply { mkdirs() }
		runCatching { OutsideDeletes.during(context, listOf(survived, gone)) { error("ended by the wipe") } }
		gone.delete()

		OutsideDeletes.dropGone(context)
		assertThat(OutsideDeletes.pending(context)).containsExactly(survived)

		survived.delete()
		OutsideDeletes.dropGone(context)
		assertThat(OutsideDeletes.file(context).exists()).isFalse()
	}

	@Test
	fun `a folder the delete leaves stays listed for the wipe, and so does an emptied one it was to delete`() {
		val left = File(context.cacheDir, "Left").apply { mkdirs() }
		File(left, "kept.txt").writeText("secret")
		val emptied = File(context.cacheDir, "Emptied").apply { mkdirs() }

		OutsideDeletes.during(context, listOf(left, emptied, work)) {}

		assertThat(OutsideDeletes.pending(context)).containsExactly(left, emptied)
	}

	@Test
	fun `a folder of the user's that the delete only empties comes off the list`() {
		val left = File(context.cacheDir, "Left").apply { mkdirs() }
		File(left, "kept.txt").writeText("secret")
		val emptied = File(context.cacheDir, "Emptied").apply { mkdirs() }

		OutsideDeletes.during(context, listOf(left, emptied, work), contentsOnly = true) {}

		assertThat(OutsideDeletes.pending(context)).containsExactly(left)
	}

	@Test
	fun `a delete leaves a list that cannot be read as it is`() {
		val list = unreadableList()
		try {
			OutsideDeletes.during(context, listOf(clone)) {}
		} finally {
			if (list.exists()) Files.setPosixFilePermissions(list.toPath(), PosixFilePermissions.fromString("rw-------"))
		}

		assertThat(OutsideDeletes.pending(context)).containsExactly(work)
	}

	@Test
	fun `once a delete ends, the index drops what it held under each folder, and the user's own folder keeps its entry`() {
		val emptied = File(context.cacheDir, "Emptied").apply { mkdirs() }
		var deleted = false
		// Each folder asked for, whether the delete had ended, and whether the folder's own entry stays.
		val asked = mutableListOf<Triple<File, Boolean, Boolean>>()
		mockkObject(MediaIndex)
		every { MediaIndex.delete(any(), any(), any(), any()) } answers { asked += Triple(secondArg<File>(), deleted, arg<Boolean>(3)) }
		try {
			OutsideDeletes.during(context, listOf(work, emptied)) { deleted = true }
			OutsideDeletes.during(context, listOf(emptied), contentsOnly = true) {}
		} finally {
			unmockkObject(MediaIndex)
		}

		assertThat(asked)
			.containsExactly(Triple(work, true, false), Triple(emptied, true, false), Triple(emptied, true, true))
			.inOrder()
	}

	@Test
	fun `a folder deleted twice, left by the first delete and emptied by the second, comes off the list`() {
		// A stopped clone: the stop's delete ends while the clone still writes, and the clone's own ends after.
		val folder = File(context.cacheDir, "Clone").apply { mkdirs() }
		val pack = File(folder, "pack").apply { writeText("objects") }

		OutsideDeletes.during(context, listOf(folder), contentsOnly = true) {}
		OutsideDeletes.during(context, listOf(folder), contentsOnly = true) { pack.delete() }

		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}

	@Test
	fun `a delete that keeps its folders listed leaves them for the next delete or the wipe`() {
		OutsideDeletes.during(context, listOf(work), keepListed = { true }) {}

		assertThat(OutsideDeletes.pending(context)).containsExactly(work)
	}

	@Test
	fun `a delete that kept its folders listed for one that ended first takes them off as it ends`() {
		val inside = CountDownLatch(1)
		val release = CountDownLatch(1)
		val ownerEnded = AtomicBoolean(false)
		val stop =
			thread {
				OutsideDeletes.during(context, listOf(clone), keepListed = { !ownerEnded.get() }) {
					inside.countDown()
					release.await(5, TimeUnit.SECONDS)
				}
			}
		inside.await(5, TimeUnit.SECONDS)

		ownerEnded.set(true)
		OutsideDeletes.during(context, listOf(clone)) {}

		assertThat(OutsideDeletes.pending(context)).containsExactly(clone)
		release.countDown()
		stop.join(5_000)
		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}

	@Test
	fun `turning Instant Wipe off clears even a list that cannot be read`() {
		val list = unreadableList()
		try {
			OutsideDeletes.clear(context)
		} finally {
			if (list.exists()) Files.setPosixFilePermissions(list.toPath(), PosixFilePermissions.fromString("rw-------"))
		}

		assertThat(list.exists()).isFalse()
	}

	@Test
	fun `after a wipe a list that cannot be read goes, since the wipe could not use it`() {
		val list = unreadableList()
		try {
			OutsideDeletes.dropGone(context)
		} finally {
			if (list.exists()) Files.setPosixFilePermissions(list.toPath(), PosixFilePermissions.fromString("rw-------"))
		}

		assertThat(list.exists()).isFalse()
	}

	// A list naming a folder that is not there, which the app cannot read.
	private fun unreadableList(): File {
		runCatching { OutsideDeletes.during(context, listOf(work)) { error("ended by the wipe") } }
		return OutsideDeletes.file(context).also { Files.setPosixFilePermissions(it.toPath(), emptySet()) }
	}

	@Test
	fun `after a wipe a folder that cannot be told gone stays listed`() {
		// Its parent cannot be searched, so whether it is there cannot be told.
		val sealed = File(context.cacheDir, "Sealed")
		val hidden = File(sealed, "Hidden").apply { mkdirs() }
		runCatching { OutsideDeletes.during(context, listOf(hidden)) { error("ended by the wipe") } }
		Files.setPosixFilePermissions(sealed.toPath(), emptySet())
		try {
			OutsideDeletes.dropGone(context)
		} finally {
			Files.setPosixFilePermissions(sealed.toPath(), PosixFilePermissions.fromString("rwx------"))
		}

		assertThat(OutsideDeletes.pending(context)).containsExactly(hidden)
	}

	@Test
	fun `clearing the list also deletes what a writer killed before its rename left aside`() {
		val aside = File(OutsideDeletes.file(context).path + ".new.99999").apply { writeText(work.path) }

		OutsideDeletes.clear(context)

		assertThat(aside.exists()).isFalse()
	}

	@Test
	fun `clearing the list empties it`() {
		OutsideDeletes.during(context, listOf(work)) { OutsideDeletes.clear(context) }

		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}
}
