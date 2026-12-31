package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.lsp.java.debug.utils.classNamesFromSource
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Class names for a source file that the project or the index does not know yet (ADFA-7720). */
class SourceClassNamesTest {
	@get:Rule
	val folder = TemporaryFolder()

	@Test
	fun `a file's class has the file's package and name`() {
		assertThat(names("MyApp.java", "/* package not.this; */\npackage com.example.app;\n\nclass MyApp {}"))
			.containsExactly("com.example.app.MyApp")
		assertThat(names("MyApp.kt", "@file:Suppress(\"unused\")\n\npackage com.example.app\n\nclass MyApp"))
			.containsExactly("com.example.app.MyAppKt", "com.example.app.MyApp")
	}

	@Test
	fun `a file without a package, and one that is gone`() {
		assertThat(names("Main.java", "class Main {}")).containsExactly("Main")
		assertThat(classNamesFromSource(File(folder.root, "Gone.java").toPath())).isEmpty()
	}

	private fun names(
		name: String,
		text: String,
	) = classNamesFromSource(File(folder.root, name).apply { writeText(text) }.toPath())
}
