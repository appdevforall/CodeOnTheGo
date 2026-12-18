package org.appdevforall.codeonthego.lsp.kotlin

import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.indexing.jvm.JvmClassInfo
import org.appdevforall.codeonthego.indexing.jvm.JvmSourceLanguage
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbol
import org.appdevforall.codeonthego.indexing.jvm.JvmSymbolKind
import org.appdevforall.codeonthego.lsp.kotlin.actions.ImportCandidates
import org.appdevforall.codeonthego.lsp.kotlin.actions.computeImportCandidates
import org.appdevforall.codeonthego.lsp.kotlin.actions.computeNullSafetyVariants
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.projects.FileManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/**
 * [KotlinPayloadImpl] hands the environment a diagnostic carried (`KotlinDiagnosticExtra.env`, an
 * `Any`) to the compute functions, so the two must give what the functions give called directly.
 */
internal class KotlinPayloadImplTest : KtLspTest() {
	override val enableParserEventSystem = true

	private val openedPaths = mutableListOf<Path>()

	@After
	fun closeDocs() {
		openedPaths.forEach { FileManager.onDocumentClose(DocumentCloseEvent(it)) }
		openedPaths.clear()
	}

	private fun openDocument(
		relativePath: String,
		content: String,
	): Path {
		createSourceFile(relativePath, content)
		val path = env.sourceRoots.first().resolve(relativePath)
		FileManager.onDocumentOpen(DocumentOpenEvent(path, content, 1))
		openedPaths.add(path)
		return path
	}

	@Test
	fun `the payload gives the import candidates that computeImportCandidates gives`() {
		runBlocking {
			env.ktSymbolIndex.sourceIndex.insert(
				JvmSymbol(
					key = "lib/Foo#CLASS",
					sourceId = "test",
					name = "lib/Foo",
					shortName = "Foo",
					packageName = "lib",
					kind = JvmSymbolKind.CLASS,
					language = JvmSourceLanguage.KOTLIN,
					data = JvmClassInfo(),
				),
			)
		}
		val path = openDocument("Import.kt", "package p\nfun f(x: Foo) {}")

		val direct = computeImportCandidates(env, path, "Foo")
		val viaPayload = KotlinPayloadImpl.importCandidates(env, path, "Foo")

		assertFalse((direct as ImportCandidates.Found).edits.isEmpty())
		assertEquals(direct, viaPayload)
	}

	@Test
	fun `the payload gives the null-safety variants that computeNullSafetyVariants gives`() {
		val content =
			"""
			package p
			class Box { val prop: Int = 0 }
			fun f(b: Box?) { val x = b.prop }
			""".trimIndent()
		val path = openDocument("NullSafety.kt", content)
		val start = content.indexOf("b.prop")
		val end = start + "b.prop".length

		val direct = computeNullSafetyVariants(env, path, start, end)
		val viaPayload = KotlinPayloadImpl.nullSafetyVariants(env, path, start, end)

		assertTrue(direct.isNotEmpty())
		assertEquals(direct, viaPayload)
	}
}
