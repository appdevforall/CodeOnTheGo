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

package org.appdevforall.codeonthego.lsp.java

import com.google.common.truth.Truth.assertThat
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.javac.services.fs.CacheFSInfoSingleton
import org.appdevforall.codeonthego.javac.services.fs.CachingJarFileSystemProvider
import org.appdevforall.codeonthego.lsp.api.IServerSettings
import org.appdevforall.codeonthego.lsp.java.api.IJavaCompilerSession
import org.appdevforall.codeonthego.lsp.java.api.IJavaCompilerSessionFactory
import org.appdevforall.codeonthego.lsp.java.loader.JavaCompilerLoader
import org.appdevforall.codeonthego.lsp.models.DiagnosticResult
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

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

	private fun newServer(session: IJavaCompilerSession = newSession()): JavaLanguageServer {
		val factory =
			object : IJavaCompilerSessionFactory {
				override fun create() = session
			}
		return JavaLanguageServer(JavaCompilerLoader(mockk(relaxed = true), factory)).also { servers += it }
	}

	private fun newSession(fileManagersClosed: CompletableFuture<Void> = CompletableFuture.completedFuture(null)) =
		mockk<IJavaCompilerSession>(relaxed = true) { every { close() } returns fileManagersClosed }

	private fun JavaLanguageServer.editJavaFile(name: String = "A.java") {
		val file = javaFile(name)
		onContentChange(mockk<DocumentChangeEvent>(relaxed = true) { every { changedFile } returns file })
	}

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
		val fileSystem = CachingJarFileSystemProvider.newFileSystem(newJar())!!
		val server = newServer()

		server.shutdown()

		assertThat(fileSystem.isOpen).isFalse()
	}

	// A file manager still compiling at shutdown closes only when its compile ends, and the compile
	// reads class files through the cached JAR file systems until then: closing them at once failed
	// it with a ClosedFileSystemException (moto g, a project closed during an analysis).
	@Test
	fun `shutdown closes the JAR file systems only once the file managers are closed`() {
		val fileManagersClosed = CompletableFuture<Void>()
		val server = newServer(newSession(fileManagersClosed))
		server.setupWithProject(emptyWorkspace())
		server.editJavaFile()
		val jar = newJar()
		val fileSystem = CachingJarFileSystemProvider.newFileSystem(jar)!!

		server.shutdown()

		assertThat(fileSystem.isOpen).isTrue()
		// The next project must not get the file system that is waiting to close.
		assertThat(CachingJarFileSystemProvider.newFileSystem(jar)).isNotSameInstanceAs(fileSystem)
		fileManagersClosed.complete(null)
		assertThat(fileSystem.isOpen).isFalse()
	}

	// A re-sync sets the lifecycle back to PENDING while the last project's compilers are alive,
	// so whether shutdown tears javac state down can't depend on INITIALIZED. A reset
	// that fails partway, and may have built compilers, counts too: the session exists by then.
	@Test
	fun `a reset counts as javac use, even across a re-sync`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		server.editJavaFile()

		server.setupWithProject(emptyWorkspace())

		assertThat(server.hasUsedJavac).isTrue()
	}

	// A re-sync puts the lifecycle back to PENDING, but the compilers and file managers built
	// before it are still alive, so shutdown must tear them down.
	@Test
	fun `shutdown after Java use and a re-sync tears down javac state`() {
		val session = newSession()
		val server = newServer(session)
		server.setupWithProject(emptyWorkspace())
		server.editJavaFile()
		server.setupWithProject(emptyWorkspace())

		server.shutdown()

		verify { session.unregisterCodeActions() }
		verify { session.close() }
	}

	// analyzeSelected() launches analyze() with no exception handler, so a reset failure thrown from
	// it would reach the app's crash handler.
	@Test
	fun `a failed reset during analysis returns no update instead of throwing`() {
		val session = newSession()
		every { session.resetProject(any()) } throws NoClassDefFoundError("SourceFileManager")
		val server = newServer(session)
		// Diagnostics on whatever the preferences say, so analysis reaches the reset.
		server.applySettings(mockk<IServerSettings>(relaxed = true) { every { diagnosticsEnabled() } returns true })
		server.setupWithProject(emptyWorkspace())

		val result = runBlocking { server.analyze(javaFile("A.java")) }

		assertThat(result).isSameInstanceAs(DiagnosticResult.NO_UPDATE)
		// The analysis reached the reset; NO_UPDATE is not from an earlier exit.
		assertThat(server.hasUsedJavac).isTrue()
	}

	@Test
	fun `opening and re-syncing a project uses no javac`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		server.setupWithProject(emptyWorkspace())

		assertThat(server.hasUsedJavac).isFalse()
	}

	// A reset that failed in javac's class initialization (see ensureProjectReset) leaves those
	// classes unusable, so shutdown's javac teardown throws NoClassDefFoundError. The rest of
	// shutdown must still run. The teardown is made to throw here.
	@Test
	fun `shutdown completes when the javac teardown throws`() {
		val jar = temporaryFolder.newFile("lib.jar")
		ZipOutputStream(jar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("a/A.class"))
			zip.write(byteArrayOf(0))
			zip.closeEntry()
		}
		val session = newSession()
		every { session.close() } throws NoClassDefFoundError("SourceFileManager")
		val server = newServer(session)
		server.setupWithProject(emptyWorkspace())
		server.editJavaFile()
		val fileSystem = CachingJarFileSystemProvider.newFileSystem(jar.toPath())!!

		server.shutdown()

		assertThat(server.isShutDown).isTrue()
		assertThat(fileSystem.isOpen).isFalse()
	}

	// A Java file can be used after the project opens but before setupWithProject() reaches the
	// server. There is no project to compile for yet, so the carrier is not loaded.
	@Test
	fun `a Java file used before project setup loads no compiler`() {
		val server = newServer()

		server.editJavaFile()

		assertThat(server.hasUsedJavac).isFalse()
	}

	// A project whose sync fails is never set up. Its Java files can still be formatted and completed.
	@Test
	fun `a Java file can be formatted and completed before project setup`() {
		val session = newSession()
		val server = newServer(session)
		server.applySettings(mockk<IServerSettings>(relaxed = true) { every { completionsEnabled() } returns true })

		server.formatCode(mockk(relaxed = true))
		server.complete(mockk(relaxed = true) { every { file } returns javaFile("A.java") })

		verify { session.formatCode(any()) }
		verify { session.complete(any()) }
		verify(exactly = 0) { session.resetProject(any()) }
	}

	@Test
	fun `a Java file can be looked up in before project setup`() {
		val session = newSession()
		val server = newServer(session)
		server.applySettings(
			mockk<IServerSettings>(relaxed = true) {
				every { signatureHelpEnabled() } returns true
				every { definitionsEnabled() } returns true
				every { referencesEnabled() } returns true
			},
		)
		val javaFile = javaFile("A.java")

		runBlocking {
			server.signatureHelp(mockk(relaxed = true) { every { file } returns javaFile })
			server.findDefinition(mockk(relaxed = true) { every { file } returns javaFile })
			server.findReferences(mockk(relaxed = true) { every { file } returns javaFile })
		}

		coVerify { session.signatureHelp(any()) }
		coVerify { session.findDefinition(any()) }
		coVerify { session.findReferences(any()) }
	}

	@Test
	fun `a session made before project setup is reset once the project is there`() {
		val session = newSession()
		val server = newServer(session)
		server.formatCode(mockk(relaxed = true))

		server.setupWithProject(emptyWorkspace())
		server.editJavaFile()

		verify(exactly = 1) { session.resetProject(any()) }
		verify(exactly = 1) { session.registerCodeActions() }
	}

	@Test
	fun `formatting after shutdown makes no session`() {
		val server = newServer()
		server.shutdown()

		server.formatCode(mockk(relaxed = true))

		assertThat(server.hasUsedJavac).isFalse()
	}

	// Project open fills the file-attribute cache whatever the project's language.
	@Test
	fun `shutdown clears the file attribute cache even when no Java file was used`() {
		val server = newServer()
		mockkObject(CacheFSInfoSingleton)
		try {
			server.shutdown()

			verify { CacheFSInfoSingleton.clearCache() }
		} finally {
			unmockkObject(CacheFSInfoSingleton)
		}
	}

	// shutdown() runs on the main thread (onPause), and a reset holds the lock for as long as javac
	// takes to start.
	@Test
	fun `shutdown does not wait for a reset in flight`() {
		val session = newSession()
		val server = newServer(session)
		server.setupWithProject(emptyWorkspace())
		val resetEntered = CountDownLatch(1)
		val releaseReset = CountDownLatch(1)
		every { session.resetProject(any()) } answers {
			resetEntered.countDown()
			releaseReset.await()
		}
		val reset = thread(name = "reset") { server.editJavaFile() }
		assertThat(resetEntered.await(5, TimeUnit.SECONDS)).isTrue()
		try {
			CompletableFuture.runAsync { server.shutdown() }.get(2, TimeUnit.SECONDS)

			assertThat(server.isShutDown).isTrue()
			assertThat(server.teardown!!.isDone).isFalse()
		} finally {
			releaseReset.countDown()
			reset.join()
		}
		server.teardown!!.get(5, TimeUnit.SECONDS)
		verify(exactly = 1) { session.close() }
	}

	// The JAR and file-attribute caches are static, so a deferred teardown that ran after the next
	// project's reset would clear that project's state.
	@Test
	fun `the next server's reset waits for a deferred teardown`() {
		val resetEntered = CountDownLatch(1)
		val releaseReset = CountDownLatch(1)
		val events = CopyOnWriteArrayList<String>()
		val firstSession = newSession()
		every { firstSession.resetProject(any()) } answers {
			events += "first reset"
			resetEntered.countDown()
			releaseReset.await()
		}
		every { firstSession.close() } answers {
			events += "first teardown"
			CompletableFuture.completedFuture(null)
		}
		val secondSession = newSession()
		every { secondSession.resetProject(any()) } answers { events += "second reset" }
		val first = newServer(firstSession)
		first.setupWithProject(emptyWorkspace())
		val firstReset = thread(name = "first") { first.editJavaFile("A.java") }
		assertThat(resetEntered.await(5, TimeUnit.SECONDS)).isTrue()
		first.shutdown()
		val second = newServer(secondSession)
		second.setupWithProject(emptyWorkspace())
		val secondReset = thread(name = "second") { second.editJavaFile("B.java") }
		// Either parked behind the teardown or, without the wait, already through its reset.
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
		while (secondReset.state != Thread.State.WAITING && "second reset" !in events && System.nanoTime() < deadline) {
			Thread.yield()
		}
		releaseReset.countDown()
		firstReset.join()
		secondReset.join()

		assertThat(events).containsExactly("first reset", "first teardown", "second reset").inOrder()
	}

	private fun javaFile(name: String): Path =
		temporaryFolder.root
			.toPath()
			.resolve(name)
			.also { it.toFile().createNewFile() }

	private fun newJar(name: String = "lib.jar"): Path {
		val jar = temporaryFolder.newFile(name)
		ZipOutputStream(jar.outputStream()).use { zip ->
			zip.putNextEntry(ZipEntry("a/A.class"))
			zip.write(byteArrayOf(0))
			zip.closeEntry()
		}
		return jar.toPath()
	}

	private fun emptyWorkspace(): Workspace = mockk(relaxed = true) { every { subProjects } returns emptyList() }
}
