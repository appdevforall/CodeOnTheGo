package org.appdevforall.codeonthego.assets.addons

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BundledPluginStartupTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var record: BundledAddonsRecord
	private var reloads = 0

	@Before
	fun setUp() {
		record = BundledAddonsRecord(File(tempFolder.root, "bundled_addons.properties"))
		reloads = 0
	}

	private fun startup(reload: suspend () -> Unit = { reloads++ }) = BundledPluginStartup(record, reload) { it.message.orEmpty() }

	private fun writeBundle(vararg pluginIds: String) = record.write(BundledAddonsState("fp", pluginIds.toList()))

	@Test
	fun `no record or a thin one starts nothing, and gives no failures to read`() {
		runBlocking {
			assertThat(startup().start()).isFalse()
			record.write(BundledAddonsState("fp"))
			assertThat(startup().start()).isFalse()

			assertThat(reloads).isEqualTo(0)
		}
	}

	@Test
	fun `a reload that finishes records nothing here, whatever the plugins did`() {
		runBlocking {
			writeBundle("a", "b")

			assertThat(startup().start()).isTrue()

			assertThat(reloads).isEqualTo(1)
			assertThat(record.unreportedFailures()).isEmpty()
		}
	}

	@Test
	fun `a reload that throws is recorded for every bundled plugin and does not escape`() {
		runBlocking {
			writeBundle("a", "b")

			assertThat(startup(reload = { throw IllegalStateException("registry broken") }).start()).isFalse()

			assertThat(record.unreportedFailures().map { it.pluginId to it.message })
				.containsExactly("a" to "registry broken", "b" to "registry broken")
		}
	}

	@Test
	fun `cancellation is not swallowed`() {
		writeBundle("a")

		assertThrows(CancellationException::class.java) {
			runBlocking { startup(reload = { throw CancellationException("stop") }).start() }
		}
		assertThat(record.unreportedFailures()).isEmpty()
	}
}
