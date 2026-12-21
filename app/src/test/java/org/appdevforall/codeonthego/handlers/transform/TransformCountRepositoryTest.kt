package org.appdevforall.codeonthego.handlers.transform

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class TransformCountRepositoryTest {
	@TempDir
	lateinit var dir: File

	private fun repository(testDispatcher: TestDispatcher) =
		TransformCountRepository(
			fileFor = { projectDir -> File(projectDir, ".cg/${TransformCountStore.FILE_NAME}") },
			io = testDispatcher,
		)

	@Test
	fun `a recorded total is read back under its key`() =
		runTest {
			val repository = repository(StandardTestDispatcher(testScheduler))
			assertThat(repository.record(dir, "build :app:assembleDebug", 871, 1_000)).isTrue()
			assertThat(repository.expected(dir, "build :app:assembleDebug")?.total).isEqualTo(871)
			assertThat(repository.expected(dir, "sync")?.total).isNull()
		}

	@Test
	fun `a count under 20 is not stored`() =
		runTest {
			val repository = repository(StandardTestDispatcher(testScheduler))
			assertThat(repository.record(dir, "sync", 19, 1_000)).isFalse()
			assertThat(repository.expected(dir, "sync")?.total).isNull()
		}

	@Test
	fun `two records launched together both land, and the larger survives the half rule`() =
		runTest {
			val repository = repository(StandardTestDispatcher(testScheduler))
			val results =
				listOf(
					async { repository.record(dir, "build a", 100, 1_000) },
					async { repository.record(dir, "build a", 40, 1_000) },
					async { repository.record(dir, "sync", 30, 1_000) },
				).awaitAll()
			assertThat(results[0]).isTrue()
			assertThat(results[2]).isTrue()
			assertThat(repository.expected(dir, "build a")?.total).isEqualTo(100)
			assertThat(repository.expected(dir, "sync")?.total).isEqualTo(30)
		}

	@Test
	fun `records never touch the file at the same time`() {
		val pool = Executors.newFixedThreadPool(2)
		try {
			val inside = AtomicInteger()
			val maxInside = AtomicInteger()
			val calls = AtomicInteger()
			val secondArrived = CountDownLatch(1)
			val repository =
				TransformCountRepository(
					fileFor = { projectDir ->
						val now = inside.incrementAndGet()
						maxInside.accumulateAndGet(now) { a, b -> maxOf(a, b) }
						if (calls.incrementAndGet() == 1) secondArrived.await(300, TimeUnit.MILLISECONDS) else secondArrived.countDown()
						inside.decrementAndGet()
						File(projectDir, ".cg/${TransformCountStore.FILE_NAME}")
					},
					io = pool.asCoroutineDispatcher(),
				)
			runBlocking {
				listOf(
					async { repository.record(dir, "build a", 100, 1_000) },
					async { repository.record(dir, "sync", 30, 1_000) },
				).awaitAll()
			}
			assertThat(maxInside.get()).isEqualTo(1)
		} finally {
			pool.shutdown()
		}
	}
}
