package org.appdevforall.codeonthego.gradle.quickbuild

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * D8 fails on a class defined twice across its classpath ("Classpath type already present"),
 * while the proxy classpath reaches the same library through the extracted runtime AAR, the
 * compile classpath and the runtime classpath. Each class resolves from the first entry that
 * defines it, as it does for javac, and no entry's other classes are lost: below API 24 D8 needs
 * every classpath interface to forward its default methods.
 */
class FirstWinsClassFileProviderTest {
	@TempDir
	lateinit var dir: File

	@Test
	fun `a class defined by two entries resolves from the first`() {
		val compileJar = jar("compile.jar", "com/example/A.class" to "compile")
		val runtimeJar = jar("runtime.jar", "com/example/A.class" to "runtime")

		FirstWinsClassFileProvider.open(listOf(compileJar, runtimeJar)).use { provider ->
			assertThat(provider.classDescriptors).containsExactly("Lcom/example/A;")
			assertThat(bytesOf(provider, "Lcom/example/A;")).isEqualTo("compile")
		}
	}

	@Test
	fun `a partially overlapping entry still provides its other classes`() {
		val compileJar = jar("compile.jar", "com/example/A.class" to "compile")
		val runtimeJar = jar("runtime.jar", "com/example/A.class" to "runtime", "com/example/B.class" to "runtime")

		FirstWinsClassFileProvider.open(listOf(compileJar, runtimeJar)).use { provider ->
			assertThat(provider.classDescriptors).containsExactly("Lcom/example/A;", "Lcom/example/B;")
			assertThat(bytesOf(provider, "Lcom/example/B;")).isEqualTo("runtime")
		}
	}

	@Test
	fun `module descriptors and META-INF entries are not classes`() {
		val stdlib = jar("stdlib.jar", "META-INF/versions/9/module-info.class" to "m", "kotlin/Unit.class" to "u")
		val coroutines = jar("coroutines.jar", "module-info.class" to "m", "kotlinx/Job.class" to "j")

		FirstWinsClassFileProvider.open(listOf(stdlib, coroutines)).use { provider ->
			assertThat(provider.classDescriptors).containsExactly("Lkotlin/Unit;", "Lkotlinx/Job;")
		}
	}

	@Test
	fun `a class directory entry provides its classes`() {
		val classesDir = File(dir, "classes").apply { File(this, "com/example").mkdirs() }
		File(classesDir, "com/example/A.class").writeText("directory")
		val runtimeJar = jar("runtime.jar", "com/example/A.class" to "runtime")

		FirstWinsClassFileProvider.open(listOf(classesDir, runtimeJar)).use { provider ->
			assertThat(bytesOf(provider, "Lcom/example/A;")).isEqualTo("directory")
		}
	}

	@Test
	fun `a missing entry provides nothing`() {
		val only = jar("only.jar", "com/example/A.class" to "only")

		FirstWinsClassFileProvider.open(listOf(File(dir, "absent.jar"), only)).use { provider ->
			assertThat(provider.classDescriptors).containsExactly("Lcom/example/A;")
		}
	}

	@Test
	fun `an unknown descriptor resolves to null`() {
		FirstWinsClassFileProvider.open(emptyList()).use { provider ->
			assertThat(provider.getProgramResource("Lcom/example/Absent;")).isNull()
		}
	}

	private fun bytesOf(
		provider: FirstWinsClassFileProvider,
		descriptor: String,
	): String = String(provider.getProgramResource(descriptor)!!.bytes)

	private fun jar(
		name: String,
		vararg entries: Pair<String, String>,
	): File {
		val file = File(dir, name)
		ZipOutputStream(file.outputStream()).use { zip ->
			entries.forEach { (entry, content) ->
				zip.putNextEntry(ZipEntry(entry))
				zip.write(content.toByteArray())
				zip.closeEntry()
			}
		}
		return file
	}
}
