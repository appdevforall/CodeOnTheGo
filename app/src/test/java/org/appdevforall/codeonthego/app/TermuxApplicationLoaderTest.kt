package org.appdevforall.codeonthego.app

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import io.sentry.Sentry
import io.sentry.protocol.SentryId
import org.adfa.constants.GRADLE_DISTRIBUTION_NAME
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.appdevforall.codeonthego.utils.Environment
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException

class TermuxApplicationLoaderTest {
	@get:Rule
	val temp = TemporaryFolder()

	private val originalGradleDists: File? = Environment.GRADLE_DISTS
	private val originalLocalMavenDir: File? = Environment.LOCAL_MAVEN_DIR
	private lateinit var gradleHome: File

	@Before
	fun setup() {
		Environment.GRADLE_DISTS = temp.newFolder("gradle-dists")
		Environment.LOCAL_MAVEN_DIR = temp.newFolder("localMvnRepository")
		gradleHome = File(Environment.GRADLE_DISTS, GRADLE_DISTRIBUTION_NAME).apply { mkdirs() }
		mockkStatic(Sentry::class)
		every { Sentry.captureException(any()) } returns SentryId.EMPTY_ID
	}

	@After
	fun tearDown() {
		Environment.GRADLE_DISTS = originalGradleDists
		Environment.LOCAL_MAVEN_DIR = originalLocalMavenDir
		unmockkAll()
	}

	private fun writeList(text: String) = File(gradleHome, GRADLE_LINKED_JARS_FILE).writeText(text)

	@Test
	fun `app start makes the links a killed setup left out`() {
		writeList("lib/asm.jar asm.jar ${"0".repeat(64)}")
		File(Environment.LOCAL_MAVEN_DIR, "asm.jar").writeText("asm")

		TermuxApplicationLoader.repairGradleJarLinks()

		assertThat(File(gradleHome, "lib/asm.jar").readText()).isEqualTo("asm")
		verify(exactly = 0) { Sentry.captureException(any()) }
	}

	@Test
	fun `a failed repair is reported and does not stop the app from starting`() {
		writeList("lib/asm.jar asm.jar ${"0".repeat(64)}")
		TermuxApplicationLoader.repairGradleJarLinks()
		verify(exactly = 1) { Sentry.captureException(ofType<FileNotFoundException>()) }

		writeList("malformed")
		TermuxApplicationLoader.repairGradleJarLinks()
		verify(exactly = 1) { Sentry.captureException(ofType<IllegalArgumentException>()) }
	}
}
