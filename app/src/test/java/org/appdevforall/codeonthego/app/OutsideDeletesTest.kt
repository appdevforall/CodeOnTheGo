package org.appdevforall.codeonthego.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
	fun `clearing the list empties it`() {
		OutsideDeletes.during(context, listOf(work)) { OutsideDeletes.clear(context) }

		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}
}
