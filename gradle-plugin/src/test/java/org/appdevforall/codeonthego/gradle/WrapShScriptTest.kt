package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.utils.FileProvider
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * ADFA-7162: runs `src/test/shell/wrap-sh-test.sh` against the wrap.sh template under the host's
 * `sh`. The device's mksh is covered by running the same script under `mksh` by hand, and on device.
 */
class WrapShScriptTest {
	@Test
	fun `the wrap sh template passes its shell test`() {
		val module = FileProvider.projectRoot().resolve("gradle-plugin").toFile()
		val log = File.createTempFile("wrap-sh-test", ".log").apply { deleteOnExit() }
		val process =
			ProcessBuilder("sh", "src/test/shell/wrap-sh-test.sh", "sh")
				.directory(module)
				.redirectErrorStream(true)
				.redirectOutput(log)
				.start()
		// Wait before reading: reading the pipe first would block past the timeout on a hang.
		val finished = process.waitFor(60, TimeUnit.SECONDS)
		if (!finished) process.destroyForcibly()
		assertThat(finished).isTrue()
		val output = log.readText()

		assertThat(output).contains("all passed under sh")
		assertThat(process.exitValue()).isEqualTo(0)
	}
}
