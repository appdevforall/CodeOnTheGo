package org.appdevforall.codeonthego.indexing.jvm

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.Opcodes
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** [CombinedJarScanner.countClassFiles] must agree with what [CombinedJarScanner.scan] visits. */
@RunWith(JUnit4::class)
class CombinedJarScannerClassCountTest {
	@get:Rule
	val temp = TemporaryFolder()

	private fun classNamed(internalName: String): ByteArray =
		ClassWriter(0)
			.apply {
				visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null)
				visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null).visitEnd()
				visitEnd()
			}.toByteArray()

	private fun jar(vararg entries: Pair<String, ByteArray>): File {
		val file = temp.newFile()
		JarOutputStream(file.outputStream()).use { out ->
			for ((path, bytes) in entries) {
				out.putNextEntry(JarEntry(path))
				out.write(bytes)
				out.closeEntry()
			}
		}
		return file
	}

	private fun mixedJar(): File =
		jar(
			"a/One.class" to classNamed("a/One"),
			"a/b/Two.class" to classNamed("a/b/Two"),
			"META-INF/versions/11/a/One.class" to classNamed("a/One"),
			"module-info.class" to classNamed("module-info"),
			"a/package-info.class" to classNamed("a/package-info"),
			"a/readme.txt" to "hello".toByteArray(),
		)

	@Test
	fun `countClassFiles counts only indexable entries and matches the entries scan visits`() {
		val jar = mixedJar()
		var visited = 0

		runBlocking { CombinedJarScanner.scan(jar.toPath(), "s") { visited++ }.toList() }

		assertThat(CombinedJarScanner.countClassFiles(jar.toPath())).isEqualTo(2)
		assertThat(visited).isEqualTo(2)
	}

	@Test
	fun `countClassFiles is 0 for an unreadable or missing jar`() {
		val garbage = temp.newFile("garbage.jar").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

		assertThat(CombinedJarScanner.countClassFiles(garbage.toPath())).isEqualTo(0)
		assertThat(CombinedJarScanner.countClassFiles(temp.root.toPath().resolve("gone.jar"))).isEqualTo(0)
	}

	@Test
	fun `onClassFile is called once per indexable entry after its symbols, even when parsing fails`() {
		val jar =
			jar(
				"a/Good.class" to classNamed("a/Good"),
				"a/Broken.class" to byteArrayOf(0, 1, 2, 3),
				"a/readme.txt" to "hello".toByteArray(),
			)
		val events = mutableListOf<String>()

		runBlocking {
			CombinedJarScanner
				.scan(jar.toPath(), "s") { events += "class" }
				.collect { symbol -> events += symbol.key }
		}

		assertThat(events.count { it == "class" }).isEqualTo(2)
		assertThat(events.last()).isEqualTo("class")
		assertThat(events.indexOf("class")).isGreaterThan(events.indexOf("a/Good"))
	}
}
