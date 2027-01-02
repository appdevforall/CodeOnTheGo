package com.itsaky.androidide.plugins.util

import com.aayushatharva.brotli4j.Brotli4jLoader
import com.aayushatharva.brotli4j.encoder.BrotliOutputStream
import com.google.common.truth.Truth.assertThat
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.gradle.api.GradleException
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Every case runs on the debug form of the archives (zip) and the release form (Brotli-compressed zip). */
@RunWith(Parameterized::class)
class GradleDistributionCheckTest(
	private val extension: String,
) {
	companion object {
		@JvmStatic
		@Parameterized.Parameters(name = "{0}")
		fun extensions() = listOf("zip", "zip.br")
	}

	@get:Rule
	val tmp = TemporaryFolder()

	private val dist = "gradle-9.6.1"
	private val asmTarget = "org/ow2/asm/asm/9.9/asm-9.9.jar"

	private fun sha(text: String): String =
		MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

	private fun archive(
		name: String,
		vararg entries: Pair<String, String>,
	): File {
		val file = File(tmp.root, "$name.$extension")
		var out: OutputStream = file.outputStream()
		if (extension.endsWith("br")) {
			Brotli4jLoader.ensureAvailability()
			out = BrotliOutputStream(out)
		}
		ZipOutputStream(out).use { zip ->
			entries.forEach { (entry, text) ->
				zip.putNextEntry(ZipEntry(entry))
				zip.write(text.toByteArray())
				zip.closeEntry()
			}
		}
		return file
	}

	private fun linkedDistribution(line: String = "lib/asm-9.9.jar $asmTarget ${sha("asm")}") =
		archive("gradle", "$dist/lib/gson-2.13.2.jar" to "gson", "$dist/$GRADLE_LINKED_JARS_FILE" to "$line\n")

	private fun check(
		distribution: File,
		library: File,
	) = checkGradleDistribution(distribution, library, dist, listOf("asm-9.9.jar", "gson-2.13.2.jar"))

	private fun failure(
		distribution: File,
		library: File,
	): String = assertThrows(GradleException::class.java) { check(distribution, library) }.message!!

	@Test
	fun `a complete distribution passes and needs no library`() {
		val distribution = archive("gradle", "$dist/lib/asm-9.9.jar" to "asm", "$dist/lib/gson-2.13.2.jar" to "gson")

		assertThat(check(distribution, File(tmp.root, "absent.$extension"))).isEmpty()
	}

	@Test
	fun `a listed jar passes when the library carries it`() {
		val library = archive("library", "other.jar" to "x", asmTarget to "asm")

		assertThat(check(linkedDistribution(), library).map { it.target }).containsExactly(asmTarget)
	}

	@Test
	fun `a jar neither present nor listed fails`() {
		val distribution = archive("gradle", "$dist/lib/gson-2.13.2.jar" to "gson")

		assertThat(failure(distribution, archive("library", asmTarget to "asm"))).contains("lib/asm-9.9.jar is missing")
	}

	@Test
	fun `a listed jar the library lacks fails`() {
		assertThat(failure(linkedDistribution(), archive("library", "other.jar" to "x"))).contains("$asmTarget is missing")
	}

	@Test
	fun `a listed jar with other content fails`() {
		assertThat(failure(linkedDistribution(), archive("library", asmTarget to "changed"))).contains("$asmTarget has other content")
	}

	@Test
	fun `a list without its library fails`() {
		assertThat(failure(linkedDistribution(), File(tmp.root, "absent.$extension"))).contains("is absent")
	}

	@Test
	fun `a malformed list fails and names the archive`() {
		val message = failure(linkedDistribution("lib/asm-9.9.jar ../asm.jar ${sha("asm")}"), archive("library", asmTarget to "asm"))

		assertThat(message).contains("gradle.$extension")
		assertThat(message).contains("../asm.jar")
	}
}
