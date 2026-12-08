/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.itsaky.androidide.lsp.java

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.javac.services.fs.CachingJarFileSystemProvider
import com.itsaky.androidide.lsp.java.compiler.SourceFileManager
import com.itsaky.androidide.projects.api.Workspace
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ADFA-5052 defers the javac reset to the first real Java interaction, which makes the server's
 * lifecycle something with states rather than a single construction. These cover the transitions
 * that do not need a project fixture; the concurrent ones (an operation holding a compiler while
 * shutdown lands) are ADFA-5261.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.DEFAULT_VALUE_STRING)
class JavaLanguageServerLifecycleTest {
	// Every server registers itself on the global EventBus and adds indexing services to the
	// ProjectManagerImpl singleton in its init block, and Robolectric caches a sandbox per @Config --
	// so a server left running here would keep receiving events posted by other test classes.
	private val servers = mutableListOf<JavaLanguageServer>()

	@get:Rule
	val temporaryFolder = TemporaryFolder()

	@After
	fun tearDown() {
		servers.forEach { it.shutdown() }
		servers.clear()
	}

	private fun newServer() = JavaLanguageServer().also { servers += it }

	// The whole point of the deferral: nothing javac-related is built until a Java file is touched,
	// so shutting down before that must be a no-op rather than a teardown of things never made.
	@Test
	fun `shutdown before the first java interaction is safe`() {
		val server = newServer()

		server.shutdown()

		assertThat(server.isShutDown).isTrue()
	}

	// A server whose javac state has been destroyed does not come back because a project opened
	// afterwards -- otherwise it rebuilds compilers that nothing will shut down again.
	@Test
	fun `a project opened after shutdown does not revive the server`() {
		val server = newServer()
		server.shutdown()

		server.setupWithProject(mockk(relaxed = true))

		assertThat(server.isShutDown).isTrue()
	}

	@Test
	fun `a fresh server is not shut down`() {
		assertThat(newServer().isShutDown).isFalse()
	}

	// Project open reads the boot classpath through cached JAR file systems whatever the project's
	// language, so shutdown closes them even when no Java file was used.
	@Test
	fun `shutdown closes cached JAR file systems even when no Java file was used`() {
		val jar = temporaryFolder.newFile("lib.jar")
		ZipOutputStream(jar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("a/A.class"))
			zip.write(byteArrayOf(0))
			zip.closeEntry()
		}
		val fileSystem = CachingJarFileSystemProvider.newFileSystem(jar.toPath())!!
		val server = newServer()

		server.shutdown()

		assertThat(fileSystem.isOpen).isFalse()
	}

	// A re-sync sets the lifecycle back to PENDING while the last project's compilers are alive,
	// so whether shutdown tears javac state down can't depend on INITIALIZED. The reset itself
	// fails in a JVM test (javac's static set-up needs the device), which also covers a reset that
	// fails partway: it may have built compilers too.
	@Test
	fun `a started reset counts, even across a re-sync`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		runCatching { server.getCompiler(temporaryFolder.newFile("A.java").toPath()) }

		server.setupWithProject(emptyWorkspace())

		assertThat(server.hasStartedReset).isTrue()
	}

	@Test
	fun `opening and re-syncing a project starts no reset`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		server.setupWithProject(emptyWorkspace())

		assertThat(server.hasStartedReset).isFalse()
	}

	// A reset that failed in javac's class initialization (see ensureProjectReset) leaves those
	// classes unusable, so shutdown's javac teardown throws NoClassDefFoundError. The rest of
	// shutdown must still run. The teardown is made to throw here; in a JVM test the reset itself
	// fails too, but earlier than the classes the teardown touches.
	@Test
	fun `shutdown after a failed reset still completes`() {
		val jar = temporaryFolder.newFile("lib.jar")
		ZipOutputStream(jar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("a/A.class"))
			zip.write(byteArrayOf(0))
			zip.closeEntry()
		}
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		runCatching { server.getCompiler(temporaryFolder.newFile("A.java").toPath()) }
		val fileSystem = CachingJarFileSystemProvider.newFileSystem(jar.toPath())!!
		mockkStatic(SourceFileManager::class)
		try {
			every { SourceFileManager.clearCache() } throws NoClassDefFoundError("SourceFileManager")

			server.shutdown()
		} finally {
			unmockkStatic(SourceFileManager::class)
		}

		assertThat(server.isShutDown).isTrue()
		assertThat(fileSystem.isOpen).isFalse()
	}

	private fun emptyWorkspace(): Workspace = mockk(relaxed = true) { every { subProjects } returns emptyList() }
}
