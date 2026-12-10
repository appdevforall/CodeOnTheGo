package org.appdevforall.codeonthego.indexing.jvm

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.indexing.jvm.JarContentIdentity.identityOf
import org.appdevforall.codeonthego.indexing.jvm.JarContentIdentity.pathIdentity
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.util.Enumeration
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

@RunWith(JUnit4::class)
class JarContentIdentityTest {
	@get:Rule
	val temp = TemporaryFolder()

	private fun file(name: String) = File(temp.root, name)

	@Test
	fun `the same classes with other entry and file times give the same identity`() {
		val a = writeClassesJar(file("a/lib.jar"), "p/A", "p/B", entryTime = T1).apply { setLastModified(1_000_000L) }
		val b = writeClassesJar(file("b/lib.jar"), "p/A", "p/B", entryTime = T2).apply { setLastModified(9_000_000L) }

		assertThat(a.readBytes()).isNotEqualTo(b.readBytes())
		assertThat(identityOf(a)).isEqualTo(identityOf(b))
		assertThat(identityOf(a)).matches("c1:[0-9a-f]{32}")
	}

	@Test
	fun `a changed class changes the identity`() {
		val a = writeJar(file("a.jar"), listOf("p/A.class" to classBytes("p/A")))
		val b = writeJar(file("b.jar"), listOf("p/A.class" to classBytes("p/B")))

		assertThat(identityOf(a)).isNotEqualTo(identityOf(b))
	}

	@Test
	fun `entry order and entries the scanner skips do not change the identity`() {
		val a = writeClassesJar(file("a.jar"), "p/A", "p/B")
		val b =
			writeJar(
				file("b.jar"),
				listOf(
					"META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".toByteArray(),
					"p/B.class" to classBytes("p/B"),
					"README.txt" to byteArrayOf(1, 2),
					"META-INF/versions/9/p/A.class" to classBytes("p/Other"),
					"p/package-info.class" to classBytes("p/package-info"),
					"p/A.class" to classBytes("p/A"),
				),
			)

		assertThat(identityOf(b)).isEqualTo(identityOf(a))
	}

	@Test
	fun `a file that is not a readable zip gets its path identity`() {
		val garbage = file("garbage.jar").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
		val directory = file("dir.jar").apply { mkdirs() }

		for (f in listOf(garbage, directory, file("missing.jar"))) assertThat(identityOf(f)).isEqualTo(pathIdentity(f))
		assertThat(pathIdentity(garbage)).isEqualTo("p:4:${garbage.lastModified()}:" + garbage.absolutePath)
	}

	@Test
	fun `an open zip whose entries cannot be read rethrows instead of giving a path identity`() {
		val jar = writeClassesJar(file("lib.jar"), "p/A")
		val broken =
			object : ZipFile(jar) {
				override fun entries(): Enumeration<out ZipEntry> = throw ZipException("central directory unreadable")
			}

		broken.use { zip -> assertThrows(ZipException::class.java) { identityOf(zip, jar) } }
	}

	@Test
	fun `a changed unreadable file gets a new path identity`() {
		val f = file("garbage.jar").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
		val before = identityOf(f)

		f.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
		val after = identityOf(f)

		assertThat(before).startsWith("p:")
		assertThat(after).startsWith("p:")
		assertThat(after).isNotEqualTo(before)
	}

	@Test
	fun `a JAR without classes and an AAR share one identity`() {
		val empty = writeJar(file("empty.jar"), listOf("META-INF/MANIFEST.MF" to byteArrayOf(1)))
		val aar = writeJar(file("lib.aar"), listOf("AndroidManifest.xml" to byteArrayOf(2), "classes.jar" to byteArrayOf(3)))

		assertThat(identityOf(aar)).isEqualTo(identityOf(empty))
	}

	/**
	 * ADFA-7441's shipped manifest is keyed by these `c1:` values, so a change to how they are
	 * computed must fail here, and the open-ZipFile path the scan checks must give the same value.
	 */
	@Test
	fun `the identity of a fixed JAR is pinned`() {
		val jar =
			writeJar(
				file("pinned.jar"),
				listOf(
					"p/Zed.class" to classBytes("p/Zed"),
					"p/Alpha.class" to classBytes("p/Alpha"),
					"q/r/Beta.class" to classBytes("q/r/Beta"),
					"README.txt" to byteArrayOf(1, 2, 3),
				),
				entryTime = T1,
			).apply { setLastModified(1_000_000L) }

		assertThat(identityOf(jar)).isEqualTo(PINNED)
		assertThat(ZipFile(jar).use { identityOf(it, jar) }).isEqualTo(PINNED)
	}

	private companion object {
		const val T1 = 1_600_000_000_000L
		const val T2 = 1_650_000_000_000L
		const val PINNED = "c1:193f1ac4a6e563812d7e9e5344bcc8d7"
	}
}
