package org.appdevforall.codeonthego.javac.services.fs

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.zipfs2.listing.JarListingCache
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A file manager that is still compiling at shutdown keeps reading the JAR file systems it opened,
 * so they leave the cache at once but close only when [CachingJarFileSystemProvider.closeAll] runs.
 */
class CachingJarFileSystemProviderDetachTest {
	private lateinit var tmpDir: File
	private lateinit var lib: Path
	private lateinit var rJar: Path

	@Before
	fun setUp() {
		CachingJarFileSystemProvider.clearCache()
		tmpDir = Files.createTempDirectory("detach").toFile()
		lib = writeJar(File(tmpDir, "lib.jar"), "a/A.class")
		rJar = writeJar(File(tmpDir, "R.jar"), "a/R.class")
	}

	@After
	fun tearDown() {
		CachingJarFileSystemProvider.clearCache()
		tmpDir.deleteRecursively()
	}

	@Test
	fun `detached file systems stay open until closed, and the next open gets a fresh one`() {
		val opened = CachingJarFileSystemProvider.newFileSystem(lib)!!

		val detached = CachingJarFileSystemProvider.detachAll()

		assertThat(detached).containsExactly(opened)
		assertThat(opened.isOpen).isTrue()
		assertThat(Files.exists(opened.getPath("a/A.class"))).isTrue()
		val next = CachingJarFileSystemProvider.newFileSystem(lib)!!
		assertThat(next).isNotSameInstanceAs(opened)

		CachingJarFileSystemProvider.closeAll(detached)

		assertThat(opened.isOpen).isFalse()
		assertThat(next.isOpen).isTrue()
	}

	@Test
	fun `detachForPaths takes the matching and the retired file systems, and leaves the rest cached`() {
		val kept = CachingJarFileSystemProvider.newFileSystem(lib)!!
		val resources = CachingJarFileSystemProvider.newFileSystem(rJar)!!
		// A rewritten JAR gets a new listing, which retires the file system on the old one.
		writeJar(lib.toFile(), "b/Another.class")
		JarListingCache.SHARED.get(lib)
		val current = CachingJarFileSystemProvider.newFileSystem(lib)!!
		assertThat(current).isNotSameInstanceAs(kept)

		val detached = CachingJarFileSystemProvider.detachForPaths { it.endsWith("/R.jar") }

		assertThat(detached).containsExactly(resources, kept)
		assertThat(detached.all { it.isOpen }).isTrue()
		assertThat(CachingJarFileSystemProvider.newFileSystem(lib)).isSameInstanceAs(current)
		CachingJarFileSystemProvider.closeAll(detached)
	}
}

private fun writeJar(
	file: File,
	entry: String,
): Path {
	ZipOutputStream(file.outputStream()).use { zip ->
		zip.putNextEntry(ZipEntry(entry))
		zip.write(byteArrayOf(0))
		zip.closeEntry()
	}
	return file.toPath()
}
