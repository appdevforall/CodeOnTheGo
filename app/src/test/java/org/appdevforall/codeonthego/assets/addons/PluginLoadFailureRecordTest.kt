package org.appdevforall.codeonthego.assets.addons

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginLoadFailureRecordTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private val record by lazy { PluginLoadFailureRecord(File(tempFolder.root, PluginLoadFailureRecord.FILE_NAME)) }

	@Test
	fun `no file means no failures`() {
		assertThat(record.unreportedFailures()).isEmpty()
	}

	@Test
	fun `a plugin that fails every start is reported once`() {
		record.update(mapOf("com.example.a" to "boom"))
		record.markReported(record.unreportedFailures())

		record.update(mapOf("com.example.a" to "boom"))

		assertThat(record.unreportedFailures()).isEmpty()
		assertThat(record.read()).containsExactly(BundledPluginFailure("com.example.a", "boom", reported = true))
	}

	@Test
	fun `a failure whose message changes is reported again`() {
		record.update(mapOf("com.example.a" to "boom"))
		record.markReported(record.unreportedFailures())

		record.update(mapOf("com.example.a" to "bang"))

		assertThat(record.unreportedFailures()).containsExactly(BundledPluginFailure("com.example.a", "bang"))
	}

	@Test
	fun `a plugin that loads again drops out, and failing later is new`() {
		record.update(mapOf("com.example.a" to "boom"))
		record.markReported(record.unreportedFailures())

		record.update(emptyMap())
		assertThat(record.read()).isEmpty()

		record.update(mapOf("com.example.a" to "boom"))
		assertThat(record.unreportedFailures()).containsExactly(BundledPluginFailure("com.example.a", "boom"))
	}

	@Test
	fun `marking leaves a failure recorded since unreported`() {
		record.update(mapOf("com.example.a" to "boom"))
		val shown = record.unreportedFailures()
		record.update(mapOf("com.example.a" to "boom", "com.example.b" to "bad dex"))

		assertThat(record.markReported(shown)).containsExactly(BundledPluginFailure("com.example.a", "boom"))
		assertThat(record.unreportedFailures()).containsExactly(BundledPluginFailure("com.example.b", "bad dex"))
	}

	@Test
	fun `a damaged file reads as no failures`() {
		File(tempFolder.root, PluginLoadFailureRecord.FILE_NAME).writeText("failure.0.id=\\u12")

		assertThat(record.read()).isEmpty()
		record.update(mapOf("com.example.a" to "boom"))
		assertThat(record.unreportedFailures()).containsExactly(BundledPluginFailure("com.example.a", "boom"))
	}

	private val bundle by lazy { BundledAddonsRecord.inFilesDir(tempFolder.root) }

	private fun writeBundle(vararg failures: BundledPluginFailure) =
		bundle.write(BundledAddonsState("fp", listOf("com.example.one", "com.example.two"), failures = failures.toList()))

	private fun recordLoad(failures: () -> Map<String, String>) = PluginLoadFailureRecord.recordLoad(tempFolder.root, failures)

	@Test
	fun `recording a load moves the bundled plugins' load failures out of the bundle record`() {
		val rejected = BundledPluginFailure("two.cgp", "signed with another key")
		val sync = BundledPluginFailure(BundleSyncAtStart.SYNC_FAILURE_KEY, "disk full")
		writeBundle(BundledPluginFailure("com.example.one", "boom"), rejected, sync)

		val error = recordLoad { mapOf("com.example.one" to "boom", "com.example.user" to "bad dex") }

		assertThat(error).isNull()
		assertThat(bundle.read()!!.failures).containsExactly(rejected, sync).inOrder()
		assertThat(PluginLoadFailureRecord.inFilesDir(tempFolder.root).unreportedFailures())
			.containsExactly(BundledPluginFailure("com.example.one", "boom"), BundledPluginFailure("com.example.user", "bad dex"))
	}

	@Test
	fun `a bundled plugin that loads again leaves the bar, though a swipe left it unreported`() {
		writeBundle(BundledPluginFailure("com.example.one", "boom"))

		recordLoad { emptyMap() }

		assertThat(bundle.unreportedFailures()).isEmpty()
		assertThat(PluginLoadFailureRecord.inFilesDir(tempFolder.root).unreportedFailures()).isEmpty()
	}

	@Test
	fun `a bundled plugin's failure dismissed in the bundle record stays told`() {
		writeBundle(BundledPluginFailure("com.example.one", "boom", reported = true))

		recordLoad { mapOf("com.example.one" to "boom") }

		assertThat(PluginLoadFailureRecord.inFilesDir(tempFolder.root).read())
			.containsExactly(BundledPluginFailure("com.example.one", "boom", reported = true))
	}

	@Test
	fun `any error is returned, not thrown, and leaves both records as they were`() {
		val failure = BundledPluginFailure("com.example.one", "boom")
		writeBundle(failure)

		val error = recordLoad { throw IllegalStateException("registry broken") }

		assertThat(error).isInstanceOf(IllegalStateException::class.java)
		assertThat(bundle.read()!!.failures).containsExactly(failure)
		assertThat(PluginLoadFailureRecord.inFilesDir(tempFolder.root).read()).isEmpty()
	}

	@Test
	fun `an uninstalled plugin's failure is forgotten and the others are kept`() {
		record.update(mapOf("com.example.one" to "boom", "com.example.two" to "bad dex"))

		record.forget("com.example.one")

		assertThat(record.read()).containsExactly(BundledPluginFailure("com.example.two", "bad dex"))
	}

	@Test
	fun `a Dismiss that marks the bundle record while a load is recorded stays told`() {
		val failure = BundledPluginFailure("com.example.one", "boom")
		writeBundle(failure)

		// recordLoad reads the failures after it has read the bundle record and before it drops them.
		// Before ADFA-7383's fix it read them first, so this mark was seen by update; the window it had,
		// between update and the drop, has no hook, and this test pins the carry-over instead.
		recordLoad {
			bundle.markReported(listOf(failure))
			mapOf("com.example.one" to "boom")
		}

		assertThat(PluginLoadFailureRecord.inFilesDir(tempFolder.root).read())
			.containsExactly(failure.copy(reported = true))
	}

	@Test
	fun `a Dismiss that a load lands in the middle of stays told`() {
		val failure = BundledPluginFailure("com.example.one", "boom")
		writeBundle(failure)
		val (first, second) = addonFailureLogs(tempFolder.root)

		first.markReported(listOf(failure))
		recordLoad { mapOf("com.example.one" to "boom") }
		second.markReported(listOf(failure))

		assertThat(PluginLoadFailureRecord.inFilesDir(tempFolder.root).read())
			.containsExactly(failure.copy(reported = true))
	}
}
