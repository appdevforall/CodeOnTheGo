package org.appdevforall.codeonthego.lsp.kotlin

import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.lsp.kotlin.compiler.CompilationEnvironment
import org.appdevforall.codeonthego.projects.FileManager
import org.junit.After
import org.junit.Test
import java.nio.file.Paths

class CloseFileTest {
	private val path = Paths.get("/project/Main.kt")
	private val env = mockk<CompilationEnvironment>(relaxed = true)

	@After
	fun tearDown() = FileManager.onDocumentClose(DocumentCloseEvent(path))

	@Test
	fun `a closed file is not analyzed again`() {
		env.closeFile(path)

		verify(exactly = 1) { env.onFileClosed(path) }
		verify(exactly = 0) { env.onFileOpen(any()) }
	}

	@Test
	fun `a file reopened before its close is handled is analyzed again`() {
		FileManager.onDocumentOpen(DocumentOpenEvent(path, "fun main() = Unit", 0))

		env.closeFile(path)

		verifyOrder {
			env.onFileClosed(path)
			env.onFileOpen(path)
		}
	}
}
