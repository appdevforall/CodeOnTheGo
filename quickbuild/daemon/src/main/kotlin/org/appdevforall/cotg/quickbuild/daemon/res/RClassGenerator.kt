package org.appdevforall.cotg.quickbuild.daemon.res

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * Writes the app's R classes from aapt2's text symbol table (`--output-text-symbols`), for the
 * hot compile to resolve a resource the session added (ADFA-5426).
 *
 * The classes are compile-only and never ship. The running app loads R from its installed APK,
 * parent-first, so a resource added mid-session has no field there to read; every `int` id is
 * therefore a `static final` constant here, which kotlinc and javac inline into the code they
 * compile. A styleable array cannot be inlined, so it is declared without a value and a read of
 * it still resolves against the APK's R at runtime.
 */
object RClassGenerator {
	/**
	 * Replaces the contents of [outDir] with `<namespace>/R.class` and one nested class per
	 * resource type in [textSymbols].
	 *
	 * @param textSymbols aapt2's `R.txt`: one `int <type> <name> <value>` or
	 *   `int[] styleable <name> { ... }` line per symbol.
	 * @param namespace the app module's namespace, which names R's package.
	 * @param outDir a directory this object owns; deleted and rewritten on every call.
	 * @throws IllegalArgumentException when a line of [textSymbols] does not parse, naming it;
	 *   the symbol table is read whole before [outDir] is touched.
	 */
	fun generate(
		textSymbols: File,
		namespace: String,
		outDir: File,
	) {
		val types = parse(textSymbols.readLines())
		val outer = namespace.replace('.', '/') + "/R"
		outDir.deleteRecursively()
		val packageDir = File(outDir, namespace.replace('.', '/')).apply { mkdirs() }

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
						val access = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or (if (isArray) 0 else Opcodes.ACC_FINAL)
						writer.visitField(access, symbol.name, if (isArray) "[I" else "I", null, symbol.value).visitEnd()
					}
				},
			)
		}
	}

	private const val NESTED_ACCESS = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL

	/**
	 * One symbol of the table.
	 *
	 * @property value the id or styleable index; null for a styleable array.
	 */
	private data class Symbol(
		val name: String,
		val value: Int?,
	)

	private fun parse(lines: List<String>): Map<String, List<Symbol>> {
		val types = LinkedHashMap<String, MutableList<Symbol>>()
		lines.filter { it.isNotBlank() }.forEach { line ->
			val fields = line.trim().split(Regex("\\s+"), limit = 4)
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
