package org.appdevforall.codeonthego.lsp.java.compiler

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.appdevforall.codeonthego.javac.services.fs.CachingJarFileSystemProvider
import org.appdevforall.codeonthego.lsp.java.JavaLSPTest
import org.appdevforall.codeonthego.projects.api.Workspace
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What the session does with the JAR file systems and file managers the language server shares with it. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.DEFAULT_VALUE_STRING)
class JavaCompilerSessionImplTest {
	@get:Rule
	val temporaryFolder = TemporaryFolder()

	@Before
	fun setup() {
		JavaLSPTest.setup()
		mockkStatic(SourceFileManager::class)
	}

	@After
	fun tearDown() {
		unmockkStatic(SourceFileManager::class)
	}

	// The re-sync reset drops R.jar's file system so completions see new resources, and closes it, with
	// the retired ones, only once the file managers it cleared are closed: a compile still running on
	// one of them reads class files through it.
	@Test
	fun `a reset closes R jar's file system only once the file managers are closed`() {
		val rJar = newJar("R.jar")
		val lib = newJar("lib.jar")
		val resources = CachingJarFileSystemProvider.newFileSystem(rJar)!!
		val library = CachingJarFileSystemProvider.newFileSystem(lib)!!
		val fileManagersClosed = CompletableFuture<Void>()
		every { SourceFileManager.clearCache() } returns fileManagersClosed

		JavaCompilerSessionImpl().resetProject(emptyWorkspace())

		assertThat(CachingJarFileSystemProvider.newFileSystem(rJar)).isNotSameInstanceAs(resources)
		assertThat(resources.isOpen).isTrue()
		assertThat(CachingJarFileSystemProvider.newFileSystem(lib)).isSameInstanceAs(library)
		fileManagersClosed.complete(null)
		assertThat(resources.isOpen).isFalse()
		assertThat(library.isOpen).isTrue()
	}

	@Test
	fun `close completes only once the file managers are closed`() {
		val fileManagersClosed = CompletableFuture<Void>()
		every { SourceFileManager.clearCache() } returns fileManagersClosed

		val closed = JavaCompilerSessionImpl().close()

		assertThat(closed.isDone).isFalse()
		fileManagersClosed.complete(null)
		assertThat(closed.isDone).isTrue()
	}

	// A failed class initialization leaves javac's classes unusable, and shutdown must go on.
	@Test
	fun `close does not throw when a step fails`() {
		every { SourceFileManager.clearCache() } throws NoClassDefFoundError("SourceFileManager")

		assertThat(JavaCompilerSessionImpl().close().isDone).isTrue()
	}

	private fun newJar(name: String): Path {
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
