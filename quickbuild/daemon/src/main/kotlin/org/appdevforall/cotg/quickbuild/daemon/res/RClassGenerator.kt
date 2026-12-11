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
 * Writes the app's R classes from aapt2's text symbol table (`--output-text-symbols`), for the
 * hot compile to resolve a resource the session added (ADFA-5426).
 *
 * The classes are compile-only and never ship. The running app loads R from its installed APK,
 * parent-first, so a resource added mid-session has no field there to read; its `int` id is
 * therefore a `static final` constant here, which kotlinc and javac inline into the code they
 * compile. A symbol the build's R already declares keeps that R's modifiers, so the hot compile
 * rejects what the Gradle build rejects (a `const val` or `case` on a non-final id) and still
 * reads the APK's field at runtime. A styleable array cannot be inlined, so it is declared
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
	 * @param buildSymbols the build's R for [namespace], as [readBuildSymbols] returns it.
	 * @param outDir a directory this object owns; replaced on every call.
	 * @throws IllegalArgumentException when a line of [textSymbols] does not parse, naming it;
	 *   the symbol table is read whole before [outDir] is touched.
	 * @throws IOException when the classes cannot be written or swapped in.
	 */
	fun generate(
		textSymbols: File,
		namespace: String,
		buildSymbols: Map<String, Boolean>,
		outDir: File,
	) {
		val types = parse(textSymbols.readLines())
		val staging = stagingDir(outDir)
		val retired = retiredDir(outDir)
		clear(staging)
		write(types, namespace, buildSymbols, staging)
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
	 * @throws IOException when a fully written staging dir cannot be moved into place.
	 */
	fun recover(outDir: File) {
		val staging = stagingDir(outDir)
		// generate moves the live R aside only once staging is fully written.
		if (!outDir.exists() && staging.isDirectory) {
			Files.move(staging.toPath(), outDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
		}
		staging.deleteRecursively()
		retiredDir(outDir).deleteRecursively()
	}

	/**
	 * Reads the build's R for [namespace] from the first [classpath] entry holding
	 * `<namespace>/R.class`, the R the compiler resolves behind the generated one.
	 *
	 * @param classpath the session's compile classpath, jars and class directories.
	 * @param namespace the app module's namespace.
	 * @return `type/name` of every field of that R's nested classes, mapped to whether the build
	 *   declared it final; empty when no entry holds that R.
	 * @throws IOException when a jar on [classpath] cannot be read.
	 */
	fun readBuildSymbols(
		classpath: List<File>,
		namespace: String,
	): Map<String, Boolean> {
		val packagePath = namespace.replace('.', '/')
		for (entry in classpath) {
			if (entry.isDirectory) {
				val packageDir = File(entry, packagePath)
				if (!File(packageDir, "R.class").isFile) continue
				val nested = packageDir.listFiles { file -> file.name.startsWith(NESTED_PREFIX) && file.name.endsWith(".class") }.orEmpty()
				return fieldsOf(nested.associate { it.name.removeSurrounding(NESTED_PREFIX, ".class") to it.readBytes() })
			}
			if (entry.isFile) {
				ZipFile(entry).use { jar ->
					if (jar.getEntry("$packagePath/R.class") != null) {
						val prefix = "$packagePath/$NESTED_PREFIX"
						val nested = jar.entries().asSequence().filter { it.name.startsWith(prefix) && it.name.endsWith(".class") }
						return fieldsOf(
							nested.associate {
								it.name.removeSurrounding(prefix, ".class") to
									jar.getInputStream(it).use { input -> input.readBytes() }
							},
						)
					}
				}
			}
		}
		return emptyMap()
	}

	/** Where [generate] writes before swapping in; [recover] reads it after a kill. */
	internal fun stagingDir(outDir: File): File = File(outDir.parentFile, "${outDir.name}.staging")

	private fun retiredDir(outDir: File): File = File(outDir.parentFile, "${outDir.name}.retired")

	private fun clear(dir: File) {
		if (!dir.deleteRecursively()) throw IOException("could not delete ${dir.absolutePath}")
	}

	private const val NESTED_PREFIX = "R$"
	private const val NESTED_ACCESS = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL
	private val WHITESPACE = Regex("\\s+")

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
		buildSymbols: Map<String, Boolean>,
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
						val isFinal = !isArray && (buildSymbols["$type/${symbol.name}"] ?: true)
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

	private fun fieldsOf(nestedClasses: Map<String, ByteArray>): Map<String, Boolean> {
		val fields = HashMap<String, Boolean>()
		nestedClasses.forEach { (type, bytes) ->
			ClassReader(bytes).accept(
				object : ClassVisitor(Opcodes.ASM9) {
					override fun visitField(
						access: Int,
						name: String,
						descriptor: String,
						signature: String?,
						value: Any?,
					): FieldVisitor? {
						fields["$type/$name"] = access and Opcodes.ACC_FINAL != 0
						return null
					}
				},
				ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
			)
		}
		return fields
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
