package com.itsaky.androidide.plugins.tasks

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class KotlinPayloadTraceTest {
	@get:Rule
	val tmp = TemporaryFolder()

	/** A dex holding only the tables [KotlinPayloadTrace.dexClassNames] reads, one class per descriptor. */
	private fun dex(vararg descriptors: String): ByteArray {
		val n = descriptors.size
		val stringIdsOff = 0x70
		val typeIdsOff = stringIdsOff + 4 * n
		val classDefsOff = typeIdsOff + 4 * n
		var dataOff = classDefsOff + 32 * n
		val data = descriptors.map { byteArrayOf(it.length.toByte()) + it.toByteArray() + 0 }
		val buffer = ByteBuffer.allocate(dataOff + data.sumOf { it.size }).order(ByteOrder.LITTLE_ENDIAN)
		buffer.put("dex\n035\u0000".toByteArray())
		buffer
			.putInt(0x38, n)
			.putInt(0x3C, stringIdsOff)
			.putInt(0x40, n)
			.putInt(0x44, typeIdsOff)
		buffer.putInt(0x60, n).putInt(0x64, classDefsOff)
		// Types in reverse order, so a parser that confused class, type and string indices would misname them.
		data.forEachIndexed { i, bytes ->
			buffer.putInt(stringIdsOff + 4 * i, dataOff)
			buffer.position(dataOff)
			buffer.put(bytes)
			dataOff += bytes.size
			buffer.putInt(typeIdsOff + 4 * (n - 1 - i), i)
			buffer.putInt(classDefsOff + 32 * i, n - 1 - i)
		}
		return buffer.array()
	}

	@Test
	fun `a dex lists the classes it defines`() {
		assertThat(KotlinPayloadTrace.dexClassNames(dex("La/B;", "Lj$/util/stream/Stream;", "La/B\$C;")))
			.containsExactly("a.B", "j$.util.stream.Stream", "a.B\$C")
			.inOrder()
	}

	@Test
	fun `an APK lists the classes of every classes dex and nothing else`() {
		val apk = tmp.root.resolve("app.apk")
		ZipOutputStream(apk.outputStream()).use { zip ->
			for ((name, bytes) in listOf(
				"classes.dex" to dex("La/A;"),
				"classes2.dex" to dex("Lj$/util/Optional;"),
				"assets/other.dex" to dex("Lx/X;"),
			)) {
				zip.putNextEntry(ZipEntry(name))
				zip.write(bytes)
				zip.closeEntry()
			}
		}

		assertThat(KotlinPayloadTrace.apkClassNames(apk)).containsExactly("a.A", "j$.util.Optional")
	}

	@Test
	fun `what the APK defines is not missing, and only own packages block`() {
		val output =
			"""
			Error: Missing class j${'$'}.util.stream.Stream (referenced from: void k.K.k())
			Missing class j${'$'}.util.Optional (referenced from: void k.K.k())
			Missing class com.sun.jna.Native (referenced from: void k.K.k())
			Missing class com.sun.jna.Native (referenced from: void k.K.l())
			Missing class org.appdevforall.codeonthego.Gone (referenced from: void k.K.k())
			Missing method void org.appdevforall.codeonthego.Here.renamed(int) (referenced from: void k.K.k())
			Missing method void org.appdevforall.codeonthego.Here.take(j${'$'}.util.function.Consumer) (referenced from: void k.K.k())
			Missing method void j${'$'}.util.Optional.ifPresent(j${'$'}.util.function.Consumer) (referenced from: void k.K.k())
			Missing field int kotlin.Pair.gone (referenced from: void k.K.k())
			Missing method void com.sun.jna.Native.load() (referenced from: void k.K.k())
			""".trimIndent()

		// As in a real APK, the dex holds the app's classes too, not only the desugared library.
		val appClasses = setOf("org.appdevforall.codeonthego.Here", "kotlin.Pair")
		val result = KotlinPayloadTrace.read(output, apkClasses = appClasses + "j$.util.Optional", targetClasses = appClasses)

		assertThat(result.missingClasses)
			.containsExactly("com.sun.jna.Native", "j$.util.stream.Stream", "org.appdevforall.codeonthego.Gone")
			.inOrder()
		assertThat(result.missingMembers.map { it.substringBefore(" (") })
			.containsExactly(
				"Missing field int kotlin.Pair.gone",
				"Missing method void org.appdevforall.codeonthego.Here.renamed(int)",
				"Missing method void org.appdevforall.codeonthego.Here.take(j$.util.function.Consumer)",
			).inOrder()
		assertThat(result.blockers.map { it.substringBefore(" (") })
			.containsExactly(
				"j$.util.stream.Stream",
				"org.appdevforall.codeonthego.Gone",
				"Missing method void org.appdevforall.codeonthego.Here.renamed(int)",
				"Missing method void org.appdevforall.codeonthego.Here.take(j$.util.function.Consumer)",
			)
	}

	@Test
	fun `the owner of a line is its class, never a type in its signature`() {
		assertThat(KotlinPayloadTrace.owner("Error: Missing class j${'$'}.util.Optional (referenced from: void k.K.k())"))
			.isEqualTo("j$.util.Optional")
		assertThat(KotlinPayloadTrace.owner("Missing method void a.B.c(j${'$'}.util.function.Consumer) (referenced from: void k.K.k())"))
			.isEqualTo("a.B")
		assertThat(KotlinPayloadTrace.owner("Missing field j${'$'}.util.Optional a.B.f (referenced from: void k.K.k())")).isEqualTo("a.B")
		assertThat(KotlinPayloadTrace.owner("Warning: something else")).isNull()
	}

	@Test
	fun `class names come from jars and directories, without other releases or module-info`() {
		val jar = tmp.root.resolve("a.jar")
		ZipOutputStream(jar.outputStream()).use { zip ->
			for (name in listOf("a/A.class", "a/A\$1.class", "META-INF/versions/11/a/A.class", "module-info.class", "a/res.txt")) {
				zip.putNextEntry(ZipEntry(name))
				zip.closeEntry()
			}
		}
		val dir = tmp.newFolder("classes")
		dir.resolve("b").mkdirs()
		dir.resolve("b/B.class").writeText("")

		assertThat(KotlinPayloadTrace.classNames(listOf(jar, dir))).containsExactly("a.A", "a.A\$1", "b.B")
	}
}
