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

package org.appdevforall.codeonthego.projects.classpath

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.javac.services.fs.CachingJarFileSystemProvider
import org.appdevforall.codeonthego.utils.FileProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Regression test for ADFA-3364: a corrupt/truncated/zero-byte JAR among the classpath entries
 * must not abort indexing of the remaining (valid) entries.
 *
 * @author Verification Agent (ADFA-3364)
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.DEFAULT_VALUE_STRING)
class JarFsClasspathReaderCorruptJarTest {
	private lateinit var tmpDir: File
	private lateinit var validJar: File
	private lateinit var corruptJar: File
	private lateinit var zeroByteJar: File

	@Before
	fun setUp() {
		// The provider caches by normalized path; start clean so prior runs cannot mask behavior.
		CachingJarFileSystemProvider.clearCache()

		tmpDir = Files.createTempDirectory("adfa3364").toFile()

		// A genuinely valid JAR known to contain android.content.Context.
		val sourceAndroidJar =
			FileProvider
				.testProjectRoot()
				.resolve("app/src/main/resources/android.jar")
				.toFile()
		assertThat(sourceAndroidJar.exists()).isTrue()

		// Copy it to a unique temp path so the FS-provider cache key is distinct per run.
		validJar = File(tmpDir, "valid.jar")
		sourceAndroidJar.copyTo(validJar, overwrite = true)

		// A truncated JAR: take the first 64 bytes of a real JAR. It has the local-file-header
		// signature but no valid end-of-central-directory record -> ZipException on open/walk.
		corruptJar = File(tmpDir, "corrupt.jar")
		val head = sourceAndroidJar.inputStream().use { it.readNBytes(64) }
		corruptJar.writeBytes(head)

		// A zero-byte file with a .jar extension -> also unreadable as a zip.
		zeroByteJar = File(tmpDir, "empty.jar")
		zeroByteJar.writeBytes(ByteArray(0))
	}

	@After
	fun tearDown() {
		CachingJarFileSystemProvider.clearCache()
		tmpDir.deleteRecursively()
	}

	/**
	 * A corrupt JAR must be skipped (its ZipException caught) with the valid JAR still indexed -
	 * an uncaught ZipException propagates out of [JarFsClasspathReader.listClasses] and aborts
	 * indexing entirely.
	 *
	 * Corrupt JAR is listed FIRST so that, if the exception aborts the loop, the valid JAR after it
	 * never gets indexed either (stronger assertion that indexing did not abort).
	 */
	@Test
	fun corruptJarDoesNotAbortIndexingOfRemainingEntries() {
		val classes =
			JarFsClasspathReader()
				.listClasses(listOf(corruptJar, zeroByteJar, validJar))

		// The valid JAR after the corrupt ones must have been fully indexed.
		val context = classes.firstOrNull { it.name == "android.content.Context" }
		assertThat(context).isNotNull()
		assertThat(context!!.packageName).isEqualTo("android.content")

		// Sanity: a non-trivial number of classes were indexed from the valid jar.
		assertThat(classes.size).isGreaterThan(100)
	}

	@Test
	fun jarWhoseFileSystemIsNotFoundIsSkippedWithoutAbortingIndexing() {
		// link/../found.jar exists for the OS (link -> real/sub, so link/.. is real) but not after the
		// provider's lexical normalize, which drops "link/..": the same split a JAR deleted between
		// the exists check and the open produces, without the timing.
		val real = File(tmpDir, "real/sub").apply { mkdirs() }.parentFile
		validJar.copyTo(File(real, "found.jar"))
		val link = File(tmpDir, "link")
		Files.createSymbolicLink(link.toPath(), File(real, "sub").toPath())
		val vanishing = File(link, "../found.jar")
		assertThat(vanishing.exists()).isTrue()

		val reader = JarFsClasspathReader()
		val classes = reader.listClasses(listOf(vanishing, validJar))

		assertThat(classes.any { it.name == "android.content.Context" }).isTrue()
		assertThat(reader.unreadableJars).containsExactly(vanishing)
	}

	/**
	 * The reader must EXPOSE the skipped JARs (not just log them) so the caller can name the offending
	 * dependency to the user and offer a recovery path (re-sync) instead of silently dropping symbols.
	 */
	@Test
	fun unreadableJarsAreCollectedForUserReporting() {
		val reader = JarFsClasspathReader()
		reader.listClasses(listOf(corruptJar, zeroByteJar, validJar))

		val skipped = reader.unreadableJars.map { it.name }.toSet()
		// Both the truncated and the zero-byte JAR are reported...
		assertThat(skipped).containsExactly("corrupt.jar", "empty.jar")
		// ...and the valid JAR is NOT reported as unreadable.
		assertThat(skipped).doesNotContain("valid.jar")
	}
}
