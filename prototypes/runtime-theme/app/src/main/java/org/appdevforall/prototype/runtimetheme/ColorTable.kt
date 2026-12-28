package org.appdevforall.prototype.runtimetheme

import android.content.res.Resources
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes a resources.arsc holding only color values, under the ids of the app's own colors.
 *
 * Material has a writer for this, but it is package-private and names the color type by a fixed
 * position. Here that broke the next lookup of an overridden color's type name.
 */
object ColorTable {
	private const val CONFIG_SIZE = 64
	private const val SPEC_PUBLIC = 0x40000000
	private const val ENTRY_PUBLIC: Short = 0x0002
	private const val TYPE_COLOR_ARGB8: Byte = 0x1c

	/** [sdkVersion] 0 writes the default configuration; higher values outrank it. */
	fun create(
		resources: Resources,
		colors: Map<Int, Int>,
		sdkVersion: Int = 0,
	): ByteArray {
		val sorted = colors.entries.sortedBy { it.key }
		val packageId = sorted.first().key ushr 24
		val typeId = (sorted.first().key ushr 16) and 0xff
		check(sorted.all { it.key ushr 16 == sorted.first().key ushr 16 }) { "only colors of one package" }
		val names = sorted.map { resources.getResourceEntryName(it.key) }
		val entryCount = (sorted.last().key and 0xffff) + 1
		val indexOf = sorted.withIndex().associate { (i, e) -> (e.key and 0xffff) to i }

		val typeNames = stringPool((1 until typeId).map { "?$it" } + "color")
		val keyNames = stringPool(names)

		val typeSpec =
			chunk(0x0202, 16, 16 + 4 * entryCount) {
				put(typeId.toByte()).put(0).putShort(0).putInt(entryCount)
				repeat(entryCount) { putInt(if (it in indexOf) SPEC_PUBLIC else 0) }
			}

		val header = 20 + CONFIG_SIZE
		val entriesStart = header + 4 * entryCount
		val type =
			chunk(0x0201, header, entriesStart + 16 * sorted.size) {
				put(typeId.toByte()).put(0).putShort(0).putInt(entryCount).putInt(entriesStart)
				val config = position()
				putInt(CONFIG_SIZE)
				putShort(config + 24, sdkVersion.toShort())
				position(config + CONFIG_SIZE)
				repeat(entryCount) { putInt(indexOf[it]?.let { i -> i * 16 } ?: -1) }
				sorted.forEachIndexed { i, (_, color) ->
					putShort(8).putShort(ENTRY_PUBLIC).putInt(i)
					putShort(8).put(0).put(TYPE_COLOR_ARGB8).putInt(color)
				}
			}

		val packageHeader = 288
		val packageSize = packageHeader + typeNames.size + keyNames.size + typeSpec.size + type.size
		val pack =
			chunk(0x0200, packageHeader, packageSize) {
				putInt(packageId)
				val name = position()
				val packageName = resources.getResourcePackageName(sorted.first().key)
				packageName.take(127).forEach { putChar(it) }
				position(name + 256)
				putInt(packageHeader).putInt(0).putInt(packageHeader + typeNames.size).putInt(0).putInt(0)
				put(typeNames).put(keyNames).put(typeSpec).put(type)
			}

		val values = stringPool(emptyList())
		return chunk(0x0002, 12, 12 + values.size + pack.size) {
			putInt(1)
			put(values).put(pack)
		}
	}

	private fun chunk(
		type: Int,
		headerSize: Int,
		size: Int,
		body: ByteBuffer.() -> Unit,
	): ByteArray {
		val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
		buffer.putShort(type.toShort()).putShort(headerSize.toShort()).putInt(size)
		buffer.body()
		return buffer.array()
	}

	/** A UTF-8 string pool; resource names are short ASCII, so one length byte each is enough. */
	private fun stringPool(strings: List<String>): ByteArray {
		val data = ByteArrayOutputStream()
		val offsets =
			strings.map { s ->
				check(s.length < 128 && s.all { it.code < 128 }) { "unsupported name $s" }
				data.size().also {
					data.write(s.length)
					data.write(s.length)
					data.write(s.toByteArray())
					data.write(0)
				}
			}
		while (data.size() % 4 != 0) data.write(0)
		val stringsStart = 28 + 4 * strings.size
		return chunk(0x0001, 28, stringsStart + data.size()) {
			putInt(strings.size).putInt(0).putInt(0x100)
			putInt(if (strings.isEmpty()) 0 else stringsStart).putInt(0)
			offsets.forEach { putInt(it) }
			put(data.toByteArray())
		}
	}
}
