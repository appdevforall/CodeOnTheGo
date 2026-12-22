package com.itsaky.androidide.plugins.tasks

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Reads TraceReferences' report on the dexed payload and the class list of an APK, for
 * [TraceKotlinPayloadTask]. TraceReferences reads only class files from `--target` and `--lib`, so the
 * APK itself cannot be a target: what the app's class jars leave missing is looked up here instead.
 */
internal object KotlinPayloadTrace {
	/** Packages whose classes the app must hold: a payload reference into them that nothing resolves fails at run time. */
	val OWN_PACKAGES = listOf("org.appdevforall.", "com.itsaky.", "j$.")

	private val MISSING_CLASS = Regex("""Missing class ([\w$.]+)""")

	// "Missing method void a.B.c(int)", "Missing field int a.B.c": the owner is everything before the last dot.
	private val MISSING_MEMBER = Regex("""Missing (method|field) \S+ ([\w$.]+)\.[\w$<>-]+""")

	data class Result(
		/** Classes no input defines, the APK's dex included. */
		val missingClasses: List<String>,
		/** Members missing from a class that some input defines, other than a class only the APK holds. */
		val missingMembers: List<String>,
	) {
		/** The entries that name a class in [OWN_PACKAGES]. */
		val blockers: List<String>
			get() =
				missingClasses.filter(::isOwn) +
					missingMembers.filter { line ->
						MISSING_MEMBER
							.find(line)
							?.groupValues
							?.get(2)
							?.let(::isOwn) == true
					}
	}

	fun isOwn(className: String): Boolean = OWN_PACKAGES.any(className::startsWith)

	/** The class a "Missing class" or "Missing method/field" line names, or null for any other line. */
	fun owner(line: String): String? {
		val text = line.removePrefix("Error: ").trim().substringBefore(" (referenced from")
		return MISSING_CLASS.matchEntire(text)?.groupValues?.get(1) ?: MISSING_MEMBER.find(text)?.groupValues?.get(2)
	}

	/**
	 * Splits [output] into the classes that neither the targets nor [apkClasses] define, and the missing
	 * members of the rest. A member of a class only the APK holds, not [targetClasses] (in practice the
	 * desugared library's j$ classes), is left out: a class list has no members to check it against.
	 * A member of a class the app's class jars hold is kept, though the APK holds that class too.
	 */
	fun read(
		output: String,
		apkClasses: Set<String>,
		targetClasses: Set<String>,
	): Result {
		val lines =
			output
				.lineSequence()
				.map { it.removePrefix("Error: ").trim() }
				.distinct()
				.toList()
		val classes =
			lines
				.mapNotNull { MISSING_CLASS.matchEntire(it.substringBefore(" (referenced from"))?.groupValues?.get(1) }
				.toSortedSet()
		val members =
			lines
				.filter { line ->
					val owner = MISSING_MEMBER.find(line)?.groupValues?.get(2) ?: return@filter false
					owner !in classes && (owner in targetClasses || owner !in apkClasses)
				}.sorted()
		return Result(classes.filter { it !in apkClasses }, members)
	}

	/** The classes the class jars or directories in [files] hold, as Java names. */
	fun classNames(files: Collection<File>): Set<String> =
		buildSet {
			files.forEach { file ->
				when {
					file.isDirectory -> {
						file
							.walk()
							.filter { it.isFile }
							.forEach { addClass(it.relativeTo(file).invariantSeparatorsPath) }
					}

					file.isFile -> {
						ZipFile(file).use { zip -> zip.entries().asSequence().forEach { addClass(it.name) } }
					}
				}
			}
		}

	// META-INF/versions/<n>/ holds other releases of classes the jar's root already names.
	private fun MutableSet<String>.addClass(path: String) {
		if (path.endsWith(".class") && !path.startsWith("META-INF/") && path != "module-info.class") {
			add(path.removeSuffix(".class").replace('/', '.'))
		}
	}

	/** The classes every `classes*.dex` of [apk] defines, as Java names. */
	fun apkClassNames(apk: File): Set<String> =
		ZipFile(apk).use { zip ->
			zip
				.entries()
				.asSequence()
				.filter { DEX_ENTRY.matches(it.name) }
				.flatMap { entry -> dexClassNames(zip.getInputStream(entry).use { it.readBytes() }) }
				.toSet()
		}

	private val DEX_ENTRY = Regex("""classes\d*\.dex""")

	/** The classes a dex file defines: class_defs -> type_ids -> string_ids, per the dex format. */
	fun dexClassNames(dex: ByteArray): List<String> {
		val buffer = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN)
		require(dex.size >= HEADER_SIZE && String(dex, 0, 4, Charsets.US_ASCII) == "dex\n") { "not a dex file" }
		val stringIdsOff = buffer.getInt(0x3C)
		val typeIdsOff = buffer.getInt(0x44)
		val classDefsSize = buffer.getInt(0x60)
		val classDefsOff = buffer.getInt(0x64)
		return (0 until classDefsSize).map { i ->
			val typeIdx = buffer.getInt(classDefsOff + i * CLASS_DEF_SIZE)
			val stringIdx = buffer.getInt(typeIdsOff + typeIdx * 4)
			var offset = buffer.getInt(stringIdsOff + stringIdx * 4)
			// Skip the uleb128 UTF-16 length; the MUTF-8 bytes end at a NUL.
			while (dex[offset].toInt() and 0x80 != 0) offset++
			offset++
			var end = offset
			while (dex[end].toInt() != 0) end++
			// Class descriptors hold no NUL or supplementary characters, where MUTF-8 differs from UTF-8.
			val descriptor = String(dex, offset, end - offset, Charsets.UTF_8)
			descriptor.removePrefix("L").removeSuffix(";").replace('/', '.')
		}
	}

	private const val HEADER_SIZE = 0x70
	private const val CLASS_DEF_SIZE = 32
}
