package com.itsaky.androidide.assets.addons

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
}
