package org.appdevforall.codeonthego.gradle

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The plugin compiles against the latest AGP, so a DSL getter whose declared return type moved
 * between AGP releases links to a method an older AGP does not have. Configuration then dies with
 * NoSuchMethodError before any Quick Build task runs.
 */
class QuickBuildAgp8ConfigurationTest {
	@Test
	fun `the proxy app build configures on AGP 8_7`(
		@TempDir dir: File,
	) {
		val project = writeRuntimeOnlyComponentProject(dir, AgpToolchain.AGP_8_7)

		val result = buildQuickBuildPayload(project, AgpToolchain.AGP_8_7) { it.add("--dry-run") }

		assertThat(result.output).contains(":app:dexDebugQuickBuildPayload SKIPPED")
	}
}
