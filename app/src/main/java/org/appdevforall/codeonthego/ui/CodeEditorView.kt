/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

// readWriteContext is a CloseableCoroutineDispatcher, which is experimental; every use site
// would otherwise need its own opt-in.
@file:OptIn(ExperimentalCoroutinesApi::class)

package org.appdevforall.codeonthego.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.util.TypedValue.COMPLEX_UNIT_SP
import android.view.InputDevice
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import androidx.appcompat.widget.LinearLayoutCompat
import androidx.core.view.isVisible
import io.github.rosemoe.sora.event.ClickEvent
import io.github.rosemoe.sora.event.InterceptTarget
import io.github.rosemoe.sora.event.TextSizeChangeEvent
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentLockAccessor
import io.github.rosemoe.sora.text.LineSeparator
import io.github.rosemoe.sora.util.IntPair
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.DirectAccessProps
import io.github.rosemoe.sora.widget.REGION_LINE_NUMBER
import io.github.rosemoe.sora.widget.component.Magnifier
import io.github.rosemoe.sora.widget.resolveTouchRegion
import io.sentry.Sentry
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.activities.editor.BaseEditorActivity
import org.appdevforall.codeonthego.editor.api.IEditor
import org.appdevforall.codeonthego.editor.databinding.LayoutCodeEditorBinding
import org.appdevforall.codeonthego.editor.events.FileUpdateEvent
import org.appdevforall.codeonthego.editor.events.LanguageUpdateEvent
import org.appdevforall.codeonthego.editor.language.IDELanguage
import org.appdevforall.codeonthego.editor.ui.EditorSearchLayout
import org.appdevforall.codeonthego.editor.ui.IDEEditor
import org.appdevforall.codeonthego.editor.ui.IDEEditor.Companion.createInputTypeFlags
import org.appdevforall.codeonthego.editor.utils.ContentReadWrite.readContent
import org.appdevforall.codeonthego.editor.utils.ContentReadWrite.writeTo
import org.appdevforall.codeonthego.editor.utils.ContentSnapshot
import org.appdevforall.codeonthego.editor.utils.snapshot
import org.appdevforall.codeonthego.eventbus.events.preferences.PreferenceChangeEvent
import org.appdevforall.codeonthego.lsp.BreakpointHandler
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.lsp.IDELanguageClientImpl
import org.appdevforall.codeonthego.lsp.PluginLanguageSupport
import org.appdevforall.codeonthego.lsp.api.ILanguageServer
import org.appdevforall.codeonthego.lsp.api.ILanguageServerRegistry
import org.appdevforall.codeonthego.lsp.java.JavaLanguageServer
import org.appdevforall.codeonthego.lsp.kotlin.KotlinLanguageServer
import org.appdevforall.codeonthego.lsp.xml.XMLLanguageServer
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.plugins.manager.services.PluginWorkspaceEvents
import org.appdevforall.codeonthego.preferences.internal.EditorPreferences
import org.appdevforall.codeonthego.syntax.colorschemes.SchemeAndroidIDE
import org.appdevforall.codeonthego.tasks.cancelIfActive
import org.appdevforall.codeonthego.tasks.runOnUiThread
import org.appdevforall.codeonthego.utils.customOrJBMono
import org.appdevforall.codeonthego.utils.dpToPx
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

private const val MIN_FONT_SIZE = EditorPreferences.FONT_SIZE_MIN
private const val DEFAULT_FONT_SIZE = EditorPreferences.FONT_SIZE_DEFAULT
private const val MAX_FONT_SIZE = EditorPreferences.FONT_SIZE_MAX

/**
 * A view that handles opened code editor.
 *
 * @author Akash Yadav
 */
@SuppressLint("ViewConstructor")
class CodeEditorView(
	context: Context,
	file: File,
	selection: Range,
	private val onSaved: () -> Unit,
) : LinearLayoutCompat(context),
	BreakpointHandler.EventListener,
	Closeable {
	@Suppress("ktlint:standard:backing-property-naming")
	private var _binding: LayoutCodeEditorBinding? = null

	@Suppress("ktlint:standard:backing-property-naming")
	private var _searchLayout: EditorSearchLayout? = null

	private val codeEditorScope =
		CoroutineScope(
			Dispatchers.Default + CoroutineName("CodeEditorView"),
		)

	/**
	 * The [CoroutineContext][kotlin.coroutines.CoroutineContext] used to reading and writing the file
	 * in this editor. We use a separate, single-threaded context assuming that the file will be either
	 * read from or written to at a time, but not both. If in future we add support for anything like
	 * that, the number of thread should probably be increased.
	 */
	@OptIn(DelicateCoroutinesApi::class)
	private val readWriteContext = newSingleThreadContext("CodeEditorView")

	private val binding: LayoutCodeEditorBinding
		get() = checkNotNull(_binding) { "Binding has been destroyed" }

	private val searchLayout: EditorSearchLayout
		get() = checkNotNull(_searchLayout) { "Search layout has been destroyed" }

	/**
	 * Get the file of this editor.
	 */
	val file: File?
		get() = editor?.file

	/**
	 * Get the [IDEEditor] instance of this editor view.
	 */
	val editor: IDEEditor?
		get() = _binding?.editor

	/**
	 * Returns whether the content of the editor has been modified.
	 *
	 * @see IDEEditor.isModified
	 */
	val isModified: Boolean
		get() = editor?.isModified ?: false

	/** Called on the main thread if the file could not be read. The editor then has no [file]. */
	var onReadFailed: () -> Unit = {}

	companion object {
		private val log = LoggerFactory.getLogger(CodeEditorView::class.java)
	}

	// Held directly so removal doesn't depend on Lookup still holding the client (ADFA-5388).
	private val debugClient = IDEDebugClientImpl.requireInstance()

	init {
		debugClient.breakpoints.addListener(this)

		_binding = LayoutCodeEditorBinding.inflate(LayoutInflater.from(context))

		binding.editor.apply {
			isHighlightCurrentBlock = true
			dividerWidth = context.dpToPx(2f).toFloat()
			colorScheme = SchemeAndroidIDE.newInstance(context)
			lineSeparator = LineSeparator.LF

			props.apply {
				autoCompletionOnComposing = true
				drawCustomLineBgOnCurrentLine = true
				cursorLineBgOverlapBehavior = DirectAccessProps.CURSOR_LINE_BG_OVERLAP_MIXED
			}

			subscribeEvent(ClickEvent::class.java) { event, _ ->
				// if the editor is not backed by a file, then there's no point in adding a breakpoint
				val editorFile = this.file ?: return@subscribeEvent
				val region = IntPair.getFirst(resolveTouchRegion(event.causingEvent))
				if (region == REGION_LINE_NUMBER) {
					val language = editorLanguage as? IDELanguage? ?: return@subscribeEvent
					val server = languageServer ?: return@subscribeEvent
					if (server.supportsDebugging(editorFile.toPath())) {
						event.intercept(InterceptTarget.TARGET_EDITOR)

						// If we already have a breakpoint added, we won't have received this event
						// this is because the click is consumed by the SideIconClickEvent for the breakpoint would have consumed this event
						// as a result, it's safe to assume that there aren't any breakpoints on this line
						debugClient.toggleBreakpoint(editorFile, event.line)
						language.toggleBreakpoint(event.line)
						postInvalidate()
					}
				}
			}

			subscribeEvent(LanguageUpdateEvent::class.java) { _, _ ->
				this.file?.also { file ->
					resetBreakpointsInFile(file)
				}
			}

			subscribeEvent(FileUpdateEvent::class.java) { _, _ ->
				this.file?.also { file ->
					resetBreakpointsInFile(file)
				}
			}

			val displayMetrics = context.resources.displayMetrics
			val minSizePx = TypedValue.applyDimension(COMPLEX_UNIT_SP, MIN_FONT_SIZE, displayMetrics)
			val maxSizePx = TypedValue.applyDimension(COMPLEX_UNIT_SP, MAX_FONT_SIZE, displayMetrics)
			setScaleTextSizes(minSizePx, maxSizePx)

			subscribeEvent(TextSizeChangeEvent::class.java) { event, _ ->
				val metrics = context.resources.displayMetrics
				val newFontSize =
					if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
						TypedValue.deriveDimension(COMPLEX_UNIT_SP, event.newTextSize, metrics)
					} else {
						@Suppress("DEPRECATION")
						event.newTextSize / metrics.scaledDensity
					}

				val currentFontSize = EditorPreferences.fontSize
				val diff = abs(newFontSize - currentFontSize)
				if (newFontSize in MIN_FONT_SIZE..MAX_FONT_SIZE && diff > 0.01f) {
					EditorPreferences.fontSize = newFontSize
				}
			}
		}

		binding.editor.setOnGenericMotionListener { _, event ->
			if (event.action != MotionEvent.ACTION_SCROLL) {
				return@setOnGenericMotionListener false
			}

			if (event.source and InputDevice.SOURCE_CLASS_POINTER == 0) {
				return@setOnGenericMotionListener false
			}

			// Only handle Ctrl + mouse wheel here; let the editor handle all other scroll events.
			if ((event.metaState and KeyEvent.META_CTRL_ON) == 0) {
				return@setOnGenericMotionListener false
			}

			val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
			if (vScroll == 0f) {
				return@setOnGenericMotionListener false
			}

			if (vScroll > 0f) {
				changeFontSizeBy(1f)
			} else if (vScroll < 0f) {
				changeFontSizeBy(-1f)
			}

			true
		}

		_searchLayout =
			EditorSearchLayout(context, binding.editor).apply {
				onSearchModeChanged = { isActive ->
					(this@CodeEditorView.context as? BaseEditorActivity)
						?.setEditorSearchModeActive(isActive)
				}
			}
		orientation = VERTICAL

		removeAllViews()
		addView(binding.root, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
		addView(searchLayout, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

		readFileAndApplySelection(file, selection)
	}

	override fun onHighlightLine(
		file: String,
		line: Int,
	) {
		if (file != this.file?.canonicalPath) {
			return
		}

		(editor?.editorLanguage as? IDELanguage?)?.apply {
			unhighlightLines()
			highlightLine(line)
		}
	}

	override fun onUnhighlight() {
		(editor?.editorLanguage as? IDELanguage?)?.apply {
			unhighlightLines()
		}
	}

	private fun resetBreakpointsInFile(file: File) {
		val handler = debugClient.breakpoints

		codeEditorScope.launch {
			val breakpoints = handler.positionalBreakpointsInFile(file)

			val highlightedLine =
				handler.highlightedLocation?.takeIf { it.first == file.canonicalPath }?.second
			editor?.apply {
				(editorLanguage as? IDELanguage?)?.apply {
					removeAllBreakpoints()
					addBreakpoints(breakpoints.map { it.line })
					unhighlightLines()
					if (highlightedLine != null) {
						highlightLine(highlightedLine)
					}
				}
			}
		}
	}

	/**
	 * Get the file of this editor. Throws [IllegalStateException] if no file is available.
	 */
	fun requireFile(): File = checkNotNull(file)

	/**
	 * Update the file of this editor. This only updates the file reference of the editor and does
	 * not resets the content.
	 */
	fun updateFile(file: File) {
		val editor = _binding?.editor ?: return
		editor.file = file
		postRead(file)
	}

	fun releaseLanguage() {
		_binding?.editor?.setEditorLanguage(EmptyLanguage())
	}

	fun reloadLanguage() {
		if (_binding == null) return
		postRead(file ?: return)
	}

	/**
	 * Called when the editor has been selected and is visible to the user.
	 */
	fun onEditorSelected() {
		_binding?.editor?.onEditorSelected() ?: run {
			log.warn("onEditorSelected() called but no editor instance is available")
		}
	}

	/**
	 * Begins search mode and shows the [search layout][EditorSearchLayout].
	 */
	fun beginSearch() {
		if (_binding == null || _searchLayout == null) {
			log.warn(
				"Editor layout is null content=$binding, searchLayout=$searchLayout",
			)
			return
		}

		searchLayout.beginSearchMode()
	}

	/** Whether the find-in-file bar is in search mode. */
	val isSearchActive: Boolean
		get() = _searchLayout?.isSearchModeActive() == true

	/** Ends search mode and hides the find-in-file bar. */
	fun endSearch() {
		_searchLayout?.endSearchMode()
	}

	/** Whether the find-in-file bar's options popup is showing. */
	val isSearchOptionsShowing: Boolean
		get() = _searchLayout?.isOptionsPopupShowing == true

	/** Closes the find-in-file bar's options popup, leaving the bar open. */
	fun dismissSearchOptions() {
		_searchLayout?.dismissOptionsPopup()
	}

	/**
	 * Mark this files as saved. Even if it not saved.
	 */
	fun markAsSaved() {
		editor?.markUnmodified()
	}

	/**
	 * Saves the content of the editor to the editor's file.
	 *
	 * @return Whether the save operation was successfully completed or not. If this method returns `false`,
	 * it means that there was an error saving the file or the content of the file was not modified and
	 * hence the save operation was skipped.
	 */
	suspend fun save(): Boolean {
		val file = this.file ?: return false

		if (file.isArchive) return false

		if (!isModified && file.exists()) {
			log.info("File was not modified. Skipping save operation for file {}", file.name)
			return false
		}

		val text =
			_binding?.editor?.text ?: run {
				log.error("Failed to save file. Unable to retrieve the content of editor as it is null.")
				return false
			}

		withContext(Dispatchers.Main.immediate) {
			withEditingDisabled {
				lateinit var saved: ContentSnapshot
				withContext(readWriteContext) {
					// Do not call suspend functions in this scope
					// the writeTo function acquires lock to the Content object before writing and releases
					// the lock after writing
					// if there are any suspend function calls in between, the lock and unlock calls might not
					// be called on the same thread
					// One lock over both, so the snapshot is exactly what the file gets: a plugin can
					// still edit the text. It reads the whole text, so not on the main thread.
					ContentLockAccessor.lock(text, false)
					try {
						saved = text.snapshot()
						text.writeTo(file, this@CodeEditorView::updateReadWriteProgress)
					} finally {
						ContentLockAccessor.unlock(text, false)
					}
				}
				_binding?.editor?.markSaved(text, saved)
			}

			_binding?.rwProgress?.isVisible = false
		}

		try {
			notifySaved()
		} finally {
			onSaved()
			// Here, not from DocumentSaveEvent: the editor also posts that on every Enter, with nothing
			// written. The editor is unmodified by now, so a listener asking whether the file is modified
			// hears no; in finally, because notifySaved() throws once the tab is closed mid-save, though
			// the file is written. A failure here must not fail the save.
			runCatching { PluginWorkspaceEvents.getInstance().fileSaved(file) }
				.onFailure { log.error("Failed to report a save to plugins", it) }
		}

		return true
	}

	private fun updateReadWriteProgress(progress: Int) {
		val binding = this.binding
		runOnUiThread {
			if (binding.rwProgress.isVisible && (progress < 0 || progress >= 100)) {
				binding.rwProgress.isVisible = false
				return@runOnUiThread
			}

			if (!binding.rwProgress.isVisible) {
				binding.rwProgress.isVisible = true
			}

			binding.rwProgress.progress = progress
		}
	}

	private inline fun <R : Any?> withEditingDisabled(action: () -> R): R =
		try {
			_binding?.editor?.isEditable = false
			action()
		} finally {
			_binding?.editor?.isEditable = true
		}

	private fun readFileAndApplySelection(
		file: File,
		selection: Range,
	) {
		codeEditorScope.launch(Dispatchers.Main.immediate) {
			updateReadWriteProgress(0)

			if (file.isArchive) {
				val listing =
					withContext(readWriteContext) {
						generateArchiveListing(file)
					}
				initializeArchiveContent(listing, file)
				_binding?.rwProgress?.isVisible = false
			} else {
				try {
					withEditingDisabled {
						val content =
							withContext(readWriteContext) {
								selection.validate()
								file.readContent(this@CodeEditorView::updateReadWriteProgress)
							}

						initializeContent(content, file, selection)
					}
				} catch (err: IOException) {
					log.error("Failed to read file: {}", file, err)
					Sentry.captureException(err)
					showReadFailure()
					// Posted, never inline: a read that fails at once can resume inside the constructor,
					// before the caller has set the callback or added the tab.
					withContext(Dispatchers.Main) { onReadFailed() }
				}
				_binding?.rwProgress?.isVisible = false
			}
		}
	}

	/**
	 * Shows, in place of the text, that the file could not be read. The editor stays read-only and
	 * keeps no [file], so [save] can never write this message over the real file.
	 */
	private fun showReadFailure() {
		val ideEditor = _binding?.editor ?: return
		ideEditor.isEditable = false
		if (ideEditor.file != null) {
			// The file was renamed during the read, which gave the editor the new one.
			ideEditor.notifyClose()
			ideEditor.file = null
		}
		ideEditor.postInLifecycle {
			ideEditor.setText(context.getString(R.string.msg_invalid_incoming_file))
			markUnmodified()
			configureEditorIfNeeded()
		}
	}

	private fun initializeContent(
		content: Content,
		file: File,
		selection: Range,
	) {
		val ideEditor = binding.editor
		ideEditor.postInLifecycle {
			val args =
				Bundle().apply {
					putString(IEditor.KEY_FILE, file.absolutePath)
				}

			ideEditor.setText(content, args)

			// editor.setText(...) sets the modified flag to true
			// but in this case, file is read from disk and hence the contents are not modified at all
			// so the flag must be changed to unmodified
			// TODO: Find a better way to check content modification status
			markUnmodified()
			postRead(file)

			ideEditor.validateRange(selection)
			ideEditor.setSelection(selection)

			configureEditorIfNeeded()
		}
	}

	private fun initializeArchiveContent(
		listing: String,
		file: File,
	) {
		val ideEditor = binding.editor
		ideEditor.postInLifecycle {
			val args =
				Bundle().apply {
					putString(IEditor.KEY_FILE, file.absolutePath)
				}
			ideEditor.setText(Content(listing), args)
			markUnmodified()
			ideEditor.isEditable = false
			ideEditor.file = file
			configureEditorIfNeeded()
			(context as? Activity?)?.invalidateOptionsMenu()
		}
	}

	private fun generateArchiveListing(file: File): String {
		val builder = StringBuilder()
		val dateFormatter =
			java.time.format.DateTimeFormatter
				.ofPattern("yyyy-MM-dd HH:mm:ss")
		val zone = java.time.ZoneId.systemDefault()
		try {
			java.util.zip.ZipFile(file).use { zip ->
				val entries = zip.entries().toList()
				builder.appendLine("Archive:  ${file.name}")
				builder.appendLine("Length:   ${file.length()} bytes")
				builder.appendLine("Entries:  ${entries.size}")
				builder.appendLine()
				builder.appendLine(
					String.format(
						Locale.ROOT,
						"%-10s %-10s %-6s %-8s %-20s %s",
						"Length",
						"Compressed",
						"Method",
						"CRC-32",
						"Date & Time",
						"Name",
					),
				)
				builder.appendLine("-".repeat(90))

				var totalSize = 0L
				var totalCompressed = 0L

				for (entry in entries) {
					val sizeKnown = entry.size >= 0
					val compressedKnown = entry.compressedSize >= 0
					if (sizeKnown) totalSize += entry.size
					if (compressedKnown) totalCompressed += entry.compressedSize
					val method = if (entry.method == java.util.zip.ZipEntry.DEFLATED) "defl" else "stored"
					val crc = if (entry.crc >= 0) String.format("%08x", entry.crc) else "-"
					val sizeStr = if (sizeKnown) entry.size.toString() else "-"
					val compressedStr = if (compressedKnown) entry.compressedSize.toString() else "-"
					val time =
						if (entry.time > 0) {
							val instant = java.time.Instant.ofEpochMilli(entry.time)
							val dt = java.time.LocalDateTime.ofInstant(instant, zone)
							dt.format(dateFormatter)
						} else {
							"----"
						}
					builder.appendLine(
						String.format(
							Locale.ROOT,
							"%-10s %-10s %-6s %-8s %-20s %s",
							sizeStr,
							compressedStr,
							method,
							crc,
							time,
							entry.name,
						),
					)
				}

				builder.appendLine("-".repeat(90))
				val ratio =
					if (totalSize > 0) {
						"%.1f%%".format((1.0 - totalCompressed.toDouble() / totalSize) * 100)
					} else {
						"0.0%"
					}
				builder.appendLine(
					String.format(
						Locale.ROOT,
						"%-10d %-10d %-6s %s",
						totalSize,
						totalCompressed,
						ratio,
						"${entries.size} files",
					),
				)
			}
		} catch (e: Exception) {
			builder.clear()
			builder.appendLine("Failed to read archive: ${file.name}")
			builder.appendLine(e.message ?: "Unknown error")
		}
		return builder.toString()
	}

	private fun postRead(file: File) {
		binding.editor.setupLanguage(file)
		binding.editor.setLanguageServer(createLanguageServer(file))

		if (IDELanguageClientImpl.isInitialized()) {
			binding.editor.setLanguageClient(IDELanguageClientImpl.getInstance())
		}

		// File must be set only after setting the language server
		// This will make sure that textDocument/didOpen is sent
		binding.editor.file = file

		// do not pass this editor instance
		// symbol input must be updated for the current editor
		(context as? BaseEditorActivity?)?.refreshSymbolInput()
		(context as? Activity?)?.invalidateOptionsMenu()
	}

	private fun createLanguageServer(file: File): ILanguageServer? {
		if (!file.isFile) {
			return null
		}

		val serverID: String =
			when (file.extension) {
				"java" -> JavaLanguageServer.SERVER_ID
				"kt", "kts" -> KotlinLanguageServer.SERVER_ID
				"xml" -> XMLLanguageServer.SERVER_ID
				else -> PluginLanguageSupport.serverIdFor(file) ?: return null
			}

		return ILanguageServerRegistry.default.getServer(serverID)
	}

	private fun configureEditorIfNeeded() {
		onCustomFontPrefChanged()
		onFontSizePrefChanged()
		onFontLigaturesPrefChanged()
		onPrintingFlagsPrefChanged()
		onInputTypePrefChanged()
		onWordwrapPrefChanged()
		onMagnifierPrefChanged()
		onUseIcuPrefChanged()
		onDeleteEmptyLinesPrefChanged()
		onDeleteTabsPrefChanged()
		onStickyScrollEnabeldPrefChanged()
		onPinLineNumbersPrefChanged()
	}

	/**
	 * Re-applies display-related preferences (font size, typeface, flags) after a configuration change
	 * such as system font scale, so the editor activity can handle `fontScale` without being recreated.
	 */
	fun reapplyEditorDisplayPreferences() {
		if (_binding == null) return
		configureEditorIfNeeded()
	}

	private fun onMagnifierPrefChanged() {
		binding.editor.getComponent(Magnifier::class.java).isEnabled =
			EditorPreferences.useMagnifier
	}

	private fun onWordwrapPrefChanged() {
		val enabled = EditorPreferences.wordwrap
		binding.editor.isWordwrap = enabled
	}

	private fun onInputTypePrefChanged() {
		binding.editor.inputType = createInputTypeFlags()
	}

	private fun onPrintingFlagsPrefChanged() {
		var flags = 0
		if (EditorPreferences.drawLeadingWs) {
			flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_LEADING
		}
		if (EditorPreferences.drawTrailingWs) {
			flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_TRAILING
		}
		if (EditorPreferences.drawInnerWs) {
			flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_INNER
		}
		if (EditorPreferences.drawEmptyLineWs) {
			flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_FOR_EMPTY_LINE
		}
		if (EditorPreferences.drawLineBreak) {
			flags = flags or CodeEditor.FLAG_DRAW_LINE_SEPARATOR
		}
		binding.editor.nonPrintablePaintingFlags = flags
	}

	private fun onFontLigaturesPrefChanged() {
		val enabled = EditorPreferences.fontLigatures
		binding.editor.isLigatureEnabled = enabled
	}

	private fun onFontSizePrefChanged() {
		var textSize = EditorPreferences.fontSize
		if (textSize < MIN_FONT_SIZE || textSize > MAX_FONT_SIZE) {
			textSize = DEFAULT_FONT_SIZE
			EditorPreferences.fontSize = textSize
		}
		binding.editor.setTextSize(textSize)
	}

	private fun onUseIcuPrefChanged() {
		binding.editor.props.useICULibToSelectWords = EditorPreferences.useIcu
	}

	private fun onCustomFontPrefChanged() {
		val state = EditorPreferences.useCustomFont
		binding.editor.typefaceText = customOrJBMono(state)
		binding.editor.typefaceLineNumber = customOrJBMono(state)
	}

	private fun onDeleteEmptyLinesPrefChanged() {
		binding.editor.props.deleteEmptyLineFast = EditorPreferences.deleteEmptyLines
	}

	private fun onDeleteTabsPrefChanged() {
		binding.editor.props.deleteMultiSpaces =
			if (EditorPreferences.deleteTabsOnBackspace) -1 else 1
	}

	private fun onStickyScrollEnabeldPrefChanged() {
		binding.editor.props.stickyScroll = EditorPreferences.stickyScrollEnabled
	}

	private fun onPinLineNumbersPrefChanged() {
		binding.editor.setPinLineNumber(EditorPreferences.pinLineNumbers)
	}

	/**
	 * For internal use only!
	 *
	 *
	 * Marks this editor as unmodified. Used only when the activity is being destroyed.
	 */
	internal fun markUnmodified() {
		binding.editor.markUnmodified()
	}

	/**
	 * For internal use only!
	 *
	 *
	 * Marks this editor as modified.
	 */
	internal fun markModified() {
		binding.editor.markModified()
	}

	@Subscribe(threadMode = ThreadMode.MAIN)
	@Suppress("unused")
	fun onPreferenceChanged(event: PreferenceChangeEvent) {
		if (_binding == null) {
			return
		}

		when (event.key) {
			EditorPreferences.FONT_SIZE -> onFontSizePrefChanged()

			EditorPreferences.FONT_LIGATURES -> onFontLigaturesPrefChanged()

			EditorPreferences.FLAG_LINE_BREAK,
			EditorPreferences.FLAG_WS_INNER,
			EditorPreferences.FLAG_WS_EMPTY_LINE,
			EditorPreferences.FLAG_WS_LEADING,
			EditorPreferences.FLAG_WS_TRAILING,
			-> onPrintingFlagsPrefChanged()

			EditorPreferences.FLAG_PASSWORD -> onInputTypePrefChanged()

			EditorPreferences.WORD_WRAP -> onWordwrapPrefChanged()

			EditorPreferences.USE_MAGNIFER -> onMagnifierPrefChanged()

			EditorPreferences.USE_ICU -> onUseIcuPrefChanged()

			EditorPreferences.USE_CUSTOM_FONT -> onCustomFontPrefChanged()

			EditorPreferences.DELETE_EMPTY_LINES -> onDeleteEmptyLinesPrefChanged()

			EditorPreferences.DELETE_TABS_ON_BACKSPACE -> onDeleteTabsPrefChanged()

			EditorPreferences.STICKY_SCROLL_ENABLED -> onStickyScrollEnabeldPrefChanged()

			EditorPreferences.PIN_LINE_NUMBERS -> onPinLineNumbersPrefChanged()
		}
	}

	/**
	 * Notifies the editor that its content has been saved.
	 */
	private fun notifySaved() {
		binding.editor.dispatchDocumentSaveEvent()
	}

	override fun onAttachedToWindow() {
		super.onAttachedToWindow()
		if (!EventBus.getDefault().isRegistered(this)) {
			EventBus.getDefault().register(this)
		}
	}

	override fun onDetachedFromWindow() {
		super.onDetachedFromWindow()
		if (EventBus.getDefault().isRegistered(this)) EventBus.getDefault().unregister(this)
	}

	override fun close() {
		// Cancel first so a load still in codeEditorScope cannot reopen the document after the close.
		codeEditorScope.cancelIfActive("Cancellation was requested")
		_binding?.editor?.notifyClose()
		release()
	}

	/**
	 * Drops what ties this editor to the activity, for a recreate that reopens the same file in a new
	 * editor. Unlike [close] it does not tell the language server the file closed: that event can land
	 * after the reopen. Callers must not release while a save may still be writing through
	 * [readWriteContext].
	 */
	fun release() {
		codeEditorScope.cancelIfActive("Cancellation was requested")
		if (EventBus.getDefault().isRegistered(this)) EventBus.getDefault().unregister(this)
		debugClient.breakpoints.removeListener(this)
		_binding?.editor?.release()
		readWriteContext.use { }
	}

	private fun changeFontSizeBy(delta: Float) {
		val current = EditorPreferences.fontSize
		val newSize = computeNewEditorFontSize(current, delta)
		if (newSize == current) return
		binding.editor.setTextSize(newSize)
		EditorPreferences.fontSize = newSize
	}
}

internal fun computeNewEditorFontSize(
	current: Float,
	delta: Float,
): Float {
	val base =
		if (current < MIN_FONT_SIZE || current > MAX_FONT_SIZE) {
			DEFAULT_FONT_SIZE
		} else {
			current
		}

	val candidate = base + delta
	return candidate.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)
}
