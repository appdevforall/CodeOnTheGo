package org.appdevforall.cotg.quickbuild.daemon.res

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/**
 * The build's R classes, as the compiler sees them behind the generated R.
 *
 * @property appFields `type/name` of every field of the app's R, mapped to whether the build
 *   declared it final.
 * @property libraryFields `type/name` of every field of the library R classes built beside it.
 */
data class BuildR(
	val appFields: Map<String, Boolean> = emptyMap(),
	val libraryFields: Set<String> = emptySet(),
) {
	/** Whether only a library's R declares [key], a `type/name`. */
	internal fun isLibraryOnly(key: String): Boolean = key !in appFields && key in libraryFields

	/**
	 * Writes this to [file] by rename, so a kill mid-write leaves no partial snapshot.
	 *
	 * @throws IOException when the file cannot be written.
	 */
	fun writeTo(file: File) {
		Files.createDirectories(file.parentFile.toPath())
		val staged = File(file.parentFile, "${file.name}.tmp")
		staged.writeText(
			buildString {
				appFields.forEach { (key, isFinal) -> append(if (isFinal) FINAL else NON_FINAL).append(' ').append(key).append('\n') }
				libraryFields.forEach { append(LIBRARY).append(' ').append(it).append('\n') }
			},
		)
		Files.move(staged.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
	}

	/** Reads what [writeTo] wrote. */
	companion object {
		private const val FINAL = "final"
		private const val NON_FINAL = "nonfinal"
		private const val LIBRARY = "library"

		/**
		 * Reads a snapshot [writeTo] wrote.
		 *
		 * @throws IOException when the file cannot be read or a line does not parse.
		 */
		fun read(file: File): BuildR {
			val appFields = HashMap<String, Boolean>()
			val libraryFields = HashSet<String>()
			file.readLines().forEach { line ->
				val parts = line.split(' ', limit = 2)
				val key = parts.getOrNull(1) ?: throw IOException("unreadable line in ${file.absolutePath}: $line")
				when (parts[0]) {
					FINAL -> appFields[key] = true
					NON_FINAL -> appFields[key] = false
					LIBRARY -> libraryFields += key
					else -> throw IOException("unreadable line in ${file.absolutePath}: $line")
				}
			}
			return BuildR(appFields, libraryFields)
		}
	}
}

/**
 * Writes the app's R classes from aapt2's text symbol table (`--output-text-symbols`), for the
 * hot compile to resolve a resource the session added (ADFA-5426).
 *
 * The classes are compile-only and never ship. The running app loads R from its installed APK,
 * parent-first, so a resource added mid-session has no field there to read; its `int` id is
 * therefore a `static final` constant here, which kotlinc and javac inline into the code they
 * compile. That also lets a `const val` or `case` on it compile, which the next Gradle build,
 * with non-final ids, rejects. A symbol the build's R already declares keeps that R's modifiers,
 * so the hot compile rejects what the Gradle build rejects and still reads the APK's field at
 * runtime. A symbol only a library's R declares is left out, since under `nonTransitiveRClass`
 * Gradle rejects it on the app's R. A styleable array cannot be inlined, so it is declared
 * without a value and a read of it still resolves against the APK's R at runtime.
 */
object RClassGenerator {
	/**
	 * Replaces the contents of [outDir] with `<namespace>/R.class` and one nested class per
	 * resource type in [textSymbols].
	 *
	 * The classes are written to a sibling staging dir and swapped in by rename, because a
	 * daemon respawn keeps [outDir] and a kill mid-write must not leave it partial; [recover]
	 * finishes a swap that a kill interrupted.
	 *
	 * @param textSymbols aapt2's `R.txt`: one `int <type> <name> <value>` or
	 *   `int[] styleable <name> { ... }` line per symbol.
	 * @param namespace the app module's namespace, which names R's package.
	 * @param buildR the build's R classes, as [readBuildR] returns them.
	 * @param outDir a directory this object owns; replaced on every call.
	 * @throws IllegalArgumentException when a line of [textSymbols] does not parse, naming it;
	 *   the symbol table is read whole before [outDir] is touched.
	 * @throws IOException when the classes cannot be written or swapped in.
	 */
	fun generate(
		textSymbols: File,
		namespace: String,
		buildR: BuildR,
		outDir: File,
	) {
		// R.txt lists every symbol of the linked table, the libraries' included.
		val types =
			parse(textSymbols.readLines())
				.mapValues { (type, symbols) -> symbols.filterNot { buildR.isLibraryOnly("$type/${it.name}") } }
				.filterValues { it.isNotEmpty() }
		val staging = stagingDir(outDir)
		val retired = retiredDir(outDir)
		clear(staging)
		write(types, namespace, buildR, staging)
		clear(retired)
		if (outDir.exists()) {
			Files.move(outDir.toPath(), retired.toPath(), StandardCopyOption.ATOMIC_MOVE)
		}
		Files.move(staging.toPath(), outDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
		retired.deleteRecursively()
	}

	/**
	 * Finishes or discards a [generate] swap that a killed daemon left behind, so the R a
	 * respawn keeps in [outDir] is whole.
	 *
	 * @param outDir the directory [generate] writes to.
	 * @throws IOException when a fully written staging dir cannot be moved into place, or a
	 *   leftover cannot be deleted.
	 */
	fun recover(outDir: File) {
		val staging = stagingDir(outDir)
		// generate moves the live R aside only once staging is fully written.
		if (!outDir.exists() && staging.isDirectory) {
			Files.move(staging.toPath(), outDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
		}
		clear(staging)
		clear(retiredDir(outDir))
	}

	/**
	 * Reads the build's R classes from the last [classpath] entry holding `<namespace>/R.class`:
	 * the app's R, and the R of every library built beside it.
	 *
	 * Searched from the end because the payload jars, the app's `R.jar` among them, come after the
	 * compile classpath, so a session opens a few jars rather than every library's. Only that
	 * `R.jar` holds the app's R, beside the R of every library the app depends on.
	 *
	 * @param classpath the session's compile classpath, jars and class directories.
	 * @param namespace the app module's namespace.
	 * @return empty when no entry holds the app's R.
	 * @throws IOException when a jar on [classpath] cannot be read.
	 */
	fun readBuildR(
		classpath: List<File>,
		namespace: String,
	): BuildR {
		val packagePath = namespace.replace('.', '/')
		for (entry in classpath.asReversed()) {
			val appFields = HashMap<String, Boolean>()
			val libraryFields = HashSet<String>()
			val holdsAppR =
				forEachNestedRClass(entry, packagePath) { classPackage, type, bytes ->
					forEachField(bytes) { name, isFinal ->
						if (classPackage == packagePath) appFields["$type/$name"] = isFinal else libraryFields += "$type/$name"
					}
				}
			if (holdsAppR) return BuildR(appFields, libraryFields)
		}
		return BuildR()
	}

	/** Where [generate] writes before swapping in; [recover] reads it after a kill. */
	internal fun stagingDir(outDir: File): File = File(outDir.parentFile, "${outDir.name}.staging")

	private fun retiredDir(outDir: File): File = File(outDir.parentFile, "${outDir.name}.retired")

	private fun clear(dir: File) {
		if (!dir.deleteRecursively()) throw IOException("could not delete ${dir.absolutePath}")
	}

	private const val NESTED_ACCESS = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL
	private val WHITESPACE = Regex("\\s+")

	/** `<package path>/R$<type>.class`, capturing the package path and the type. */
	private val NESTED_R_CLASS = Regex("(.+)/R\\$([^/$]+)\\.class")

	/**
	 * One symbol of the table.
	 *
	 * @property value the id or styleable index; null for a styleable array.
	 */
	private data class Symbol(
		val name: String,
		val value: Int?,
	)

	private fun write(
		types: Map<String, List<Symbol>>,
		namespace: String,
		buildR: BuildR,
		outDir: File,
	) {
		val outer = namespace.replace('.', '/') + "/R"
		val packageDir = File(outDir, namespace.replace('.', '/'))
		Files.createDirectories(packageDir.toPath())
		File(packageDir, "R.class").writeBytes(
			classBytes(outer) { writer ->
				types.keys.forEach { type -> writer.visitInnerClass("$outer\$$type", outer, type, NESTED_ACCESS) }
			},
		)
		types.forEach { (type, symbols) ->
			File(packageDir, "R\$$type.class").writeBytes(
				classBytes("$outer\$$type") { writer ->
					writer.visitInnerClass("$outer\$$type", outer, type, NESTED_ACCESS)
					symbols.forEach { symbol ->
						val isArray = symbol.value == null
						val isFinal = !isArray && (buildR.appFields["$type/${symbol.name}"] ?: true)
						val access = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or (if (isFinal) Opcodes.ACC_FINAL else 0)
						writer.visitField(access, symbol.name, if (isArray) "[I" else "I", null, symbol.value.takeIf { isFinal }).visitEnd()
					}
				},
			)
		}
	}

	private fun parse(lines: List<String>): Map<String, List<Symbol>> {
		val types = LinkedHashMap<String, MutableList<Symbol>>()
		lines.filter { it.isNotBlank() }.forEach { line ->
			val fields = line.trim().split(WHITESPACE, limit = 4)
			require(fields.size == 4) { "unreadable R.txt line: $line" }
			val (kind, type, name, value) = fields
			val symbol =
				when (kind) {
					// Ids are hex (0x7f0e0001); styleable indexes are decimal.
					"int" -> {
						val number = if (value.startsWith("0x")) value.drop(2).toLongOrNull(16) else value.toLongOrNull()
						Symbol(name, requireNotNull(number) { "unreadable R.txt line: $line" }.toInt())
					}

					"int[]" -> {
						Symbol(name, null)
					}

					else -> {
						throw IllegalArgumentException("unreadable R.txt line: $line")
					}
				}
			types.getOrPut(type) { mutableListOf() } += symbol
		}
		return types
	}

	/**
	 * Calls [action] with every `R$<type>` class in [entry], a jar or a class directory.
	 *
	 * @return false, having called nothing, when [entry] holds no `<packagePath>/R.class`.
	 */
	private fun forEachNestedRClass(
		entry: File,
		packagePath: String,
		action: (classPackage: String, type: String, bytes: ByteArray) -> Unit,
	): Boolean {
		fun visit(
			path: String,
			bytes: () -> ByteArray,
		) {
			val match = NESTED_R_CLASS.matchEntire(path) ?: return
			action(match.groupValues[1], match.groupValues[2], bytes())
		}
		if (entry.isDirectory) {
			if (!File(entry, "$packagePath/R.class").isFile) return false
			entry.walk().filter { it.isFile }.forEach { file -> visit(file.relativeTo(entry).invariantSeparatorsPath, file::readBytes) }
			return true
		}
		if (!entry.isFile) return false
		ZipFile(entry).use { jar ->
			if (jar.getEntry("$packagePath/R.class") == null) return false
			jar.entries().asSequence().forEach { visit(it.name) { jar.getInputStream(it).use { input -> input.readBytes() } } }
		}
		return true
	}

	private fun forEachField(
		classBytes: ByteArray,
		action: (name: String, isFinal: Boolean) -> Unit,
	) {
		ClassReader(classBytes).accept(
			object : ClassVisitor(Opcodes.ASM9) {
				override fun visitField(
					access: Int,
					name: String,
					descriptor: String,
					signature: String?,
					value: Any?,
				): FieldVisitor? {
					action(name, access and Opcodes.ACC_FINAL != 0)
					return null
				}
			},
			ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
		)
	}

	private fun classBytes(
		name: String,
		body: (ClassWriter) -> Unit,
	): ByteArray {
		val writer = ClassWriter(0)
		writer.visit(
			Opcodes.V1_8,
			Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
			name,
			null,
			"java/lang/Object",
			null,
		)
		body(writer)
		writer.visitEnd()
		return writer.toByteArray()
	}
}
