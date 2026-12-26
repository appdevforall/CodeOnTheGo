package org.appdevforall.codeonthego.app

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.lifecycleScope
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.CodeEditor
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.activities.editor.FileSaveOutcome
import org.appdevforall.codeonthego.activities.editor.PeerCursorOverlayManager
import org.appdevforall.codeonthego.editor.ui.IDEEditor
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.plugins.manager.services.IdeEditorServiceImpl
import org.appdevforall.codeonthego.plugins.services.CursorPosition
import org.appdevforall.codeonthego.plugins.services.SelectionRange
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.flashError
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridges the IDE editor surface (an [EditorHandlerActivity] and its underlying Sora
 * `CodeEditor`s) to the plugin-facing `IdeEditorService.EditorProvider` contract.
 *
 * Lifecycle: created and registered by the editor activity in `onCreate`, and the activity
 * detaches it in `onDestroy` by calling `setEditorProvider(null)` on `PluginManager`.
 *
 * Activity reference is held weakly so a leaked provider can never keep the activity alive.
 */
class EditorProviderImpl(
	activity: EditorHandlerActivity,
) : IdeEditorServiceImpl.EditorProvider {
	private val activityRef = WeakReference(activity)
	private val mainHandler = Handler(Looper.getMainLooper())
	private val fileCallbacks = java.util.concurrent.CopyOnWriteArrayList<(File?) -> Unit>()
	private val contentCallbacks =
		java.util.concurrent.CopyOnWriteArrayList<(String, Int, Int, String) -> Unit>()
	private val peerPresenceOverlay =
		PeerCursorOverlayManager { file ->
			activity()?.getEditorForFile(file)?.editor
		}

	private val internalListener: (File?) -> Unit = { file ->
		fileCallbacks.forEach { cb ->
			try {
				cb(file)
			} catch (_: Exception) {
			}
		}
	}

	init {
		EditorEvents.addFileChangeListener(internalListener)
		// Content changes reach us via the editor's existing DocumentChangeEvent (posted to the
		// global EventBus on every edit); we fan them out to plugin-registered callbacks.
		EventBus.getDefault().register(this)
	}

	/**
	 * Detaches from EditorEvents / EventBus and clears any plugin-registered callbacks. Called
	 * by the activity in `onDestroy`.
	 */
	fun dispose() {
		EditorEvents.removeFileChangeListener(internalListener)
		EventBus.getDefault().unregister(this)
		fileCallbacks.clear()
		contentCallbacks.clear()
		onMain {
			peerPresenceOverlay.clearAll()
			true
		}
		activityRef.clear()
	}

	/**
	 * Bridges the editor's per-keystroke [DocumentChangeEvent] to the plugin content-change
	 * contract `(fileContent, cursorLine, cursorColumn, language)`. Line/column are 0-indexed,
	 * matching what plugins expect. Runs on the main thread so the editor cursor is current.
	 */
	@Subscribe(threadMode = ThreadMode.MAIN)
	fun onDocumentChange(event: DocumentChangeEvent) {
		if (contentCallbacks.isEmpty()) return
		val file = event.file.toFile()
		// Only fan out changes for the focused file; ghost text can only target the visible editor.
		if (file.absolutePath != getCurrentFile()?.absolutePath) return
		val editor = activity()?.getEditorForFile(file)?.editor
		val content = event.newText ?: editor?.text?.toString() ?: return
		// Prefer the live cursor; fall back to the change's end position (also 0-indexed).
		val cursor = editor?.cursor
		val line = cursor?.leftLine ?: event.changeRange.end.line
		val column = cursor?.leftColumn ?: event.changeRange.end.column
		val language = languageIdForFile(file) ?: file.extension.lowercase()
		contentCallbacks.forEach { cb ->
			try {
				cb(content, line, column, language)
			} catch (_: Exception) {
			}
		}
	}

	private fun activity(): EditorHandlerActivity? = activityRef.get()?.takeIf { !it.isDestroyed }

	// --- File state ---------------------------------------------------------

	override fun getCurrentFile(): File? {
		val activity = activity() ?: return null
		val direct = activity.editorViewModel.getCurrentFile()
		if (direct != null) return direct

		// Active tab may be a plugin tab; fall back to the last real file we saw,
		// but only if it's still actually open.
		val fallback = EditorEvents.lastActiveFile ?: return null
		val opened = activity.editorViewModel.getOpenedFiles()
		val target = fallback.absolutePath
		return if (opened.any { it.absolutePath == target }) fallback else null
	}

	override fun getOpenFiles(): List<File> = activity()?.editorViewModel?.getOpenedFiles() ?: emptyList()

	override fun isFileOpen(file: File): Boolean {
		val opened = activity()?.editorViewModel?.getOpenedFiles() ?: return false
		val target = file.absolutePath
		return opened.any { it.absolutePath == target }
	}

	override fun isFileModified(file: File): Boolean = activity()?.getEditorForFile(file)?.isModified == true

	override fun getModifiedFiles(): List<File> {
		val activity = activity() ?: return emptyList()
		return activity.editorViewModel
			.getOpenedFiles()
			.filter { activity.getEditorForFile(it)?.isModified == true }
	}

	// --- Cursor / selection / line text ------------------------------------

	// When a plugin tab is on top, `getCurrentEditor()` is null; fall back to the editor
	// for the last real file so plugins can still inspect cursor/selection/content.
	private fun inspectableEditor(): CodeEditor? {
		val activity = activity() ?: return null
		activity.getCurrentEditor()?.editor?.let { return it }
		val file = getCurrentFile() ?: return null
		return activity.getEditorForFile(file)?.editor
	}

	override fun getCurrentSelection(): String? {
		val editor = inspectableEditor() ?: return null
		val cursor = editor.cursor
		if (!cursor.isSelected) return null
		return editor.text.subSequence(cursor.left, cursor.right).toString()
	}

	override fun getCurrentFileContent(): String? = inspectableEditor()?.text?.toString()

	override fun getFileContent(file: File): String? =
		activity()
			?.getEditorForFile(file)
			?.editor
			?.text
			?.toString()

	override fun getCurrentCursorPosition(): CursorPosition? {
		val editor = inspectableEditor() ?: return null
		val cursor = editor.cursor
		return CursorPosition(cursor.leftLine, cursor.leftColumn, cursor.left)
	}

	override fun getCurrentSelectionRange(): SelectionRange? {
		val editor = inspectableEditor() ?: return null
		val cursor = editor.cursor
		if (!cursor.isSelected) return null
		return SelectionRange(cursor.leftLine, cursor.leftColumn, cursor.rightLine, cursor.rightColumn)
	}

	override fun getCurrentLineText(): String? {
		val editor = inspectableEditor() ?: return null
		val line = editor.cursor.leftLine
		val text = editor.text
		if (line !in 0 until text.lineCount) return null
		return text.getLine(line).toString()
	}

	override fun getLineText(
		file: File,
		lineNumber: Int,
	): String? {
		val editor = activity()?.getEditorForFile(file)?.editor ?: return null
		val text = editor.text
		if (lineNumber !in 0 until text.lineCount) return null
		return text.getLine(lineNumber).toString()
	}

	override fun getLineCount(file: File): Int =
		activity()
			?.getEditorForFile(file)
			?.editor
			?.text
			?.lineCount ?: 0

	override fun getWordAtCursor(): String? {
		val editor = inspectableEditor() ?: return null
		val cursor = editor.cursor
		val text = editor.text
		val line = cursor.leftLine
		if (line !in 0 until text.lineCount) return null
		val lineText = text.getLine(line).toString()
		val column = cursor.leftColumn.coerceIn(0, lineText.length)
		var start = column
		while (start > 0 && lineText[start - 1].isWordChar()) start--
		var end = column
		while (end < lineText.length && lineText[end].isWordChar()) end++
		if (start == end) return null
		return lineText.substring(start, end)
	}

	override fun getCurrentLanguageId(): String? = getCurrentFile()?.let { languageIdForFile(it) }

	override fun getFileLanguageId(file: File): String? = languageIdForFile(file)

	// --- Tab control --------------------------------------------------------

	override fun openFile(file: File): Boolean {
		val activity = activity() ?: return false
		activity.openFileAsync(file) {}
		return true
	}

	override fun openFileAt(
		file: File,
		line: Int,
		column: Int,
	): Boolean {
		val activity = activity() ?: return false
		// pointRange rather than an open-coded Range(pos, pos): same factory, and it keeps this
		// Position out of the Range that openFileAndSelect's pipeline goes on to clamp in place.
		activity.openFileAndSelect(file, Range.pointRange(Position(line.coerceAtLeast(0), column.coerceAtLeast(0))))
		return true
	}

	override fun saveCurrentFile(): Boolean =
		// On the main thread, so that no tab can close between reading the index and finding its editor.
		onMain {
			val activity = activity() ?: return@onMain false
			val editor = activity.getEditorAtIndex(activity.editorViewModel.getCurrentFileIndex()) ?: return@onMain false
			// The editor, not its tab number: another tab may close or be selected before the save runs.
			activity.lifecycleScope.launch {
				val file = editor.file ?: return@launch
				val outcome = AtomicReference(FileSaveOutcome.FAILED)
				activity.saveFileResult(file, outcome)
				// Not the return value, which is also false for a tab closed meanwhile.
				if (outcome.get() == FileSaveOutcome.FAILED) activity.flashError(R.string.save_failed)
			}
			true
		}

	/**
	 * Saves [file]'s buffer whatever tab has focus, suspending until the bytes are on disk.
	 *
	 * Bounded by [SAVE_TIMEOUT_MS] for the same reason [onMain] is bounded: a wedged editor
	 * must not park a plugin's coroutine for the rest of the session. Once bytes start moving
	 * the save runs to completion under `NonCancellable`, because `CodeEditorView.save` is not
	 * cancellation-atomic: interrupted between the write and its `markUnmodified()` it would
	 * leave the file written but the buffer flagged dirty.
	 *
	 * The bound therefore cannot abort a write in progress, only outlast it - so the answer
	 * comes from the outcome the save records, not from whether this coroutine got to see it
	 * return. That is what keeps a `false` here from meaning "written, but reported unwritten".
	 *
	 * Must be awaited from a coroutine, never bridged with `runBlocking` on the main thread.
	 * `CodeEditorView.save` runs the write on its own thread and resumes via
	 * `Dispatchers.Main.immediate`; `runBlocking` parks the main thread without draining the
	 * Android looper, so that resumption would never run. The timeout does not rescue that
	 * case either - the cancellation has to resume on the same blocked looper.
	 */
	override suspend fun saveFile(file: File): Boolean {
		val activity = activity() ?: return false
		val outcome = AtomicReference(FileSaveOutcome.FAILED)
		val returned = withTimeoutOrNull(SAVE_TIMEOUT_MS) { activity.saveFileResult(file, outcome) }
		val reachedDisk = outcome.get().reachedDisk
		if (returned == null) {
			// Not "aborting": the write is NonCancellable, so it either had not started or ran
			// to completion regardless of this bound.
			log.warn(
				"Save of {} outran the {}ms bound; outcome was {}",
				file.name,
				SAVE_TIMEOUT_MS,
				outcome.get(),
			)
		}
		return reachedDisk
	}

	// --- Buffer edits -------------------------------------------------------

	override fun insertTextAtCursor(text: String): Boolean =
		onMain {
			val editor = inspectableEditor() ?: return@onMain false
			val cursor = editor.cursor
			editor.text.runEdit {
				if (cursor.isSelected) {
					replace(cursor.leftLine, cursor.leftColumn, cursor.rightLine, cursor.rightColumn, text)
				} else {
					insert(cursor.leftLine, cursor.leftColumn, text)
				}
			}
			true
		}

	override fun replaceSelection(text: String): Boolean =
		onMain {
			val editor = inspectableEditor() ?: return@onMain false
			val cursor = editor.cursor
			if (!cursor.isSelected) return@onMain false
			editor.text.runEdit {
				replace(cursor.leftLine, cursor.leftColumn, cursor.rightLine, cursor.rightColumn, text)
			}
			true
		}

	override fun appendToLine(
		file: File,
		line: Int,
		text: String,
	): Boolean = lineEdit(file, line, existing = true) { insert(line, getColumnCount(line), text) }

	override fun prependToLine(
		file: File,
		line: Int,
		text: String,
	): Boolean = lineEdit(file, line, existing = true) { insert(line, 0, text) }

	override fun replaceLine(
		file: File,
		line: Int,
		newText: String,
	): Boolean = lineEdit(file, line, existing = true) { replace(line, 0, line, getColumnCount(line), newText) }

	override fun insertLineBefore(
		file: File,
		line: Int,
		text: String,
	): Boolean {
		val payload = if (text.endsWith("\n")) text else "$text\n"
		return lineEdit(file, line, existing = false) { insert(line, 0, payload) }
	}

	override fun deleteLine(
		file: File,
		line: Int,
	): Boolean =
		lineEdit(file, line, existing = true) {
			if (line < lineCount - 1) {
				delete(line, 0, line + 1, 0)
			} else if (line > 0) {
				delete(line - 1, getColumnCount(line - 1), line, getColumnCount(line))
			} else {
				delete(line, 0, line, getColumnCount(line))
			}
		}

	override fun replaceRange(
		file: File,
		range: SelectionRange,
		newText: String,
	): Boolean =
		onMain {
			val editor = activity()?.getEditorForFile(file)?.editor ?: return@onMain false
			val content = editor.text
			val maxLine = content.lineCount - 1
			if (range.startLine !in 0..maxLine || range.endLine !in 0..maxLine) return@onMain false
			content.runEdit {
				replace(range.startLine, range.startColumn, range.endLine, range.endColumn, newText)
			}
			true
		}

	override fun showPeerCursor(
		file: File,
		line: Int,
		column: Int,
		peerId: String,
		peerName: String,
		peerColor: Int,
	): Boolean =
		onMain {
			peerPresenceOverlay.addMarker(file, line, column, peerId, peerName, peerColor)
		}

	override fun hidePeerCursor(
		file: File,
		peerId: String,
	): Boolean =
		onMain {
			peerPresenceOverlay.removeMarker(file, peerId)
		}

	override fun clearPeerCursors(file: File) {
		onMain {
			peerPresenceOverlay.clear(file)
			true
		}
	}

	/**
	 * Resolves the editor for [file], validates [line] (bounds differ between edits that
	 * mutate an existing line and those that insert a new one), and runs [block] inside a
	 * single batched edit on the main thread. `existing = true` requires 0 <= line < lineCount;
	 * `existing = false` allows line == lineCount for "insert at end".
	 */
	private inline fun lineEdit(
		file: File,
		line: Int,
		existing: Boolean,
		crossinline block: Content.() -> Unit,
	): Boolean =
		onMain {
			val editor = activity()?.getEditorForFile(file)?.editor ?: return@onMain false
			val content = editor.text
			val valid = if (existing) line in 0 until content.lineCount else line in 0..content.lineCount
			if (!valid) return@onMain false
			content.runEdit(block)
			true
		}

	override fun addFileChangeCallback(callback: (File?) -> Unit) {
		fileCallbacks.addIfAbsent(callback)
	}

	override fun removeFileChangeCallback(callback: (File?) -> Unit) {
		fileCallbacks.remove(callback)
	}

	override fun addContentChangeCallback(callback: (String, Int, Int, String) -> Unit) {
		contentCallbacks.addIfAbsent(callback)
	}

	override fun removeContentChangeCallback(callback: (String, Int, Int, String) -> Unit) {
		contentCallbacks.remove(callback)
	}

	// --- Inline suggestions -------------------------------------------------

	override fun showInlineSuggestion(
		pluginId: String,
		text: String,
	) {
		mainHandler.post {
			(inspectableEditor() as? IDEEditor)?.showInlineSuggestion(pluginId, text)
		}
	}

	override fun dismissInlineSuggestion(pluginId: String) {
		mainHandler.post {
			(inspectableEditor() as? IDEEditor)?.dismissInlineSuggestion(pluginId)
		}
	}

	// --- Helpers ------------------------------------------------------------

	private inline fun <T> Content.runEdit(block: Content.() -> T): T {
		beginBatchEdit()
		try {
			return block()
		} finally {
			endBatchEdit()
		}
	}

	/**
	 * Posts [block] to the main thread and blocks the caller until it finishes. If the main
	 * thread doesn't process the edit within [MAIN_EDIT_TIMEOUT_SECONDS] the call logs a
	 * warning and returns `false` rather than hanging the plugin's thread or throwing
	 * through to an uncaught-exception handler - a deadlocked UI should not be able to take
	 * the IDE down with it. A [block] that has not started by then never runs, so `false` does
	 * not turn into an edit later.
	 */
	private inline fun onMain(crossinline block: () -> Boolean): Boolean {
		if (Looper.myLooper() === mainHandler.looper) return block()
		val latch = CountDownLatch(1)
		val resultRef = AtomicReference(false)
		val errorRef = AtomicReference<Throwable?>(null)
		// Set by whichever comes first: the main thread starting the block, or the caller giving up.
		val claimed = AtomicBoolean(false)
		mainHandler.post {
			if (!claimed.compareAndSet(false, true)) return@post
			try {
				resultRef.set(block())
			} catch (t: Throwable) {
				errorRef.set(t)
			} finally {
				latch.countDown()
			}
		}
		var finished = latch.await(MAIN_EDIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
		if (!finished && !claimed.compareAndSet(false, true)) {
			// It started just in time, so wait for its real result.
			finished = latch.await(MAIN_EDIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
		}
		if (!finished) {
			log.warn(
				"Main thread did not process plugin edit within {}s; aborting",
				MAIN_EDIT_TIMEOUT_SECONDS,
			)
			return false
		}
		errorRef.get()?.let { throw it }
		return resultRef.get()
	}

	private fun Char.isWordChar(): Boolean = isLetterOrDigit() || this == '_'

	private fun languageIdForFile(file: File): String? {
		val ext = file.extension.lowercase()
		return when (ext) {
			"" -> null
			"kt", "kts" -> "kotlin"
			"java" -> "java"
			"xml" -> "xml"
			"json" -> "json"
			"gradle" -> "groovy"
			"groovy" -> "groovy"
			"md", "markdown" -> "markdown"
			"yml", "yaml" -> "yaml"
			"properties" -> "properties"
			"sh", "bash" -> "shell"
			"c" -> "c"
			"cpp", "cc", "cxx", "h", "hpp" -> "cpp"
			"py" -> "python"
			"js" -> "javascript"
			"ts" -> "typescript"
			"html", "htm" -> "html"
			"css" -> "css"
			else -> ext
		}
	}

	companion object {
		private const val MAIN_EDIT_TIMEOUT_SECONDS = 5L

		// Generous next to MAIN_EDIT_TIMEOUT_SECONDS: this covers resolving the editor plus a
		// whole file write, not a single main-thread hop, and a large buffer on slow storage
		// legitimately takes seconds.
		private const val SAVE_TIMEOUT_MS = 30_000L
		private val log = LoggerFactory.getLogger(EditorProviderImpl::class.java)
	}
}
