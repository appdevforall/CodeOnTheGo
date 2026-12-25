package org.appdevforall.codeonthego.javac.services.compiler

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.progress.ProgressManager
import org.junit.Test

class CancelServiceImplTest {
	private fun <T> onFreshThread(block: () -> T): T {
		var result: Result<T>? = null
		val thread = Thread { result = runCatching(block) }
		thread.start()
		thread.join()
		ProgressManager.instance.unregister(thread)
		return result!!.getOrThrow()
	}

	@Test
	fun `isCanceled follows a ProgressManager cancel of the calling thread`() {
		val service = CancelServiceImpl()

		val (before, after) =
			onFreshThread {
				val before = service.isCanceled()
				ProgressManager.instance.cancel(Thread.currentThread())
				before to service.isCanceled()
			}

		assertThat(before).isFalse()
		assertThat(after).isTrue()
	}

	@Test
	fun `a ProgressManager cancel of one thread does not cancel compiles on another`() {
		val service = CancelServiceImpl()
		val cancelled = Thread {}
		ProgressManager.instance.cancel(cancelled)
		try {
			assertThat(onFreshThread { service.isCanceled() }).isFalse()
		} finally {
			ProgressManager.instance.unregister(cancelled)
		}
	}
}
