package org.appdevforall.codeonthego.app

import com.google.common.truth.Truth.assertThat
import com.termux.shared.termux.file.TermuxFileUtils
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties
import com.termux.shared.termux.shell.TermuxShellManager
import com.termux.shared.termux.shell.am.TermuxAmSocketServer
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment
import com.termux.shared.termux.theme.TermuxThemeUtils
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import io.sentry.Sentry
import io.sentry.protocol.SentryId
import kotlinx.coroutines.test.runTest
import org.adfa.constants.GRADLE_DISTRIBUTION_NAME
import org.adfa.constants.GRADLE_LINKED_JARS_FILE
import org.appdevforall.codeonthego.assets.SetupMarker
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

	private val originalRoot: File? = Environment.ROOT
	private val originalGradleDists: File? = Environment.GRADLE_DISTS
	private val originalLocalMavenDir: File? = Environment.LOCAL_MAVEN_DIR
	private lateinit var gradleHome: File

	@Before
	fun setup() {
		Environment.ROOT = temp.root
		Environment.GRADLE_DISTS = temp.newFolder("gradle-dists")
		Environment.LOCAL_MAVEN_DIR = temp.newFolder("localMvnRepository")
		gradleHome = File(Environment.GRADLE_DISTS, GRADLE_DISTRIBUTION_NAME).apply { mkdirs() }
		mockkStatic(Sentry::class)
		every { Sentry.captureException(any()) } returns SentryId.EMPTY_ID
	}

	@After
	fun tearDown() {
		Environment.ROOT = originalRoot
		Environment.GRADLE_DISTS = originalGradleDists
		Environment.LOCAL_MAVEN_DIR = originalLocalMavenDir
		unmockkAll()
	}

	private fun writeList(text: String) = File(gradleHome, GRADLE_LINKED_JARS_FILE).writeText(text)

	@Test
	fun `app start restores a link that was lost after setup`() {
		writeList("lib/asm.jar asm.jar ${"0".repeat(64)}")
		File(Environment.LOCAL_MAVEN_DIR, "asm.jar").writeText("asm")

		TermuxApplicationLoader.repairGradleJarLinks()

		assertThat(File(gradleHome, "lib/asm.jar").readText()).isEqualTo("asm")
		verify(exactly = 0) { Sentry.captureException(any()) }
	}

	@Test
	fun `app start leaves an unfinished setup alone`() {
		SetupMarker.create()
		writeList("lib/asm.jar asm.jar ${"0".repeat(64)}")
		TermuxApplicationLoader.repairGradleJarLinks()
		verify(exactly = 0) { Sentry.captureException(any()) }

		File(Environment.LOCAL_MAVEN_DIR, "asm.jar").writeText("asm")
		TermuxApplicationLoader.repairGradleJarLinks()
		assertThat(File(gradleHome, "lib/asm.jar").exists()).isFalse()
	}

	@Test
	fun `loading the Termux part makes the missing links`() =
		runTest {
			val app = mockk<IDEApplication>(relaxed = true)
			mockkStatic(
				TermuxAppSharedPreferences::class,
				TermuxAppSharedProperties::class,
				TermuxShellManager::class,
				TermuxThemeUtils::class,
				TermuxFileUtils::class,
				TermuxAmSocketServer::class,
				TermuxShellEnvironment::class,
			)
			every { TermuxAppSharedPreferences.build(any()) } returns null
			every { TermuxAppSharedProperties.init(any()) } returns mockk(relaxed = true)
			every { TermuxShellManager.init(any()) } returns mockk()
			every { TermuxThemeUtils.setAppNightMode(any<String>()) } just Runs
			every { TermuxFileUtils.isTermuxFilesDirectoryAccessible(any(), any(), any()) } returns null
			every { TermuxFileUtils.isAppsTermuxAppDirectoryAccessible(any(), any()) } returns null
			every { TermuxAmSocketServer.setupTermuxAmSocketServer(any()) } just Runs
			every { TermuxShellEnvironment.init(any()) } just Runs
			every { TermuxShellEnvironment.writeEnvironmentToFile(any()) } just Runs
			writeList("lib/asm.jar asm.jar ${"0".repeat(64)}")
			File(Environment.LOCAL_MAVEN_DIR, "asm.jar").writeText("asm")

			TermuxApplicationLoader.load(app)

			assertThat(File(gradleHome, "lib/asm.jar").readText()).isEqualTo("asm")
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
