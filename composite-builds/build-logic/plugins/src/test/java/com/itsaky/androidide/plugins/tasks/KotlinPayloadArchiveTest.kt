package com.itsaky.androidide.plugins.tasks

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class KotlinPayloadArchiveTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private fun jar(
		name: String,
		vararg entries: Pair<String, String>,
	): File =
		tmp.root.resolve(name).also { file ->
			ZipOutputStream(file.outputStream()).use { zip ->
				entries.forEach { (path, text) ->
					zip.putNextEntry(ZipEntry(path))
					zip.write(text.toByteArray())
					zip.closeEntry()
				}
			}
		}

	private fun dexDir(vararg names: String): File = tmp.newFolder().also { dir -> names.forEach { File(dir, it).writeText("dex $it") } }

	// Lazy: the folder exists only once the rule runs.
	private val compiler by lazy {
		jar(
			"compiler.jar",
			"org/jetbrains/kotlin/A.class" to "a",
			"META-INF/extensions/compiler.xml" to "<x/>",
			"META-INF/MANIFEST.MF" to "Manifest-Version: 1.0",
			"META-INF/SIGNER.SF" to "sig",
			"META-INF/versions/9/module-info.class" to "m",
			"META-INF/versions/9/res.txt" to "r",
		)
	}

	private fun write(
		dex: File,
		vararg jars: File,
	): File = tmp.root.resolve("out-${System.nanoTime()}.jar").also { KotlinPayloadArchive.writeArchive(dex, jars.toList(), it) }

	@Test
	fun `the archive stores the dex uncompressed and keeps the resources`() {
		val out = write(dexDir("classes.dex", "classes2.dex", "classes10.dex", "other.txt"), compiler)

		ZipFile(out).use { zip ->
			val names =
				zip
					.entries()
					.asSequence()
					.map { it.name }
					.toList()
			assertThat(names)
				.containsExactly("classes.dex", "classes2.dex", "classes10.dex", "META-INF/extensions/compiler.xml")
				.inOrder()
			names.filter { it.endsWith(".dex") }.forEach { assertThat(zip.getEntry(it).method).isEqualTo(ZipEntry.STORED) }
			names.forEach { assertThat(zip.getEntry(it).timeLocal).isEqualTo(LocalDateTime.of(1980, 2, 1, 0, 0)) }
			assertThat(zip.getInputStream(zip.getEntry("classes2.dex")).readBytes().decodeToString()).isEqualTo("dex classes2.dex")
		}
	}

	@Test
	fun `equal inputs give equal bytes, whatever the file times`() {
		val first = write(dexDir("classes.dex"), compiler)
		val dex = dexDir("classes.dex")
		dex.listFiles()!!.forEach { it.setLastModified(1_000_000_000_000) }
		compiler.setLastModified(1_000_000_000_000)
		val second = write(dex, compiler)

		assertThat(second.readBytes()).isEqualTo(first.readBytes())
	}

	@Test
	fun `an identical resource in two jars is kept once, a different one fails`() {
		val same = jar("same.jar", "META-INF/extensions/compiler.xml" to "<x/>", "other.txt" to "o")
		ZipFile(write(dexDir("classes.dex"), compiler, same)).use { zip ->
			assertThat(
				zip
					.entries()
					.asSequence()
					.map { it.name }
					.toList(),
			).containsExactly("classes.dex", "META-INF/extensions/compiler.xml", "other.txt")
		}

		val different = jar("different.jar", "META-INF/extensions/compiler.xml" to "<y/>")
		val error = assertThrows(IllegalStateException::class.java) { write(dexDir("classes.dex"), compiler, different) }
		assertThat(error).hasMessageThat().contains("META-INF/extensions/compiler.xml differs between compiler.jar and different.jar")
	}

	@Test
	fun `a resource directory counts like a jar`() {
		val dir = tmp.newFolder("java-res")
		File(dir, "META-INF/kt-lsp").mkdirs()
		File(dir, "META-INF/kt-lsp/kt-lsp.xml").writeText("<kt/>")
		File(dir, "org/x").mkdirs()
		File(dir, "org/x/A.class").writeText("a")

		ZipFile(write(dexDir("classes.dex"), compiler, dir)).use { zip ->
			assertThat(
				zip
					.entries()
					.asSequence()
					.map { it.name }
					.toList(),
			).containsExactly("classes.dex", "META-INF/extensions/compiler.xml", "META-INF/kt-lsp/kt-lsp.xml").inOrder()
			assertThat(zip.getInputStream(zip.getEntry("META-INF/kt-lsp/kt-lsp.xml")).readBytes().decodeToString()).isEqualTo("<kt/>")
		}
	}

	@Test
	fun `no dex fails`() {
		assertThrows(IllegalArgumentException::class.java) { write(dexDir("other.txt"), compiler) }
	}

	private val desugar = "{\"identifier\":\"2.1.5\"}".toByteArray()
	private val args = listOf("--release", "--min-api", "28")

	private fun key(
		program: List<File> = listOf(compiler),
		version: String = "D8 8.10.9-dev",
		json: ByteArray = desugar,
		library: File = compiler,
		d8Args: List<String> = args,
	) = KotlinPayloadArchive.key(program, program, version, json, library, d8Args)

	@Test
	fun `the key is 16 hex characters and changes with every input`() {
		val base = key()
		assertThat(base).matches("[0-9a-f]{16}")

		val changed = jar("changed.jar", "org/jetbrains/kotlin/A.class" to "b")
		assertThat(key(program = listOf(changed))).isNotEqualTo(base)
		assertThat(key(version = "D8 8.11.1")).isNotEqualTo(base)
		assertThat(key(json = "{}".toByteArray())).isNotEqualTo(base)
		assertThat(key(library = changed)).isNotEqualTo(base)
		assertThat(key(d8Args = args + "--debug")).isNotEqualTo(base)
	}

	@Test
	fun `a file key is the first 16 hex characters of the file's SHA-256`() {
		val file = tmp.root.resolve("volatile.jar").apply { writeText("abc") }
		// SHA-256("abc") starts ba7816bf8f01cfea.
		assertThat(KotlinPayloadArchive.fileKey(file)).isEqualTo("ba7816bf8f01cfea")
	}

	@Test
	fun `the key ignores file times and names`() {
		val base = key()
		compiler.setLastModified(1_000_000_000_000)
		assertThat(key()).isEqualTo(base)

		val renamed = compiler.copyTo(tmp.root.resolve("renamed.jar"))
		assertThat(key(program = listOf(renamed))).isEqualTo(base)
	}

	@Test
	fun `the key ignores compression and entry order, not content or entry names`() {
		val entries = arrayOf("b.txt" to "bbbb".repeat(100), "a.txt" to "aaaa".repeat(100))

		fun zipped(
			name: String,
			level: Int,
			vararg content: Pair<String, String>,
		) = tmp.root.resolve(name).also { file ->
			ZipOutputStream(file.outputStream()).use { zip ->
				zip.setLevel(level)
				content.forEach { (path, text) ->
					zip.putNextEntry(ZipEntry(path))
					zip.write(text.toByteArray())
					zip.closeEntry()
				}
			}
		}
		val fast = zipped("fast.jar", 1, *entries)
		val best = zipped("best.jar", 9, *entries.reversedArray())
		assertThat(fast.readBytes()).isNotEqualTo(best.readBytes())
		assertThat(key(program = listOf(best))).isEqualTo(key(program = listOf(fast)))

		val moved = zipped("moved.jar", 1, "c.txt" to entries[0].second, entries[1])
		assertThat(key(program = listOf(moved))).isNotEqualTo(key(program = listOf(fast)))
	}

	private val stable by lazy {
		jar(
			"stable.jar",
			"org/jetbrains/kotlin/A.class" to "a",
			"module-info.class" to "m",
			"META-INF/extensions/compiler.xml" to "x",
			"META-INF/analysis-api/analysis-api-fir.xml" to "x",
			"META-INF/services/org.jetbrains.kotlin.builtins.BuiltInsLoader" to "x",
		)
	}

	private val volatile by lazy {
		jar(
			"volatile.jar",
			"org/appdevforall/codeonthego/lsp/kotlin/KotlinPayloadImpl.class" to "i",
			"module-info.class" to "m",
			"META-INF/kt-lsp/kt-lsp.xml" to "x",
		)
	}

	@Test
	fun `consistent inputs have no problems`() {
		val app = jar("app.jar", "kotlin/Unit.class" to "u", "module-info.class" to "m")
		assertThat(KotlinPayloadArchive.problems(listOf(stable), listOf(volatile), listOf(app))).isEmpty()
	}

	@Test
	fun `a class in two places is a problem`() {
		val app = jar("app.jar", "org/jetbrains/kotlin/A.class" to "a")
		val volatileToo = jar("volatile2.jar", "org/jetbrains/kotlin/A.class" to "a")

		val problems = KotlinPayloadArchive.problems(listOf(stable), listOf(volatile, volatileToo), listOf(app))

		assertThat(problems).hasSize(3)
		assertThat(problems[0]).startsWith("1 classes in both payload parts")
		assertThat(problems[1]).startsWith("1 classes in the stable part and the app")
		assertThat(problems[2]).startsWith("1 classes in the volatile part and the app")
		problems.forEach { assertThat(it).contains("  org/jetbrains/kotlin/A.class") }
	}

	@Test
	fun `a class directory counts like a jar`() {
		val dir = tmp.newFolder("classes")
		File(dir, "org/jetbrains/kotlin").mkdirs()
		File(dir, "org/jetbrains/kotlin/A.class").writeText("a")

		val problems = KotlinPayloadArchive.problems(listOf(stable), listOf(volatile), listOf(dir))

		assertThat(problems).hasSize(1)
		assertThat(problems[0]).startsWith("1 classes in the stable part and the app")
	}

	@Test
	fun `a module the linked graph resolves newer than the app is a downgrade`() {
		val linked = mapOf("g:lib" to "2.0", "g:same" to "1.0", "g:payload-only" to "3.0")
		val app = mapOf("g:lib" to "1.0", "g:same" to "1.0", "g:app-only" to "4.0")

		assertThat(KotlinPayloadArchive.downgrades(linked, app))
			.containsExactly("g:lib: a build that links :lsp:kotlin resolves 2.0, the payload gets the app's 1.0")
	}

	@Test
	fun `at most limit classes are listed`() {
		val many = (1..5).map { "p/C$it.class" to "c" }.toTypedArray()
		val problems =
			KotlinPayloadArchive.problems(
				listOf(stable, jar("s.jar", *many)),
				listOf(volatile),
				listOf(jar("a.jar", *many)),
				limit = 2,
			)

		assertThat(problems.single()).isEqualTo("5 classes in the stable part and the app, e.g.:\n  p/C1.class\n  p/C2.class")
	}

	@Test
	fun `a missing required file is a problem`() {
		val bareStable = jar("bare-stable.jar", "org/jetbrains/kotlin/A.class" to "a")
		val bareVolatile = jar("bare-volatile.jar", "x/Y.class" to "y")

		val problems = KotlinPayloadArchive.problems(listOf(bareStable), listOf(bareVolatile), emptyList())

		assertThat(problems)
			.containsExactly(
				"the stable inputs lack META-INF/extensions/compiler.xml",
				"the stable inputs lack META-INF/analysis-api/analysis-api-fir.xml",
				"the stable inputs lack META-INF/services/org.jetbrains.kotlin.builtins.BuiltInsLoader",
				"the volatile inputs lack META-INF/kt-lsp/kt-lsp.xml",
				"the volatile inputs lack org/appdevforall/codeonthego/lsp/kotlin/KotlinPayloadImpl.class",
			).inOrder()
	}
}
