package org.appdevforall.codeonthego.indexing.jvm

import org.jetbrains.org.objectweb.asm.ClassWriter
import org.jetbrains.org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val FIXTURE_ENTRY_TIME = 1_600_000_000_000L

/** The bytes of an empty public class named [internalName]. */
internal fun classBytes(internalName: String): ByteArray =
	ClassWriter(0)
		.apply {
			visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null)
			visitEnd()
		}.toByteArray()

/** Writes [jar] with [entries] (name to bytes) in order, each stamped [entryTime]. */
internal fun writeJar(
	jar: File,
	entries: List<Pair<String, ByteArray>>,
	entryTime: Long = FIXTURE_ENTRY_TIME,
): File {
	jar.parentFile?.mkdirs()
	ZipOutputStream(jar.outputStream()).use { out ->
		for ((name, bytes) in entries) {
			out.putNextEntry(ZipEntry(name).apply { time = entryTime })
			out.write(bytes)
			out.closeEntry()
		}
	}
	return jar
}

/** Writes [jar] holding the classes [internalNames]; another [entryTime] gives the same classes in other bytes. */
internal fun writeClassesJar(
	jar: File,
	vararg internalNames: String,
	entryTime: Long = FIXTURE_ENTRY_TIME,
): File = writeJar(jar, internalNames.map { "$it.class" to classBytes(it) }, entryTime)

/** Damages the data of [jar]'s first entry, leaving its central directory, and so its identity, intact. */
internal fun corruptFirstEntry(jar: File) {
	val bytes = jar.readBytes()
	// A local file header is 30 bytes, then the name and the extra field, whose lengths it holds.
	val nameLength = (bytes[26].toInt() and 0xff) or ((bytes[27].toInt() and 0xff) shl 8)
	val extraLength = (bytes[28].toInt() and 0xff) or ((bytes[29].toInt() and 0xff) shl 8)
	val data = 30 + nameLength + extraLength
	for (i in data + 10 until data + 20) bytes[i] = (bytes[i].toInt() xor 0xff).toByte()
	jar.writeBytes(bytes)
}
