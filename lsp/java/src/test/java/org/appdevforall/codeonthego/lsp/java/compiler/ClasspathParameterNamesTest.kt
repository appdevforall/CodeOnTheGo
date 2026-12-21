package org.appdevforall.codeonthego.lsp.java.compiler

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import jdkx.lang.model.element.ExecutableElement
import openjdk.source.util.JavacTask
import openjdk.tools.javac.api.JavacTool
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.tools.ToolProvider

class ClasspathParameterNamesTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val tool = JavacTool.create()

	@Test
	fun classpathMethodKeepsTheParameterNamesItWasDeclaredWith() {
		val classes = tmp.newFolder("classes")
		compileWithDebugInfo(
			tmp.newFile("Base.java").apply {
				writeText("public class Base { protected void onCreate(String savedInstanceState, long timeoutMillis, int flags) {} }")
			},
			classes,
		)
		val sub = tmp.newFile("Sub.java").apply { writeText("public class Sub extends Base {}") }

		tool.getStandardFileManager(null, null, null).use { fileManager ->
			val task =
				tool.getTask(
					null,
					fileManager,
					null,
					CompileBatch.ANALYSIS_FLAGS.toList() + listOf("-classpath", classes.path),
					null,
					fileManager.getJavaFileObjects(sub),
				) as JavacTask
			task.analyze()

			val onCreate =
				task.elements
					.getTypeElement("Base")
					.enclosedElements
					.filterIsInstance<ExecutableElement>()
					.single { it.simpleName.contentEquals("onCreate") }
			assertThat(onCreate.parameters.map { it.simpleName.toString() })
				.containsExactly("savedInstanceState", "timeoutMillis", "flags")
				.inOrder()
		}
	}

	private fun compileWithDebugInfo(
		source: File,
		outputDir: File,
	) {
		val hostJavac = ToolProvider.getSystemJavaCompiler()
		val errors = mutableListOf<String>()
		hostJavac.getStandardFileManager(null, null, null).use { fileManager ->
			val compiled =
				hostJavac
					.getTask(
						null,
						fileManager,
						{ errors += it.getMessage(null) },
						listOf("-g", "--release", "11", "-d", outputDir.path),
						null,
						fileManager.getJavaFileObjects(source),
					).call()
			assertWithMessage(errors.joinToString("\n")).that(compiled).isTrue()
		}
	}
}
