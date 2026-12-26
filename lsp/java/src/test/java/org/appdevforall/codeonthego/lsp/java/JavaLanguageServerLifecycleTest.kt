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
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.javac.services.fs.CacheFSInfoSingleton
import org.appdevforall.codeonthego.javac.services.fs.CachingJarFileSystemProvider
import org.appdevforall.codeonthego.lsp.api.IServerSettings
import org.appdevforall.codeonthego.lsp.java.actions.BaseJavaCodeAction
import org.appdevforall.codeonthego.lsp.java.compiler.JavaCompilerService
import org.appdevforall.codeonthego.lsp.java.compiler.SourceFileManager
import org.appdevforall.codeonthego.lsp.models.DiagnosticResult
import org.appdevforall.codeonthego.lsp.models.FailureType
import org.appdevforall.codeonthego.lsp.models.LSPFailure
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.api.ModuleProject
import org.appdevforall.codeonthego.projects.api.Workspace
import org.appdevforall.codeonthego.utils.Environment
import org.junit.After
import org.junit.AfterClass
import org.junit.BeforeClass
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
import java.util.concurrent.Executors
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
	companion object {
		private var previousAndroidJar: File? = null

		// JavaCompilerService's static initializer reads ANDROID_JAR, and these tests reach it. Unset,
		// the initializer fails, and the class stays unusable for every later test class in this JVM
		// (JavaLSPTest and the completion tests), which happens whenever this class runs first.
		// Restoring it afterwards can't undo that initialization: if this class runs first,
		// NO_MODULE_COMPILER keeps this placeholder's (empty) boot classpath for the whole JVM.
		@JvmStatic
		@BeforeClass
		fun setUpEnvironment() {
			previousAndroidJar = Environment.ANDROID_JAR
			if (Environment.ANDROID_JAR == null) {
				Environment.ANDROID_JAR = File("android.jar")
			}
		}

		@JvmStatic
		@AfterClass
		fun tearDownEnvironment() {
			Environment.ANDROID_JAR = previousAndroidJar
		}
	}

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
		JavaCompilerProvider.setLifecycle(null)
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
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		runCatching { server.getCompiler(temporaryFolder.newFile("A.java").toPath()) }
		val jar = newJar()
		val fileSystem = CachingJarFileSystemProvider.newFileSystem(jar)!!
		val fileManagersClosed = CompletableFuture<Void>()
		mockkStatic(SourceFileManager::class)
		try {
			every { SourceFileManager.clearCache() } returns fileManagersClosed

			server.shutdown()

			assertThat(fileSystem.isOpen).isTrue()
			// The next project must not get the file system that is waiting to close.
			assertThat(CachingJarFileSystemProvider.newFileSystem(jar)).isNotSameInstanceAs(fileSystem)
			fileManagersClosed.complete(null)
			assertThat(fileSystem.isOpen).isFalse()
		} finally {
			unmockkStatic(SourceFileManager::class)
		}
	}

	// The re-sync reset drops R.jar's file system so completions see new resources, and closes it, with
	// the retired ones, only once the file managers it cleared are closed: a compile still running on
	// one of them reads class files through it.
	@Test
	fun `a re-sync closes R jar's file system only once the file managers are closed`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		val rJar = newJar("R.jar")
		val lib = newJar()
		val resources = CachingJarFileSystemProvider.newFileSystem(rJar)!!
		val library = CachingJarFileSystemProvider.newFileSystem(lib)!!
		val fileManagersClosed = CompletableFuture<Void>()
		mockkStatic(SourceFileManager::class)
		try {
			every { SourceFileManager.clearCache() } returns fileManagersClosed

			server.getCompiler(temporaryFolder.newFile("A.java").toPath())

			assertThat(CachingJarFileSystemProvider.newFileSystem(rJar)).isNotSameInstanceAs(resources)
			assertThat(resources.isOpen).isTrue()
			assertThat(CachingJarFileSystemProvider.newFileSystem(lib)).isSameInstanceAs(library)
			fileManagersClosed.complete(null)
			assertThat(resources.isOpen).isFalse()
			assertThat(library.isOpen).isTrue()
		} finally {
			unmockkStatic(SourceFileManager::class)
		}
	}

	// A re-sync sets the lifecycle back to PENDING while the last project's compilers are alive,
	// so whether shutdown tears javac state down can't depend on INITIALIZED. The flag is set before
	// the reset runs, so a reset that fails partway, and may have built compilers, counts too.
	@Test
	fun `a reset counts as javac use, even across a re-sync`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		runCatching { server.getCompiler(temporaryFolder.newFile("A.java").toPath()) }

		server.setupWithProject(emptyWorkspace())

		assertThat(server.hasUsedJavac).isTrue()
	}

	// A re-sync puts the lifecycle back to PENDING, but the compilers and file managers built
	// before it are still alive, so shutdown must tear them down.
	@Test
	fun `shutdown after Java use and a re-sync tears down javac state`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		runCatching { server.getCompiler(temporaryFolder.newFile("A.java").toPath()) }
		server.setupWithProject(emptyWorkspace())
		mockkStatic(SourceFileManager::class)
		try {
			every { SourceFileManager.clearCache() } returns CompletableFuture.completedFuture(null)

			server.shutdown()

			verify { SourceFileManager.clearCache() }
		} finally {
			unmockkStatic(SourceFileManager::class)
		}
	}

	// analyzeSelected() launches analyze() with no exception handler, so a reset failure thrown from
	// it would reach the app's crash handler.
	@Test
	fun `a failed reset during analysis returns no update instead of throwing`() {
		val server = newServer()
		// Diagnostics on whatever the preferences say, so analysis reaches the reset.
		server.applySettings(mockk<IServerSettings>(relaxed = true) { every { diagnosticsEnabled() } returns true })
		server.setupWithProject(emptyWorkspace())
		// Make the reset fail: with ANDROID_JAR set (see the companion), it succeeds otherwise.
		mockkStatic(SourceFileManager::class)
		val result =
			try {
				every { SourceFileManager.clearCache() } throws NoClassDefFoundError("SourceFileManager")

				runBlocking { server.analyze(temporaryFolder.newFile("A.java").toPath()) }
			} finally {
				unmockkStatic(SourceFileManager::class)
			}

		assertThat(result).isSameInstanceAs(DiagnosticResult.NO_UPDATE)
		// The analysis reached the reset; NO_UPDATE is not from an earlier exit.
		assertThat(server.hasUsedJavac).isTrue()
	}

	// ADFA-7498: code actions, the debugger and edit handlers use JavaCompilerProvider's static lookups.
	@Test
	fun `a compiler lookup after shutdown gets nothing`() {
		val server = newServer()
		server.shutdown()
		val projectManager = mockk<IProjectManager>(relaxed = true)
		mockkObject(IProjectManager.Companion)
		try {
			every { IProjectManager.getInstance() } returns projectManager

			assertThat(JavaCompilerProvider.forFile(temporaryFolder.newFile("A.java").toPath())).isNull()

			verify(exactly = 0) { projectManager.findModuleForFile(any<java.nio.file.Path>(), any()) }
		} finally {
			unmockkObject(IProjectManager.Companion)
		}
	}

	@Test
	fun `a compiler lookup runs the deferred reset and counts as javac use`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		// No module for the file, so the lookup itself builds nothing.
		val projectManager = mockk<IProjectManager>(relaxed = true)
		every { projectManager.findModuleForFile(any<java.nio.file.Path>(), any()) } returns null
		mockkObject(IProjectManager.Companion)
		try {
			every { IProjectManager.getInstance() } returns projectManager

			assertThat(JavaCompilerProvider.forFile(temporaryFolder.newFile("A.java").toPath())).isNull()

			verify { projectManager.findModuleForFile(any<java.nio.file.Path>(), any()) }
		} finally {
			unmockkObject(IProjectManager.Companion)
		}

		assertThat(server.hasUsedJavac).isTrue()
	}

	// The callers outside the server have no failure handling, so a failed reset must not throw out
	// of the lookup.
	@Test
	fun `a compiler lookup whose reset fails gets nothing instead of throwing`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		val projectManager = mockk<IProjectManager>(relaxed = true)
		mockkObject(IProjectManager.Companion)
		mockkStatic(SourceFileManager::class)
		try {
			every { IProjectManager.getInstance() } returns projectManager
			every { SourceFileManager.clearCache() } throws NoClassDefFoundError("SourceFileManager")

			assertThat(JavaCompilerProvider.forFile(temporaryFolder.newFile("A.java").toPath())).isNull()

			verify(exactly = 0) { projectManager.findModuleForFile(any<java.nio.file.Path>(), any()) }
		} finally {
			unmockkStatic(SourceFileManager::class)
			unmockkObject(IProjectManager.Companion)
		}

		assertThat(server.hasUsedJavac).isTrue()
	}

	// Applying a completion and the import chooser look compilers up on the main thread, which must
	// not run a project reset.
	@Test
	fun `a main-thread lookup does not run a pending reset`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		val projectManager = mockk<IProjectManager>(relaxed = true)
		mockkObject(IProjectManager.Companion)
		try {
			every { IProjectManager.getInstance() } returns projectManager

			assertThat(JavaCompilerProvider.forFileIfReady(temporaryFolder.newFile("A.java").toPath())).isNull()

			verify(exactly = 0) { projectManager.findModuleForFile(any<java.nio.file.Path>(), any()) }
		} finally {
			unmockkObject(IProjectManager.Companion)
		}

		assertThat(server.hasUsedJavac).isFalse()
	}

	// Nor wait for one that another thread is running.
	@Test
	fun `a main-thread lookup does not wait for a running reset`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		val resetEntered = CountDownLatch(1)
		val releaseReset = CountDownLatch(1)
		mockkStatic(SourceFileManager::class)
		val executor = Executors.newSingleThreadExecutor()
		try {
			every { SourceFileManager.clearCache() } answers {
				resetEntered.countDown()
				releaseReset.await(10, TimeUnit.SECONDS)
				CompletableFuture.completedFuture(null)
			}
			val file = temporaryFolder.newFile("A.java").toPath()
			val resetting = thread { runCatching { server.getCompiler(file) } }
			assertThat(resetEntered.await(10, TimeUnit.SECONDS)).isTrue()

			val lookup = executor.submit<JavaCompilerService?> { JavaCompilerProvider.forFileIfReady(file) }

			assertThat(lookup.get(5, TimeUnit.SECONDS)).isNull()
			releaseReset.countDown()
			resetting.join(10_000)
		} finally {
			releaseReset.countDown()
			executor.shutdownNow()
			unmockkStatic(SourceFileManager::class)
		}
	}

	// Applying a completion looks its compiler up just after the completion's own text change, whose
	// onContentChange() holds the lock for a moment on another thread.
	@Test
	fun `a main-thread lookup waits out a brief hold of the lock`() {
		val server = newServer()
		val held = CountDownLatch(1)
		val release = CountDownLatch(1)
		val provider = mockk<JavaCompilerProvider>()
		every { provider.destroy() } answers {
			held.countDown()
			release.await(10, TimeUnit.SECONDS)
			Unit
		}
		val projectManager = mockk<IProjectManager>(relaxed = true)
		every { projectManager.findModuleForFile(any<Path>(), any()) } returns null
		mockkStatic(JavaCompilerProvider::class)
		mockkObject(IProjectManager.Companion)
		try {
			every { JavaCompilerProvider.getInstance() } returns provider
			every { IProjectManager.getInstance() } returns projectManager
			val holder = thread { server.handleFailure(LSPFailure(FailureType.COMPLETION, IllegalStateException("test"))) }
			assertThat(held.await(5, TimeUnit.SECONDS)).isTrue()
			val file = temporaryFolder.newFile("A.java").toPath()
			val lookup = thread { JavaCompilerProvider.forFileIfReady(file) }
			// Release once the lookup waits for the lock; without the wait it is already done.
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
			while (lookup.isAlive && lookup.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
				Thread.yield()
			}
			release.countDown()
			holder.join(10_000)
			lookup.join(10_000)

			verify { projectManager.findModuleForFile(file, false) }
		} finally {
			release.countDown()
			unmockkObject(IProjectManager.Companion)
			unmockkStatic(JavaCompilerProvider::class)
		}
	}

	// Code actions apply their rewrite in postExec, on the main thread.
	@Test
	fun `a code action applied on the main thread does not wait for a running reset`() {
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		val resetEntered = CountDownLatch(1)
		val releaseReset = CountDownLatch(1)
		val projectManager = mockk<IProjectManager>(relaxed = true)
		every { projectManager.findModuleForFile(any<Path>(), any()) } returns mockk<ModuleProject>(relaxed = true)
		val action = RecordingCodeAction()
		val executor = Executors.newSingleThreadExecutor()
		mockkStatic(SourceFileManager::class)
		mockkObject(IProjectManager.Companion)
		try {
			every { SourceFileManager.clearCache() } answers {
				resetEntered.countDown()
				releaseReset.await(10, TimeUnit.SECONDS)
				CompletableFuture.completedFuture(null)
			}
			val file = temporaryFolder.newFile("A.java")
			val resetting = thread { runCatching { server.getCompiler(file.toPath()) } }
			assertThat(resetEntered.await(10, TimeUnit.SECONDS)).isTrue()
			every { IProjectManager.getInstance() } returns projectManager
			val data = ActionData.create(mockk(relaxed = true)).apply { put(File::class.java, file) }

			executor.submit { action.performCodeAction(data, mockk(relaxed = true)) }.get(5, TimeUnit.SECONDS)

			assertThat(action.failed).isTrue()
			releaseReset.countDown()
			resetting.join(10_000)
		} finally {
			releaseReset.countDown()
			executor.shutdownNow()
			unmockkObject(IProjectManager.Companion)
			unmockkStatic(SourceFileManager::class)
		}
	}

	private class RecordingCodeAction : BaseJavaCodeAction() {
		override val id = "test.recording"
		override var label = "Recording"
		override val titleTextRes = 0
		var failed = false

		override suspend fun execAction(data: ActionData): Any = Unit

		override fun onPerformCodeActionFailed(data: ActionData) {
			failed = true
		}
	}

	@Test
	fun `a main-thread lookup with no reset pending looks the compiler up`() {
		val server = newServer()
		val projectManager = mockk<IProjectManager>(relaxed = true)
		every { projectManager.findModuleForFile(any<java.nio.file.Path>(), any()) } returns null
		mockkObject(IProjectManager.Companion)
		try {
			every { IProjectManager.getInstance() } returns projectManager

			JavaCompilerProvider.forFileIfReady(temporaryFolder.newFile("A.java").toPath())

			verify { projectManager.findModuleForFile(any<java.nio.file.Path>(), any()) }
		} finally {
			unmockkObject(IProjectManager.Companion)
		}

		assertThat(server.hasUsedJavac).isTrue()
	}

	@Test
	fun `a main-thread lookup after shutdown gets nothing`() {
		val server = newServer()
		server.shutdown()
		val projectManager = mockk<IProjectManager>(relaxed = true)
		mockkObject(IProjectManager.Companion)
		try {
			every { IProjectManager.getInstance() } returns projectManager

			assertThat(JavaCompilerProvider.forFileIfReady(temporaryFolder.newFile("A.java").toPath())).isNull()

			verify(exactly = 0) { projectManager.findModuleForFile(any<java.nio.file.Path>(), any()) }
		} finally {
			unmockkObject(IProjectManager.Companion)
		}
	}

	@Test
	fun `a completion failure destroys compilers under the lifecycle lock`() {
		val server = newServer()
		val provider = mockk<JavaCompilerProvider>()
		var lockHeld: Boolean? = null
		every { provider.destroy() } answers { lockHeld = server.holdsCompilerLifecycleLock }
		mockkStatic(JavaCompilerProvider::class)
		try {
			every { JavaCompilerProvider.getInstance() } returns provider

			server.handleFailure(LSPFailure(FailureType.COMPLETION, IllegalStateException("test")))
		} finally {
			unmockkStatic(JavaCompilerProvider::class)
		}

		assertThat(lockHeld).isTrue()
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

	// A Java file can be used after the project opens but before setupWithProject() reaches the
	// server; the compiler built then must still be torn down.
	@Test
	fun `a compiler built before project setup counts as javac use`() {
		val server = newServer()

		runCatching { server.getCompiler(temporaryFolder.newFile("A.java").toPath()) }

		assertThat(server.hasUsedJavac).isTrue()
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
		val server = newServer()
		server.setupWithProject(emptyWorkspace())
		val resetEntered = CountDownLatch(1)
		val releaseReset = CountDownLatch(1)
		mockkStatic(SourceFileManager::class)
		try {
			every { SourceFileManager.clearCache() } answers {
				if (Thread.currentThread().name == "reset") {
					resetEntered.countDown()
					releaseReset.await()
				}
				CompletableFuture.completedFuture(null)
			}
			val reset = thread(name = "reset") { runCatching { server.getCompiler(javaFile("A.java")) } }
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
			// Once by the reset, once by the deferred teardown.
			verify(exactly = 2) { SourceFileManager.clearCache() }
		} finally {
			unmockkStatic(SourceFileManager::class)
		}
	}

	// The javac caches are static, so a deferred teardown that ran after the next project's reset
	// would clear that project's state.
	@Test
	fun `the next server's reset waits for a deferred teardown`() {
		val first = newServer()
		first.setupWithProject(emptyWorkspace())
		val resetEntered = CountDownLatch(1)
		val releaseReset = CountDownLatch(1)
		val clears = CopyOnWriteArrayList<String>()
		mockkStatic(SourceFileManager::class)
		try {
			every { SourceFileManager.clearCache() } answers {
				val name = Thread.currentThread().name
				clears += name
				if (name == "first") {
					resetEntered.countDown()
					releaseReset.await()
				}
				CompletableFuture.completedFuture(null)
			}
			val firstReset = thread(name = "first") { runCatching { first.getCompiler(javaFile("A.java")) } }
			assertThat(resetEntered.await(5, TimeUnit.SECONDS)).isTrue()
			first.shutdown()
			val second = newServer()
			second.setupWithProject(emptyWorkspace())
			val secondReset = thread(name = "second") { runCatching { second.getCompiler(javaFile("B.java")) } }
			// Either parked behind the teardown or, without the wait, already through its reset.
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
			while (secondReset.state != Thread.State.WAITING && "second" !in clears && System.nanoTime() < deadline) {
				Thread.yield()
			}
			releaseReset.countDown()
			firstReset.join()
			secondReset.join()

			assertThat(clears).containsExactly("first", "JavaLanguageServerShutdown", "second").inOrder()
		} finally {
			unmockkStatic(SourceFileManager::class)
		}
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
