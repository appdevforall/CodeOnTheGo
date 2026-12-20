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
			Missing method void j${'$'}.util.Optional.ifPresent(j${'$'}.util.function.Consumer) (referenced from: void k.K.k())
			Missing field int kotlin.Pair.gone (referenced from: void k.K.k())
			Missing method void com.sun.jna.Native.load() (referenced from: void k.K.k())
			""".trimIndent()

		val result = KotlinPayloadTrace.read(output, apkClasses = setOf("j$.util.Optional"))

		assertThat(result.missingClasses)
			.containsExactly("com.sun.jna.Native", "j$.util.stream.Stream", "org.appdevforall.codeonthego.Gone")
			.inOrder()
		assertThat(result.missingMembers.map { it.substringBefore(" (") })
			.containsExactly("Missing field int kotlin.Pair.gone", "Missing method void org.appdevforall.codeonthego.Here.renamed(int)")
			.inOrder()
		assertThat(result.blockers.map { it.substringBefore(" (") })
			.containsExactly(
				"j$.util.stream.Stream",
				"org.appdevforall.codeonthego.Gone",
				"Missing method void org.appdevforall.codeonthego.Here.renamed(int)",
			)
	}
}
