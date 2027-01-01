package org.appdevforall.codeonthego.lsp

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.eventbus.events.editor.ChangeType
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointDefinition
import org.appdevforall.codeonthego.lsp.debug.model.PositionalBreakpoint
import org.appdevforall.codeonthego.lsp.debug.model.Source
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.repositories.BreakpointRepository
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The debugger replaces all its breakpoints with each list it gets, so a list without the breakpoints
 * of the other files switches those off.
 */
@RunWith(JUnit4::class)
class BreakpointHandlerTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val sent = LinkedBlockingQueue<List<BreakpointDefinition>>()
	private val handler = BreakpointHandler()
	private lateinit var first: File
	private lateinit var second: File
	private lateinit var changed: File

	@Before
	fun setUp() {
		val root = tmp.root.canonicalFile
		first = root.resolve("First.kt").apply { writeText("") }
		second = root.resolve("Second.java").apply { writeText("") }
		changed = root.resolve("Changed.kt").apply { writeText("") }

		val projectManager = mockk<IProjectManager> { every { projectDir } returns root }
		mockkObject(IProjectManager.Companion)
		every { IProjectManager.getInstance() } returns projectManager
		mockkObject(BreakpointRepository)
		coEvery { BreakpointRepository.saveBreakpoints(any(), any()) } returns Unit
	}

	@After
	fun tearDown() = unmockkAll()

	@Test
	fun `adding a breakpoint sends those of the other files too`() {
		begin(first at 3, second at 7)

		toggle(changed, 5)

		assertThat(nextSent()).containsExactly("First.kt:3", "Second.java:7", "Changed.kt:5")
	}

	@Test
	fun `removing the only breakpoint of a file sends those of the other files`() {
		begin(first at 3, second at 7, changed at 5)

		toggle(changed, 5)

		assertThat(nextSent()).containsExactly("First.kt:3", "Second.java:7")
	}

	@Test
	fun `a new line above a breakpoint sends the moved one and those of the other files`() {
		begin(first at 3, second at 7, changed at 5)

		change(changed, ChangeType.INSERT, startLine = 2, endLine = 3)

		assertThat(nextSent()).containsExactly("First.kt:3", "Second.java:7", "Changed.kt:6")
	}

	@Test
	fun `new text in a file drops its breakpoints and keeps those of the other files`() {
		begin(first at 3, second at 7, changed at 5)

		change(changed, ChangeType.NEW_TEXT, startLine = 0, endLine = 20)

		assertThat(nextSent()).containsExactly("First.kt:3", "Second.java:7")
	}

	@Test
	fun `an edit in a file without breakpoints sends nothing`() {
		begin(first at 3)

		change(changed, ChangeType.INSERT, startLine = 2, endLine = 3)
		toggle(second, 7)

		assertThat(nextSent()).containsExactly("First.kt:3", "Second.java:7")
		assertThat(sent).isEmpty()
	}

	private infix fun File.at(line: Int) = PositionalBreakpoint(source = Source(path = path, name = name), line = line)

	/** Starts the handler with [stored] and takes the first list, which brings exactly these. */
	private fun begin(vararg stored: PositionalBreakpoint) {
		coEvery { BreakpointRepository.getStoredBreakpoints(any()) } returns stored.toList()
		handler.begin { sent.put(it) }
		assertThat(nextSent()).hasSize(stored.size)
	}

	private fun toggle(
		file: File,
		line: Int,
	) = runBlocking { handler.toggle(file, line) }

	private fun change(
		file: File,
		type: ChangeType,
		startLine: Int,
		endLine: Int,
	) = runBlocking {
		handler.change(
			DocumentChangeEvent(
				changedFile = file.toPath(),
				changedText = "",
				version = 1,
				changeType = type,
				changeDelta = 0,
				changeRange = Range(Position(startLine, 0), Position(endLine, 0)),
			),
		)
	}

	private fun nextSent(): List<String> {
		val breakpoints = sent.poll(10, TimeUnit.SECONDS)
		checkNotNull(breakpoints) { "The debugger got no breakpoints" }
		return breakpoints.map { "${it.source.name}:${(it as PositionalBreakpoint).line}" }
	}
}
