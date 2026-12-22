package org.appdevforall.codeonthego.lsp.java.compiler

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.utils.Environment
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Compilers for one module and scope share a JavacFileManager that is not thread-safe, so their compiles must take
 * turns (ADFA-7537). Each analysis builds its own compiler, so a lock per compiler let two compiles overlap.
 */
@RunWith(JUnit4::class)
class SharedCompileLockTest {
	companion object {
		private var previousAndroidJar: File? = null

		@JvmStatic
		@BeforeClass
		fun setUpEnvironment() {
			// JavaCompilerService's static initializer reads it; only a device sets it.
			previousAndroidJar = Environment.ANDROID_JAR
			if (Environment.ANDROID_JAR == null) {
				Environment.ANDROID_JAR = File("android.jar")
			}
		}

		@JvmStatic
		@AfterClass
		fun tearDownEnvironment() {
			Environment.ANDROID_JAR = previousAndroidJar
		}
	}

	// Both use SourceFileManager.NO_MODULE, standing in for two compilers of one module and scope.
	private val first = compilerWithClasspath(null, null)
	private val second = compilerWithClasspath(null, null)

	@Test
	fun `a second compiler on the same file manager waits for the first compile to finish`() {
		val firstEntered = CountDownLatch(1)
		val finishFirst = CountDownLatch(1)
		val secondEntered = CountDownLatch(1)

		val firstThread =
			thread(isDaemon = true) {
				first.synchronizedTask.post {
					firstEntered.countDown()
					finishFirst.await(10, TimeUnit.SECONDS)
				}
			}
		assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue()

		val secondThread = thread(isDaemon = true) { second.synchronizedTask.post { secondEntered.countDown() } }
		try {
			assertThat(secondEntered.await(500, TimeUnit.MILLISECONDS)).isFalse()
		} finally {
			finishFirst.countDown()
		}
		assertThat(secondEntered.await(5, TimeUnit.SECONDS)).isTrue()

		firstThread.join(5_000)
		secondThread.join(5_000)
	}

	@Test
	fun `a compiler is not busy while another compiler on its file manager compiles`() {
		val firstEntered = CountDownLatch(1)
		val finishFirst = CountDownLatch(1)

		val firstThread =
			thread(isDaemon = true) {
				first.synchronizedTask.post {
					firstEntered.countDown()
					finishFirst.await(10, TimeUnit.SECONDS)
				}
			}
		try {
			assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue()
			// Completion reads isBusy to skip a request while its own compiler works; another compiler's work must
			// not make it give up.
			assertThat(first.synchronizedTask.isBusy).isTrue()
			assertThat(second.synchronizedTask.isBusy).isFalse()
		} finally {
			finishFirst.countDown()
		}
		firstThread.join(5_000)
		assertThat(first.synchronizedTask.isBusy).isFalse()
	}

	@Test
	fun `destroy tears down at once when no compile holds the lock`() {
		val before = second.compiler

		second.destroy()

		assertThat(second.compiler).isNotSameInstanceAs(before)
	}

	@Test
	fun `destroy does not wait for another compiler's compile on the same file manager`() {
		val firstEntered = CountDownLatch(1)
		val finishFirst = CountDownLatch(1)
		val lock = SourceFileManager.NO_MODULE.compileLock()
		val before = second.compiler

		val firstThread =
			thread(isDaemon = true) {
				first.synchronizedTask.post {
					firstEntered.countDown()
					finishFirst.await(10, TimeUnit.SECONDS)
				}
			}
		try {
			assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue()
			// Shutdown calls destroy() and must not block (ILanguageServer.shutdown).
			val destroyer = thread(isDaemon = true) { second.destroy() }
			destroyer.join(2_000)
			assertThat(destroyer.isAlive).isFalse()
			assertThat(second.compiler).isSameInstanceAs(before)
		} finally {
			finishFirst.countDown()
		}
		firstThread.join(5_000)

		// The teardown still runs once the lock is free. Read under the lock so the write is visible.
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
		var after = before
		while (after === before && System.nanoTime() < deadline) {
			lock.lock()
			try {
				after = second.compiler
			} finally {
				lock.unlock()
			}
			if (after === before) Thread.sleep(10)
		}
		assertThat(after).isNotSameInstanceAs(before)
	}

	@Test
	fun `a compile may start another on the same file manager from inside it`() {
		var nestedRan = false
		val outer =
			thread(isDaemon = true) {
				first.synchronizedTask.post {
					second.synchronizedTask.post { nestedRan = true }
				}
			}
		outer.join(5_000)

		assertThat(outer.isAlive).isFalse()
		assertThat(nestedRan).isTrue()
	}
}
