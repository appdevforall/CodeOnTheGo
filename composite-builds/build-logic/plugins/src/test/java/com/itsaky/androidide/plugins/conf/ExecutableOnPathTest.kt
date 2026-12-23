package com.itsaky.androidide.plugins.conf

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * On-device builds locate protoc by searching PATH in-process, matching `which`, because the
 * configuration cache rejects an external process started at configuration time (ADFA-7662).
 */
class ExecutableOnPathTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private fun dirWith(
		name: String,
		executable: Boolean,
	): File {
		val dir = tmp.newFolder()
		File(dir, name).apply {
			writeText("#!/bin/sh\n")
			setExecutable(executable)
		}
		return dir
	}

	private fun pathOf(vararg dirs: File) = dirs.joinToString(File.pathSeparator) { it.absolutePath }

	@Test
	fun `returns the match in the first PATH entry that has one, like which`() {
		val first = dirWith("protoc", executable = true)
		val second = dirWith("protoc", executable = true)

		assertThat(findExecutableOnPath("protoc", pathOf(tmp.newFolder(), first, second)))
			.isEqualTo(File(first, "protoc"))
	}

	@Test
	fun `skips a match that is not executable`() {
		val notExecutable = dirWith("protoc", executable = false)
		val executable = dirWith("protoc", executable = true)

		assertThat(findExecutableOnPath("protoc", pathOf(notExecutable, executable)))
			.isEqualTo(File(executable, "protoc"))
	}

	@Test
	fun `skips a directory with the same name`() {
		val shadowing = tmp.newFolder().also { File(it, "protoc").mkdir() }
		val executable = dirWith("protoc", executable = true)

		assertThat(findExecutableOnPath("protoc", pathOf(shadowing, executable)))
			.isEqualTo(File(executable, "protoc"))
	}

	@Test
	fun `returns null when no PATH entry has an executable match`() {
		val notExecutable = dirWith("protoc", executable = false)

		assertThat(findExecutableOnPath("protoc", pathOf(notExecutable, File(tmp.root, "missing")))).isNull()
	}

	@Test
	fun `ignores empty PATH entries`() {
		assertThat(findExecutableOnPath("protoc", File.pathSeparator)).isNull()
	}
}
