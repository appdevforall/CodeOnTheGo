package org.appdevforall.codeonthego.lsp.kotlin.compiler.index

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.eventbus.events.editor.ChangeType
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.lsp.kotlin.compiler.modules.AnalysisPriority
import org.appdevforall.codeonthego.lsp.kotlin.compiler.read
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.FileManager
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.psi.KtProperty
import org.junit.After
import org.junit.Test
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Requirement: an edit that adds or removes many statements in one function body at once is applied
 * like any other. IntelliJ's DiffTree replaces a block, detaching the old one, when its direct child
 * count changes by more than 20; a statement and its line break are two children, so 11 statements exceed it.
 */
internal class LargeBlockEditTest : KtLspTest() {
	override val enableParserEventSystem = true

	private val openedPaths = mutableListOf<Path>()

	@After
	fun tearDown() {
		openedPaths.forEach { FileManager.onDocumentClose(DocumentCloseEvent(it)) }
	}

	private fun source(
		x: String,
		statements: Int,
	) = "package p\n\nfun f(a: Int): Int {\n    val x = $x\n" +
		(1..statements).joinToString("") { "    println($it)\n" } + "    return a\n}\n"

	private fun open(
		name: String,
		content: String,
	): Path {
		createSourceFile(name, content)
		val path = env.sourceRoots.first().resolve(name)
		FileManager.onDocumentOpen(DocumentOpenEvent(path, content, 1))
		openedPaths.add(path)
		runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) }
		return path
	}

	private fun change(
		path: Path,
		content: String,
	) = FileManager.onDocumentContentChange(
		DocumentChangeEvent(path, content, content, 2, ChangeType.NEW_TEXT, 0, Range.NONE),
	)

	private fun typeOfX(path: Path): String? =
		env.ktSymbolIndex.withLiveKtFile(path) { live ->
			live.analyzing(AnalysisPriority.DIAGNOSTICS, noopCancelChecker()) { ktFile ->
				val property = PsiTreeUtil.findChildrenOfType(ktFile, KtProperty::class.java).single { it.name == "x" }
				(property.returnType as? KaClassType)?.classId?.asString()
			}
		}

	private fun editAndCheck(
		name: String,
		before: Int,
		after: Int,
	) {
		val path = open(name, source("1", before))
		assertThat(typeOfX(path)).isEqualTo("kotlin/Int")

		change(path, source("\"s\"", after))
		runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) }

		assertThat(typeOfX(path)).isEqualTo("kotlin/String")
	}

	@Test
	fun `adding many statements to a body at once is seen by analysis`() = editAndCheck("Add.kt", 0, 15)

	@Test
	fun `removing many statements from a body at once is seen by analysis`() = editAndCheck("Remove.kt", 15, 0)

	@Test
	fun `adding the most statements the tree diff applies in place is seen by analysis`() = editAndCheck("AddTen.kt", 0, 10)

	@Test
	fun `adding the fewest statements that make the tree diff replace the block is seen by analysis`() = editAndCheck("AddEleven.kt", 0, 11)

	@OptIn(UnpinnedKtFileAccess::class)
	@Test
	fun `adding many statements while the file is being analysed is applied when the analysis ends`() {
		val path = open("Pinned.kt", source("1", 0))
		assertThat(typeOfX(path)).isEqualTo("kotlin/Int")
		val edited = source("\"s\"", 15)

		env.ktSymbolIndex.withLiveKtFile(path) {
			change(path, edited)
			runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) }
		}

		// Peeked, because acquiring a pin would relaunch a failed refresh and hide the failure. Peeking at
		// a failed refresh throws.
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		var text: String? = null
		while (text != edited && System.nanoTime() < deadline) {
			Thread.sleep(20)
			text = env.project.read { env.ktSymbolIndex.peekLiveKtFile(path)?.text }
		}
		assertThat(text).isEqualTo(edited)
		assertThat(typeOfX(path)).isEqualTo("kotlin/String")
	}
}
