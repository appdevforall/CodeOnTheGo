package org.appdevforall.cotg.quickbuild.daemon.res

import com.google.common.truth.Truth.assertThat
import org.appdevforall.cotg.quickbuild.daemon.TestSdk
import org.appdevforall.cotg.quickbuild.daemon.compile.IncrementalCompiler
import org.appdevforall.cotg.quickbuild.daemon.compile.JavaCompileStep
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * ADFA-5426. The running app reads R from its installed APK, which never learns a resource added
 * mid-session, so code compiled by Quick Build must carry a new id as a constant. These tests pin
 * that the generated R classes resolve from both compilers and that their ids are compile-time
 * constants.
 */
class RClassGeneratorTest {
	@TempDir
	lateinit var tempDir: File

	private fun symbols(vararg lines: String): File = File(tempDir, "R.txt").apply { writeText(lines.joinToString("\n")) }

	private val baseSymbols =
		arrayOf(
			"int string app_name 0x7f0e0001",
			"int string fresh 0x7f0e0002",
			"int[] styleable Box { 0x7f040001, 0x7f040002 }",
			"int styleable Box_size 0",
		)

	@Test
	fun `a new id is a compile-time constant to javac`() {
		val rDir = File(tempDir, "r")
		RClassGenerator.generate(symbols(*baseSymbols), "demo.app", rDir)
		val source =
			File(tempDir, "Use.java").apply {
				writeText(
					"package demo.app;\n\nclass Use {\n" +
						"\tint pick(int id) {\n\t\tswitch (id) {\n" +
						"\t\t\tcase R.string.fresh: return 1;\n\t\t\tdefault: return 0;\n\t\t}\n\t}\n\n" +
						"\tint[] box() { return R.styleable.Box; }\n}\n",
				)
			}

		val result = JavaCompileStep.compile(listOf(source), listOf(rDir), File(tempDir, "out").apply { mkdirs() })

		assertThat(result.diagnostics).isEmpty()
		assertThat(result.success).isTrue()
	}

	@Test
	fun `a new id is a const val initializer to kotlinc`() {
		val rDir = File(tempDir, "r")
		RClassGenerator.generate(symbols(*baseSymbols), "demo.app", rDir)
		val source =
			File(tempDir, "src/Use.kt").apply {
				parentFile.mkdirs()
				writeText("package demo.app\n\nconst val FRESH = R.string.fresh\n\nfun box(): IntArray = R.styleable.Box\n")
			}

		IncrementalCompiler(listOf(TestSdk.kotlinStdlib(), rDir), File(tempDir, "work").toPath()).use { compiler ->
			val result = compiler.compile(listOf(source), changedFiles = listOf(source))

			assertThat(result).isInstanceOf(IncrementalCompiler.Result.Success::class.java)
		}
	}

	@Test
	fun `a compiler opened before the resource existed resolves it once R is regenerated`() {
		val rDir = File(tempDir, "r").apply { mkdirs() }
		val source = File(tempDir, "src/Use.kt").apply { parentFile.mkdirs() }
		IncrementalCompiler(listOf(TestSdk.kotlinStdlib(), rDir), File(tempDir, "work").toPath()).use { compiler ->
			RClassGenerator.generate(symbols("int string app_name 0x7f0e0001"), "demo.app", rDir)
			source.writeText("package demo.app\n\nconst val NAME = R.string.app_name\n")
			assertThat(compiler.compile(listOf(source), changedFiles = listOf(source)))
				.isInstanceOf(IncrementalCompiler.Result.Success::class.java)

			RClassGenerator.generate(symbols(*baseSymbols), "demo.app", rDir)
			source.writeText("package demo.app\n\nconst val NAME = R.string.app_name\nconst val FRESH = R.string.fresh\n")
			val result = compiler.compile(listOf(source), changedFiles = listOf(source))

			assertThat(result).isInstanceOf(IncrementalCompiler.Result.Success::class.java)
		}
	}

	@Test
	fun `regenerating drops the classes of a resource type that no longer exists`() {
		val rDir = File(tempDir, "r")
		RClassGenerator.generate(symbols("int drawable icon 0x7f080001", "int string app_name 0x7f0e0001"), "demo.app", rDir)
		assertThat(File(rDir, "demo/app/R\$drawable.class").isFile).isTrue()

		RClassGenerator.generate(symbols("int string app_name 0x7f0e0001"), "demo.app", rDir)

		assertThat(File(rDir, "demo/app/R\$drawable.class").exists()).isFalse()
		assertThat(File(rDir, "demo/app/R\$string.class").isFile).isTrue()
	}

	@Test
	fun `a malformed symbol line fails naming the line`() {
		val error =
			assertThrows<IllegalArgumentException> {
				RClassGenerator.generate(symbols("int string app_name"), "demo.app", File(tempDir, "r"))
			}

		assertThat(error.message).contains("int string app_name")
	}
}
