package org.appdevforall.codeonthego.lsp.kotlin.compiler.index

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.appdevforall.codeonthego.eventbus.events.editor.ChangeType
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.logging.provider.IdeLogRouter
import org.appdevforall.codeonthego.lsp.kotlin.compiler.read
import org.appdevforall.codeonthego.lsp.kotlin.fixtures.KtLspTest
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.projects.FileManager
import org.junit.After
import org.junit.Test
import org.slf4j.event.Level
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * A pinned path resolves to one `KtFile` instance for the whole scope, whichever door asks.
 *
 * The pinned instance is deliberately never carried out of a `read` block - the scope guard rejects
 * that - so these tests compare identity inside the block, or through an identity hash captured
 * inside it.
 */
internal class LiveKtFilePinTest : KtLspTest() {
	companion object {
		private const val REFRESH_TIMEOUT_SECONDS = 10L
		private const val POLL_INTERVAL_MILLIS = 20L
	}

	override val enableParserEventSystem = true

	private val openedPaths = mutableListOf<Path>()

	@After
	fun closeDocs() {
		openedPaths.forEach { FileManager.onDocumentClose(DocumentCloseEvent(it)) }
		openedPaths.clear()
	}

	private val content =
		"""
		package p

		class Widget

		fun render(a: Int, b: Int): Int = extracted(b, a) + a

		private fun extracted(b: Int, a: Int): Int = b * a
		""".trimIndent()

	private fun openDocument(): Path {
		createSourceFile("Main.kt", content)
		val path = env.sourceRoots.first().resolve("Main.kt")
		FileManager.onDocumentOpen(DocumentOpenEvent(path, content, 1))
		openedPaths.add(path)
		return path
	}

	private fun bumpVersion(
		path: Path,
		version: Int,
		text: String = content,
	) {
		FileManager.onDocumentContentChange(
			DocumentChangeEvent(path, text, text, version, ChangeType.NEW_TEXT, 0, Range.NONE),
		)
	}

	@OptIn(UnpinnedKtFileAccess::class, ResolutionSideKtFileAccess::class)
	@Test
	fun `a version bump inside a pin does not install a second instance`() {
		val path = openDocument()

		val doorsAgree =
			env.ktSymbolIndex.withLiveKtFile(path) { live ->
				bumpVersion(path, 2)
				/*
				 * In production this second request is any other acquisition - the refresh scheduler,
				 * completion, a code action - running while the pinned analysis is still going; unpinned it
				 * installs a superseding instance for the same path. getKtFile is the resolution-side door
				 * DeclarationProvider takes. Both must answer with the pinned instance.
				 */
				runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) }
				val superseding = env.ktSymbolIndex.peekLiveKtFile(path)
				live.read { it === superseding && it === env.ktSymbolIndex.getKtFile(path) }
			}!!

		assertThat(doorsAgree).isTrue()
	}

	@OptIn(ResolutionSideKtFileAccess::class)
	@Test
	fun `the resolution door keeps the pinned instance after the document is closed`() {
		val path = openDocument()

		val doorAgrees =
			env.ktSymbolIndex.withLiveKtFile(path) { live ->
				/*
				 * Closing a tab mid-analysis is CompilationEnvironment.onFileClosed, which drops the
				 * current-file cache for the path. Unpinned, the resolution door then falls through to a
				 * freshly loaded disk instance while the analysis is still holding the live one.
				 */
				FileManager.onDocumentClose(DocumentCloseEvent(path))
				openedPaths.remove(path)
				env.ktSymbolIndex.invalidateCurrent(path)
				live.read { it === env.ktSymbolIndex.getKtFile(path) }
			}!!

		assertThat(doorAgrees).isTrue()
	}

	@Test
	fun `isStale reports a version bump that happened during the pin`() {
		val path = openDocument()

		val staleness =
			env.ktSymbolIndex.withLiveKtFile(path) { live ->
				val before = live.isStale
				bumpVersion(path, 2)
				before to live.isStale
			}!!

		assertThat(staleness).isEqualTo(false to true)
	}

	@Test
	fun `a nested pin on the same path reuses the outer instance`() {
		val path = openDocument()

		val instances =
			env.ktSymbolIndex.withLiveKtFile(path) { outer ->
				val innerId =
					env.ktSymbolIndex.withLiveKtFile(path) { inner ->
						inner.read { System.identityHashCode(it) }
					}!!
				outer.read { System.identityHashCode(it) } to innerId
			}!!

		assertThat(instances.second).isEqualTo(instances.first)
	}

	@OptIn(ResolutionSideKtFileAccess::class)
	@Test
	fun `an inner scope release does not unpin the path for the outer scope`() {
		val path = openDocument()

		val stillPinned =
			env.ktSymbolIndex.withLiveKtFile(path) { outer ->
				/*
				 * Dropping the current-file cache (what CompilationEnvironment does on a close or a move) is
				 * what makes the registry entry observable from the resolution side at all: while that cache
				 * still holds the instance, its peek answers with the pinned object whether or not the path
				 * is pinned. With it gone, an unpinned door loads a separate disk instance instead.
				 */
				env.ktSymbolIndex.invalidateCurrent(path)
				env.ktSymbolIndex.withLiveKtFile(path) { inner -> inner.read { it.name } }
				outer.read { it === env.ktSymbolIndex.getKtFile(path) }
			}!!

		assertThat(stillPinned).isTrue()
	}

	@OptIn(UnpinnedKtFileAccess::class)
	@Test
	fun `a refresh owed during a pin is applied after release`() {
		val path = openDocument()

		val bumped = "$content\n\nfun added(): Int = 0"
		env.ktSymbolIndex.withLiveKtFile(path) { live ->
			bumpVersion(path, 2, bumped)
			// Answered from the pin, which leaves the refresh for the new version owed.
			runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) }
			assertThat(live.read { it.text }).isEqualTo(content)
			val id = live.read { System.identityHashCode(it) }
			val cached = env.ktSymbolIndex.peekLiveKtFile(path)
			assertThat(System.identityHashCode(cached)).isEqualTo(id)
		}

		// Nothing below asks for the current file, so only the release's own deferred refresh can
		// bring the live file to the new text.
		assertThat(awaitLiveText(path, bumped)).isTrue()
	}

	/**
	 * Polls through [KtSymbolIndex.peekLiveKtFile] because it never refreshes: acquiring a pin would
	 * launch the refresh itself and hide a release that forgot to.
	 */
	@OptIn(UnpinnedKtFileAccess::class)
	private fun awaitLiveText(
		path: Path,
		expected: String,
	): Boolean {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REFRESH_TIMEOUT_SECONDS)
		while (System.nanoTime() < deadline) {
			val text = env.project.read { env.ktSymbolIndex.peekLiveKtFile(path)?.text }
			if (text == expected) return true
			Thread.sleep(POLL_INTERVAL_MILLIS)
		}
		return false
	}

	@Test
	fun `a refresh that fails when the pin is released is logged, not thrown, and the next request recovers`() {
		val path = openDocument()
		runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) }
		val logged = ConcurrentLinkedQueue<String>()
		val uncaught = ConcurrentLinkedQueue<Throwable>()
		val sink =
			IdeLogRouter.ExternalSink { level, _, message, _ ->
				if (level == Level.ERROR && "Failed to refresh" in message) logged += message
			}
		val previous = Thread.getDefaultUncaughtExceptionHandler()
		Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
		IdeLogRouter.addSink(sink)
		try {
			val jobsBefore = env.indexJob.children.toSet()
			env.ktSymbolIndex.withLiveKtFile(path) {
				bumpVersion(path, 2, "$content\n// edited")
				runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) }
				env.ktSymbolIndex.incrementalDocument(path)!!.reparseOverride =
					{ ReparseOutcome.Failed("forced by test", null) }
				env.ktSymbolIndex.beforeParsedDocumentPublished = {
					env.ktSymbolIndex.beforeParsedDocumentPublished = null
					error("forced by test")
				}
			}

			// A job reports an uncaught exception before it completes, so both outcomes are final here.
			val refresh =
				env.indexJob.children
					.filter { it !in jobsBefore }
					.toList()
			runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(REFRESH_TIMEOUT_SECONDS)) { refresh.joinAll() } }
			assertThat(uncaught).isEmpty()
			assertThat(logged).hasSize(1)
		} finally {
			IdeLogRouter.removeSink(sink)
			Thread.setDefaultUncaughtExceptionHandler(previous)
			env.ktSymbolIndex.beforeParsedDocumentPublished = null
		}

		val text = env.ktSymbolIndex.withLiveKtFile(path) { live -> live.read { it.text } }
		assertThat(text).isEqualTo("$content\n// edited")
	}

	@OptIn(UnpinnedKtFileAccess::class, ResolutionSideKtFileAccess::class)
	@Test
	fun `after a failed refresh the non-blocking doors miss instead of throwing`() {
		val path = openDocument()
		runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) }
		bumpVersion(path, 2, "$content\n// edited")
		env.ktSymbolIndex.incrementalDocument(path)!!.reparseOverride =
			{ ReparseOutcome.Failed("forced by test", null) }
		env.ktSymbolIndex.beforeParsedDocumentPublished = { error("forced by test") }
		try {
			val refresh = runCatching { runBlocking { env.ktSymbolIndex.refreshCurrentKtFile(path) } }
			assertThat(refresh.isFailure).isTrue()

			assertThat(env.ktSymbolIndex.peekLiveKtFile(path)).isNull()
			assertThat(env.project.read { env.ktSymbolIndex.getKtFile(path)?.text }).isEqualTo(content)
		} finally {
			env.ktSymbolIndex.beforeParsedDocumentPublished = null
		}
	}

	@Test
	fun `the pinned file must not escape its scope`() {
		val path = openDocument()

		val failure =
			runCatching {
				env.ktSymbolIndex.withLiveKtFile(path) { live -> live.read { it } }
			}.exceptionOrNull()

		assertThat(failure).isInstanceOf(IllegalStateException::class.java)
	}

	@Test
	fun `a pin on a path with no open document still yields the disk instance`() {
		createSourceFile("Closed.kt", content)
		val path = env.sourceRoots.first().resolve("Closed.kt")

		val file = env.ktSymbolIndex.withLiveKtFile(path) { live -> live.read { it.name } }

		assertThat(file).isEqualTo("Closed.kt")
	}
}
