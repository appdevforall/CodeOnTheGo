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

package org.appdevforall.codeonthego.editor.ui

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.ScrollEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.util.IntPair
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorRenderer
import io.github.rosemoe.sora.widget.EditorSearcher
import io.github.rosemoe.sora.widget.IDEEditorSearcher
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion
import io.github.rosemoe.sora.widget.component.EditorBuiltinComponent
import io.github.rosemoe.sora.widget.component.EditorTextActionWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.editor.R
import org.appdevforall.codeonthego.editor.R.string
import org.appdevforall.codeonthego.editor.adapters.CompletionListAdapter
import org.appdevforall.codeonthego.editor.api.IEditor
import org.appdevforall.codeonthego.editor.api.ILspEditor
import org.appdevforall.codeonthego.editor.events.FileUpdateEvent
import org.appdevforall.codeonthego.editor.events.LanguageUpdateEvent
import org.appdevforall.codeonthego.editor.language.IDELanguage
import org.appdevforall.codeonthego.editor.language.cpp.CppLanguage
import org.appdevforall.codeonthego.editor.language.groovy.GroovyLanguage
import org.appdevforall.codeonthego.editor.language.treesitter.TreeSitterLanguage
import org.appdevforall.codeonthego.editor.language.treesitter.TreeSitterLanguageProvider
import org.appdevforall.codeonthego.editor.processing.ProcessContext
import org.appdevforall.codeonthego.editor.processing.TextProcessorEngine
import org.appdevforall.codeonthego.editor.schemes.IDEColorScheme
import org.appdevforall.codeonthego.editor.schemes.IDEColorSchemeProvider
import org.appdevforall.codeonthego.editor.snippets.AbstractSnippetVariableResolver
import org.appdevforall.codeonthego.editor.snippets.FileVariableResolver
import org.appdevforall.codeonthego.editor.snippets.WorkspaceVariableResolver
import org.appdevforall.codeonthego.editor.utils.ContentSnapshot
import org.appdevforall.codeonthego.editor.utils.EditorAccessibilitySegments
import org.appdevforall.codeonthego.editor.utils.getOperatorRangeAt
import org.appdevforall.codeonthego.editor.utils.snapshot
import org.appdevforall.codeonthego.eventbus.events.editor.ChangeType
import org.appdevforall.codeonthego.eventbus.events.editor.ColorSchemeInvalidatedEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSaveEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSelectedEvent
import org.appdevforall.codeonthego.flashbar.Flashbar
import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.api.ILanguageServer
import org.appdevforall.codeonthego.lsp.java.utils.CancelChecker
import org.appdevforall.codeonthego.lsp.models.Command
import org.appdevforall.codeonthego.lsp.models.DefinitionParams
import org.appdevforall.codeonthego.lsp.models.DefinitionResult
import org.appdevforall.codeonthego.lsp.models.ExpandSelectionParams
import org.appdevforall.codeonthego.lsp.models.ReferenceParams
import org.appdevforall.codeonthego.lsp.models.ReferenceResult
import org.appdevforall.codeonthego.lsp.models.ShowDocumentParams
import org.appdevforall.codeonthego.lsp.models.SignatureHelp
import org.appdevforall.codeonthego.lsp.models.SignatureHelpParams
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.preferences.internal.EditorPreferences
import org.appdevforall.codeonthego.progress.ICancelChecker
import org.appdevforall.codeonthego.syntax.colorschemes.DynamicColorScheme
import org.appdevforall.codeonthego.syntax.colorschemes.SchemeAndroidIDE
import org.appdevforall.codeonthego.tasks.JobCancelChecker
import org.appdevforall.codeonthego.tasks.cancelIfActive
import org.appdevforall.codeonthego.tasks.doAsyncWithProgress
import org.appdevforall.codeonthego.utils.BasicBuildInfo
import org.appdevforall.codeonthego.utils.DocumentUtils
import org.appdevforall.codeonthego.utils.FileUtils
import org.appdevforall.codeonthego.utils.dpToPx
import org.appdevforall.codeonthego.utils.flashError
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

fun interface OnEditorLongPressListener {
	fun onLongPress(event: MotionEvent)
}

/**
 * [CodeEditor] implementation for the IDE.
 *
 * @author Akash Yadav
 */
open class IDEEditor
	@JvmOverloads
	constructor(
		context: Context,
		attrs: AttributeSet? = null,
		defStyleAttr: Int = 0,
		defStyleRes: Int = 0,
		private val editorFeatures: EditorFeatures = EditorFeatures(),
	) : CodeEditor(context, attrs, defStyleAttr, defStyleRes),
		IEditor by editorFeatures,
		ILspEditor {
		// A flag to track when a long press has occurred within a single touch gesture.
		private var mLongPressHandled = false

		@Suppress("PropertyName")
		internal var _file: File? = null

		private var actionsMenu: EditorActionsMenu? = null
		private var _signatureHelpWindow: SignatureHelpWindow? = null
		private var _diagnosticWindow: DiagnosticWindow? = null

		/**
		 * [documentChangeMutex] only serialises change dispatches against each other; the resets in
		 * [release] and [dispatchDocumentOpenEvent] run outside it, so a reset can race an in-flight
		 * [dispatchDocumentChangeEvent]'s `incrementAndGet()` and stamp a low version right after a
		 * newly-opened file's counter is zeroed. This is tolerated: it is bounded (self-heals on the
		 * next edit) and distinct from the same-document backwards-version bug this ticket fixes,
		 * which `ActiveDocument.update` now guards regardless of how `fileVersion` got there.
		 */
		private val fileVersion = AtomicInteger(0)
		private val documentChangeMutex = Mutex()
		internal var isModified = false

		// The content the last time the file was loaded or saved. Used to detect when edits
		// (e.g. undoing every change) return the content to its saved state, so the modified
		// indicator can be cleared.
		private var savedText: ContentSnapshot? = null

		private val selectionChangeHandler = Handler(Looper.getMainLooper())
		private var selectionChangeRunner: Runnable? =
			Runnable {
				val languageClient = languageClient ?: return@Runnable
				val cursor = this.cursor ?: return@Runnable

				if (cursor.isSelected || _signatureHelpWindow?.isShowing == true) {
					return@Runnable
				}

				diagnosticWindow.showDiagnostic(
					languageClient.getDiagnosticAt(file, cursor.leftLine, cursor.leftColumn),
				)
			}

		/**
		 * The [CoroutineScope] for the editor.
		 *
		 * All the jobs in this scope are cancelled when the editor is released.
		 */
		val editorScope = CoroutineScope(Dispatchers.Default + CoroutineName("IDEEditor"))

		var isReadOnlyContext = false
		protected val eventDispatcher = EditorEventDispatcher()

		private var setupTsLanguageJob: Job? = null
		private var sigHelpCancelChecker: ICancelChecker? = null

		private var _includeDebugInfoOnCopy = false
		var includeDebugInfoOnCopy: Boolean
			get() = _includeDebugInfoOnCopy
			set(value) {
				_includeDebugInfoOnCopy = value
			}

		var languageServer: ILanguageServer? = null
			private set

		var languageClient: ILanguageClient? = null
			private set

		/**
		 * Whether the cursor position change animation is enabled for the editor.
		 */
		var isEnsurePosAnimEnabled = true

		/** Returns how many pixels at the bottom of this editor are behind another view. Null if none can be. */
		var coveredHeight: (() -> Int)? = null

		/**
		 * The text searcher for the editor.
		 */
		lateinit var searcher: IDEEditorSearcher

		/**
		 * The signature help window for the editor.
		 */
		val signatureHelpWindow: SignatureHelpWindow
			get() {
				return _signatureHelpWindow ?: SignatureHelpWindow(this).also {
					_signatureHelpWindow = it
				}
			}

		/**
		 * The diagnostic window for the editor.
		 */
		val diagnosticWindow: DiagnosticWindow
			get() {
				return _diagnosticWindow ?: DiagnosticWindow(this).also { _diagnosticWindow = it }
			}

		val isReadyToAppend: Boolean
			get() = !isReleased && isAttachedToWindow && isLaidOut && width > 0

		companion object {
			private const val TAG = "TrackpadScrollDebug"
			private const val SELECTION_CHANGE_DELAY = 500L
			private const val LARGE_FILE_LINE_THRESHOLD = 10000
			internal val log = LoggerFactory.getLogger(IDEEditor::class.java)

			/**
			 * Create input type flags for the editor.
			 */
			fun createInputTypeFlags(): Int {
				var flags =
					EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
				if (EditorPreferences.visiblePasswordFlag) {
					flags = flags or EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
				}
				return flags
			}
		}

		init {
			context.theme
				.obtainStyledAttributes(
					attrs,
					R.styleable.IDEEditor,
					0,
					0,
				).apply {
					try {
						// Get the boolean value for 'isReadOnlyContext', defaulting to 'false'.
						// The value is assigned to your existing 'isOutputParent' property.
						isReadOnlyContext = getBoolean(R.styleable.IDEEditor_isReadOnlyContext, false)
					} finally {
						// Always recycle the TypedArray to free up resources.
						recycle()
					}
				}
			run {
				editorFeatures.editor = this
				eventDispatcher.editor = this
				eventDispatcher.init(editorScope)
				initEditor()
			}
		}

		/**
		 * Set the file for this editor.
		 */
		fun setFile(file: File?) {
			if (isReleased) {
				return
			}

			this._file = file
			dispatchEvent(FileUpdateEvent(file, this))

			file?.also {
				dispatchDocumentOpenEvent()
			}
		}

		/**
		 * Suspends the current coroutine until the editor has valid dimensions (`width > 0`).
		 *
		 * This is a **reactive** alternative to busy-waiting or `postDelayed`. It ensures that
		 * no text insertion is attempted before the editor's internal layout engine is ready,
		 * preventing the `ArrayIndexOutOfBoundsException`.
		 *
		 * @param onForceVisible A callback invoked immediately if the view is not ready.
		 * Used to set the view to `VISIBLE` and trigger the layout pass.
		 */
		suspend fun awaitLayout(onForceVisible: () -> Unit) {
			if (isReadyToAppend) return

			withContext(Dispatchers.Main) {
				onForceVisible()
			}

			return suspendCancellableCoroutine { continuation ->
				val listener =
					object : OnLayoutChangeListener {
						override fun onLayoutChange(
							v: View?,
							left: Int,
							top: Int,
							right: Int,
							bottom: Int,
							oldLeft: Int,
							oldTop: Int,
							oldRight: Int,
							oldBottom: Int,
						) {
							if ((v?.width ?: 0) > 0) {
								v?.removeOnLayoutChangeListener(this)
								if (continuation.isActive) {
									continuation.resume(Unit)
								}
							}
						}
					}

				addOnLayoutChangeListener(listener)

				continuation.invokeOnCancellation {
					removeOnLayoutChangeListener(listener)
				}
			}
		}

		/**
		 * Appends a block of text to the editor safely.
		 *
		 * It performs a final check on [isReadyToAppend] and wraps the underlying append operation
		 * in [runCatching]. This prevents the app from crashing if the editor's internal layout
		 * calculation fails during the insertion.
		 */
		fun appendBatch(text: String): Boolean {
			if (!isReadyToAppend) return false
			return try {
				append(text)
				true
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				log.warn("Failed to append batch to editor", e)
				false
			}
		}

		override fun setLanguageServer(server: ILanguageServer?) {
			if (isReleased) {
				return
			}
			this.languageServer = server
			server?.also {
				this.languageClient = it.client
				snippetController.apply {
					fileVariableResolver = FileVariableResolver(this@IDEEditor)
					workspaceVariableResolver = WorkspaceVariableResolver()
				}
			}
		}

		override fun setLanguageClient(client: ILanguageClient?) {
			if (isReleased) {
				return
			}
			this.languageClient = client
		}

		override fun executeCommand(command: Command?) {
			if (isReleased) {
				return
			}
			if (command == null) {
				log.warn("Cannot execute command in editor. Command is null.")
				return
			}

			log.info("Executing command '${command.title}' for completion item.")
			when (command.command) {
				Command.TRIGGER_COMPLETION -> {
					val completion = getComponent(EditorAutoCompletion::class.java)
					completion.requireCompletion()
				}

				Command.TRIGGER_PARAMETER_HINTS -> {
					signatureHelp()
				}

				Command.FORMAT_CODE -> {
					formatCodeAsync()
				}
			}
		}

		override fun signatureHelp() {
			if (isReleased) {
				return
			}
			val languageServer = this.languageServer ?: return
			val file = this.file ?: return

			this.languageClient ?: return

			sigHelpCancelChecker?.also { it.cancel() }

			val cancelChecker =
				JobCancelChecker().also {
					this.sigHelpCancelChecker = it
				}

			editorScope
				.launch(Dispatchers.Default) {
					cancelChecker.job = coroutineContext[Job]

					val help =
						safeGet("signature help request") {
							val params =
								SignatureHelpParams(file.toPath(), cursorLSPPosition, cancelChecker)
							languageServer.signatureHelp(params)
						}

					withContext(Dispatchers.Main) {
						showSignatureHelp(help)
					}
				}.logError("signature help request")
		}

		override fun showSignatureHelp(help: SignatureHelp?) {
			if (isReleased) {
				return
			}
			signatureHelpWindow.setupAndDisplay(help)
		}

		override fun findDefinition() {
			if (isReleased) {
				return
			}
			val languageServer = this.languageServer ?: return
			val file = file ?: return

			launchCancellableAsyncWithProgress(string.msg_finding_definition) { _, cancelChecker ->
				val result =
					safeGet("definition request") {
						val params = DefinitionParams(file.toPath(), cursorLSPPosition, cancelChecker)
						languageServer.findDefinition(params)
					}

				onFindDefinitionResult(result)
			}?.logError("definition request")
		}

		override fun findReferences() {
			if (isReleased) {
				return
			}
			val languageServer = this.languageServer ?: return
			val file = file ?: return

			launchCancellableAsyncWithProgress(string.msg_finding_references) { _, cancelChecker ->
				val result =
					safeGet("references request") {
						val params =
							ReferenceParams(file.toPath(), cursorLSPPosition, true, cancelChecker)
						languageServer.findReferences(params)
					}

				onFindReferencesResult(result)
			}?.logError("references request")
		}

		override fun expandSelection() {
			if (isReleased) {
				return
			}
			val languageServer = this.languageServer ?: return
			val file = file ?: return

			launchCancellableAsyncWithProgress(string.please_wait) { _, _ ->
				val initialRange = cursorLSPRange
				val result =
					safeGet("expand selection request") {
						val params = ExpandSelectionParams(file.toPath(), initialRange)
						languageServer.expandSelection(params)
					} ?: initialRange

				withContext(Dispatchers.Main) {
					setSelection(result)
				}
			}?.logError("expand selection request")
		}

		/** Whether the diagnostic, signature help, actions menu or completion popup is showing. */
		val isShowingPopupWindow: Boolean
			get() =
				_diagnosticWindow?.isShowing == true ||
					_signatureHelpWindow?.isShowing == true ||
					actionsMenu?.isShowing == true ||
					getComponent(EditorAutoCompletion::class.java).isShowing

		override fun ensureWindowsDismissed() {
			if (_diagnosticWindow?.isShowing == true) {
				_diagnosticWindow?.dismiss()
			}

			if (_signatureHelpWindow?.isShowing == true) {
				_signatureHelpWindow?.dismiss()
			}

			if (actionsMenu?.isShowing == true) {
				actionsMenu?.dismiss()
			}

			// Dismiss autocomplete window if showing
			val completion = getComponent(EditorAutoCompletion::class.java)
			if (completion.isShowing) {
				completion.hide()
			}
		}

		fun dismissPopupWindows() {
			if (_diagnosticWindow?.isShowing == true) {
				_diagnosticWindow?.dismiss()
			}

			if (_signatureHelpWindow?.isShowing == true) {
				_signatureHelpWindow?.dismiss()
			}

			if (actionsMenu?.isShowing == true) {
				actionsMenu?.dismiss()
			}
		}

		// not overridable!
		final override fun <T : EditorBuiltinComponent?> replaceComponent(
			clazz: Class<T>,
			replacement: T & Any,
		) {
			super.replaceComponent(clazz, replacement)
		}

		// not overridable
		final override fun <T : EditorBuiltinComponent?> getComponent(clazz: Class<T>): T & Any = super.getComponent(clazz)

		override fun release() {
			ensureWindowsDismissed()

			if (isReleased) {
				return
			}

			super.release()

			snippetController.apply {
				(fileVariableResolver as? AbstractSnippetVariableResolver?)?.close()
				(workspaceVariableResolver as? AbstractSnippetVariableResolver?)?.close()

				fileVariableResolver = null
				workspaceVariableResolver = null
			}

			actionsMenu?.destroy()

			actionsMenu = null
			_signatureHelpWindow = null
			_diagnosticWindow = null

			languageServer = null
			languageClient = null

			_file = null
			fileVersion.set(0)
			markUnmodified()

			editorFeatures.editor = null
			eventDispatcher.editor = null

			eventDispatcher.destroy()

			selectionChangeRunner?.also { selectionChangeHandler.removeCallbacks(it) }
			selectionChangeRunner = null

			lastHoverX = Float.NaN
			lastHoverY = Float.NaN
			lastExploredLine = -1

			if (EventBus.getDefault().isRegistered(this)) {
				EventBus.getDefault().unregister(this)
			}

			setupTsLanguageJob?.cancel("Editor is releasing resources.")

			if (editorScope.isActive) {
				editorScope.cancelIfActive("Editor is releasing resources.")
			}
		}

		override fun getSearcher(): EditorSearcher = this.searcher

		/**
		 * Disables IME text extraction for large files (exceeding [LARGE_FILE_LINE_THRESHOLD] lines) to prevent massive
		 * IPC (Binder) payloads, fixing "oneway spamming" errors and UI lag during typing.
		 */
		override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
			val connection = super.onCreateInputConnection(outAttrs)

			if (this.lineCount > LARGE_FILE_LINE_THRESHOLD) {
				outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_EXTRACT_UI
			}

			return connection
		}

		override fun getExtraArguments(): Bundle =
			super.getExtraArguments().apply {
				putString(IEditor.KEY_FILE, file?.absolutePath)
			}

		override fun ensurePositionVisible(
			line: Int,
			column: Int,
			noAnimation: Boolean,
		) {
			val skipAnimation = !isEnsurePosAnimEnabled || noAnimation
			super.ensurePositionVisible(line, column, skipAnimation)
			scrollAboveCover(line, column, skipAnimation)
		}

		override fun onSizeChanged(
			w: Int,
			h: Int,
			oldWidth: Int,
			oldHeight: Int,
		) {
			super.onSizeChanged(w, h, oldWidth, oldHeight)
			// The keyboard has opened. The bottom panel is laid out after this editor, so its position counts later.
			if (h < oldHeight && coveredHeight != null) post { cursor?.let { uncoverLine(it.rightLine) } }
		}

		/** Scrolls [line] above the view that has just covered it. Does nothing if it was not in view. */
		fun uncoverLine(line: Int) {
			if (isReleased || line >= lineCount) return
			val rowTop = layout.getCharLayoutOffset(line, 0)[0] - rowHeight
			if (rowTop < targetOffsetY + height) scrollAboveCover(line, 0, skipAnimation = false)
		}

		/** The superclass counts with the full height, so the position can still be behind [coveredHeight]. */
		private fun scrollAboveCover(
			line: Int,
			column: Int,
			skipAnimation: Boolean,
		) {
			val covered = coveredHeight?.invoke() ?: return
			val visible = height - covered
			// The superclass keeps this much above the position, so aiming lower would undo its scroll.
			val topHeight = rowHeight * if (props.stickyScroll) props.stickyScrollMaxLines else 2
			if (covered <= 0 || visible < topHeight) return

			val rowBottom = layout.getCharLayoutOffset(line, column)[0].toInt()
			if (rowBottom <= targetOffsetY + visible) return
			val targetX = if (scroller.isFinished) offsetX else scroller.finalX

			// By default the text can scroll up by half of the height. The last lines may need more.
			val extraSpace = ((covered + rowHeight) / height.toFloat()).coerceAtMost(1f)
			if (verticalExtraSpaceFactor < extraSpace) verticalExtraSpaceFactor = extraSpace

			val targetY = (rowBottom - (visible - rowHeight).coerceAtLeast(topHeight)).coerceIn(0, scrollMaxY)
			scroller.forceFinished(true)
			dispatchEvent(ScrollEvent(this, offsetX, offsetY, targetX, targetY, ScrollEvent.CAUSE_MAKE_POSITION_VISIBLE))
			scroller.startScroll(offsetX, offsetY, targetX - offsetX, targetY - offsetY)
			if (skipAnimation) scroller.abortAnimation()
			invalidate()
		}

		/** Where the editor ends up when the scroll that is running has finished. */
		private val targetOffsetY: Int
			get() = if (scroller.isFinished) offsetY else scroller.finalY

		override fun getTabWidth(): Int = EditorPreferences.tabSize

		override fun beginSearchMode(): Unit =
			throw UnsupportedOperationException(
				"Search ActionMode is not supported. Use CodeEditorView.beginSearch() instead.",
			)

		override fun onFocusChanged(
			gainFocus: Boolean,
			direction: Int,
			previouslyFocusedRect: Rect?,
		) {
			super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
			if (!gainFocus) {
				ensureWindowsDismissed()
			}
		}

		// region Accessibility (screen reader) cursor synchronization
		//
		// The base CodeEditor exposes its whole content to accessibility services as a single
		// editable node, but does not advertise text-movement granularities, ACTION_SET_SELECTION
		// or the granularity actions. As a result TalkBack cannot keep the real text cursor in sync
		// with the reading position: navigating or double-tapping placed the cursor in the wrong
		// location and typing landed on the wrong line. The overrides below make the editor behave
		// like a standard EditText for screen readers.

		private val accessibilityManager: AccessibilityManager? by lazy {
			context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
		}

		// Last touch-exploration (hover) position, in view coordinates, used to place the cursor
		// where the user double-taps under TalkBack. NaN means "no recent exploration".
		private var lastHoverX = Float.NaN
		private var lastHoverY = Float.NaN
		private var lastExploredLine = -1

		private val isTouchExplorationEnabled: Boolean
			get() = accessibilityManager?.isTouchExplorationEnabled == true

		override fun getAccessibilityClassName(): CharSequence =
			// Only advertise EditText semantics in the same states createAccessibilityNodeInfo()
			// does, so a read-only or released editor is not announced as an "Edit box".
			if (!isReleased && isEnabled && editable) {
				EditText::class.java.name
			} else {
				super.getAccessibilityClassName()
			}

		override fun createAccessibilityNodeInfo(): AccessibilityNodeInfo? {
			val info = super.createAccessibilityNodeInfo() ?: return null
			if (!isReleased && isEnabled && editable) {
				// Report as an EditText so TalkBack engages its text-editing affordances and keeps
				// the caret in sync with granular navigation.
				info.className = EditText::class.java.name
				info.isClickable = true
				info.movementGranularities = EditorAccessibilitySegments.SUPPORTED_GRANULARITIES
				info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
				info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
				info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_NEXT_AT_MOVEMENT_GRANULARITY)
				info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY)
			}
			return info
		}

		override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
			super.onInitializeAccessibilityNodeInfo(info)
			if (!isReleased && isEnabled && editable) {
				info.className = EditText::class.java.name
				info.isClickable = true
				info.movementGranularities = EditorAccessibilitySegments.SUPPORTED_GRANULARITIES
				info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
				info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
				info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_NEXT_AT_MOVEMENT_GRANULARITY)
				info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY)
			}
		}

		override fun dispatchHoverEvent(event: MotionEvent): Boolean {
			if (!isTouchExplorationEnabled || isReleased) {
				return super.dispatchHoverEvent(event)
			}

			when (event.actionMasked) {
				MotionEvent.ACTION_HOVER_ENTER,
				MotionEvent.ACTION_HOVER_MOVE,
				-> {
					val x = event.x.coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
					val y = event.y.coerceIn(0f, (height - 1).coerceAtLeast(0).toFloat())
					lastHoverX = x
					lastHoverY = y
					handleHoverExploration(x, y)
					return true
				}

				MotionEvent.ACTION_HOVER_EXIT -> {
					// Reset the explored line tracker, but keep lastHoverX and lastHoverY intact
					// so an ensuing ACTION_CLICK places the caret where the user explored.
					lastExploredLine = -1
					return true
				}
			}
			return super.dispatchHoverEvent(event)
		}

		private fun handleHoverExploration(
			x: Float,
			y: Float,
		) {
			if (isReleased) return
			val currentText = text
			val count = currentText.lineCount
			if (count <= 0) return

			val packed = getPointPositionOnScreen(x, y)
			val line = IntPair.getFirst(packed).coerceIn(0, count - 1)
			if (line != lastExploredLine) {
				lastExploredLine = line
				val lineContent = currentText.getLine(line).toString().trimEnd('\r', '\n')
				val announcement =
					if (lineContent.isBlank()) {
						"Line ${line + 1}"
					} else {
						"Line ${line + 1}: $lineContent"
					}
				// Deprecated in API 36 for live regions and pane titles, which describe a view's state, not
				// a one-off readout of the line under the finger.
				@Suppress("DEPRECATION")
				announceForAccessibility(announcement)
			}
		}

		override fun performAccessibilityAction(
			action: Int,
			arguments: Bundle?,
		): Boolean {
			when (action) {
				AccessibilityNodeInfo.ACTION_SET_SELECTION -> {
					if (handleAccessibilitySetSelection(arguments)) return true
				}

				AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY -> {
					if (handleAccessibilityGranularityMove(action, arguments, forward = true)) return true
				}

				AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY -> {
					if (handleAccessibilityGranularityMove(action, arguments, forward = false)) return true
				}

				AccessibilityNodeInfo.ACTION_CLICK -> {
					if (handleAccessibilityClick()) return true
				}
			}
			return super.performAccessibilityAction(action, arguments)
		}

		/**
		 * Places the caret where the user last explored by touch or tapped. This makes a TalkBack
		 * double-tap on a word or line move the real text cursor to that spot and announce feedback.
		 */
		private fun handleAccessibilityClick(): Boolean {
			if (isReleased || !isEnabled) return false

			val currentText = text
			val count = currentText.lineCount
			if (count <= 0) return false

			val (targetLine, targetCol) =
				if (!lastHoverX.isNaN() && !lastHoverY.isNaN()) {
					val packed = getPointPositionOnScreen(lastHoverX, lastHoverY)
					val line = IntPair.getFirst(packed).coerceIn(0, count - 1)
					val maxCol = currentText.getColumnCount(line)
					val col = IntPair.getSecond(packed).coerceIn(0, maxCol)
					line to col
				} else {
					val cur = cursor
					if (cur != null) {
						cur.leftLine to cur.leftColumn
					} else {
						0 to 0
					}
				}

			return try {
				if (!isFocused) requestFocus()
				setSelection(targetLine, targetCol, true, SelectionChangeEvent.CAUSE_TAP)
				ensurePositionVisible(targetLine, targetCol)
				if (editable) {
					showSoftInput()
				}
				sendClickAccessibilityEvent()
				performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
				true
			} catch (e: IndexOutOfBoundsException) {
				log.error("Error placing cursor from accessibility click", e)
				false
			} catch (e: IllegalArgumentException) {
				log.error("Error placing cursor from accessibility click", e)
				false
			}
		}

		/** Handles [AccessibilityNodeInfo.ACTION_SET_SELECTION] using absolute character indices. */
		private fun handleAccessibilitySetSelection(arguments: Bundle?): Boolean {
			if (isReleased || !isEnabled || arguments == null) return false
			if (!arguments.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT) ||
				!arguments.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT)
			) {
				return false
			}
			val content = text
			val length = content.length
			val start = arguments.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT)
			val end = arguments.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT)
			if (start < 0 || end < 0 || start > length || end > length) return false
			return applySelectionFromIndices(start, end)
		}

		/**
		 * Handles the move-by-granularity actions. Moves the real text cursor to the next/previous
		 * character, word or line and reports the traversed segment so the screen reader reads it,
		 * mirroring [EditText] behaviour.
		 */
		private fun handleAccessibilityGranularityMove(
			action: Int,
			arguments: Bundle?,
			forward: Boolean,
		): Boolean {
			if (isReleased || !isEnabled || arguments == null) return false
			val granularity =
				arguments.getInt(
					AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT,
				)
			val extendSelection =
				arguments.getBoolean(
					AccessibilityNodeInfo.ACTION_ARGUMENT_EXTEND_SELECTION_BOOLEAN,
					false,
				)
			val content = text
			val cur = cursor ?: return false
			val selStart = cur.left
			val selEnd = cur.right

			val fromIndex = if (forward) selEnd else selStart
			val segment =
				if (forward) {
					EditorAccessibilitySegments.following(content, granularity, fromIndex)
				} else {
					EditorAccessibilitySegments.preceding(content, granularity, fromIndex)
				} ?: return false

			val segStart = segment[0]
			val segEnd = segment[1]
			val newCaret = if (forward) segEnd else segStart

			val applied =
				if (extendSelection) {
					val anchor = if (forward) selStart else selEnd
					applySelectionFromIndices(minOf(anchor, newCaret), maxOf(anchor, newCaret))
				} else {
					applySelectionFromIndices(newCaret, newCaret)
				}
			if (!applied) return false

			sendTextTraversedEvent(segStart, segEnd, action, granularity)
			return true
		}

		/** Converts absolute char indices to (line, column) positions and moves the selection. */
		private fun applySelectionFromIndices(
			start: Int,
			end: Int,
		): Boolean {
			val content = text
			return try {
				val indexer = content.indexer
				val startPos = indexer.getCharPosition(start)
				if (start == end) {
					setSelection(startPos.line, startPos.column)
				} else {
					val endPos = indexer.getCharPosition(end)
					setSelectionRegion(startPos.line, startPos.column, endPos.line, endPos.column)
				}
				true
			} catch (e: IndexOutOfBoundsException) {
				log.error("Error applying accessibility selection [$start, $end]", e)
				false
			} catch (e: IllegalArgumentException) {
				log.error("Error applying accessibility selection [$start, $end]", e)
				false
			}
		}

		private fun obtainAccessibilityEvent(eventType: Int): AccessibilityEvent =
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
				AccessibilityEvent(eventType)
			} else {
				@Suppress("DEPRECATION")
				AccessibilityEvent.obtain(eventType)
			}

		/**
		 * Emits a [AccessibilityEvent.TYPE_VIEW_CLICKED] event so accessibility services receive
		 * click notifications regardless of view attachment state in unit tests.
		 */
		private fun sendClickAccessibilityEvent() {
			val manager = accessibilityManager ?: return
			if (!manager.isEnabled) return
			val event = obtainAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED)
			onInitializeAccessibilityEvent(event)
			if (parent != null) {
				sendAccessibilityEventUnchecked(event)
			} else {
				manager.sendAccessibilityEvent(event)
			}
		}

		/**
		 * Emits a [AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY] event so the
		 * screen reader announces the character/word/line the caret just traversed.
		 */
		private fun sendTextTraversedEvent(
			fromIndex: Int,
			toIndex: Int,
			action: Int,
			granularity: Int,
		) {
			val manager = accessibilityManager ?: return
			if (!manager.isEnabled) return
			val event =
				obtainAccessibilityEvent(
					AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY,
				)
			onInitializeAccessibilityEvent(event)
			event.className = EditText::class.java.name
			event.fromIndex = fromIndex
			event.toIndex = toIndex
			event.action = action
			event.movementGranularity = granularity
			// The reader substrings [fromIndex, toIndex] out of the event text.
			event.text.add(text.toString())
			sendAccessibilityEventUnchecked(event)
		}

		/**
		 * Emits a [AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED] event so the screen reader
		 * tracks the caret/selection as it moves — required for reliable movement-by-granularity
		 * navigation (lines/paragraphs in particular) and to mirror standard [EditText] behaviour.
		 * Called on every selection change; cheap no-op when no accessibility service is running.
		 */
		fun sendSelectionChangedAccessibilityEvent() {
			val manager = accessibilityManager ?: return
			if (!manager.isEnabled) return
			val cur = cursor ?: return
			val event = obtainAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED)
			onInitializeAccessibilityEvent(event)
			event.className = EditText::class.java.name
			val content = text.toString()
			event.fromIndex = cur.left
			event.toIndex = cur.right
			event.itemCount = content.length
			event.text.add(content)
			sendAccessibilityEventUnchecked(event)
		}

		/**
		 * Emits a [AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED] event so the screen reader announces
		 * inserted and deleted characters, like a standard [EditText]. TalkBack reconstructs the
		 * change from [AccessibilityEvent.getFromIndex], added/removed counts, the current text and
		 * [AccessibilityEvent.getBeforeText]. Cheap no-op when no accessibility service is running.
		 */
		fun sendTextChangedAccessibilityEvent(changeEvent: ContentChangeEvent) {
			val manager = accessibilityManager ?: return
			if (!manager.isEnabled) return
			val current = text.toString()
			val length = current.length
			val fromIndex = changeEvent.changeStart.index.coerceIn(0, length)
			val changed = changeEvent.changedText
			val changedLen = changed.length

			val event = obtainAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)
			onInitializeAccessibilityEvent(event)
			event.className = EditText::class.java.name
			event.fromIndex = fromIndex
			when (changeEvent.action) {
				ContentChangeEvent.ACTION_INSERT -> {
					event.addedCount = changedLen
					event.removedCount = 0
					// beforeText = current text with the just-inserted range removed.
					val insertEnd = (fromIndex + changedLen).coerceIn(0, length)
					event.beforeText = current.substring(0, fromIndex) + current.substring(insertEnd)
				}

				ContentChangeEvent.ACTION_DELETE -> {
					event.addedCount = 0
					event.removedCount = changedLen
					// beforeText = current text with the just-deleted text put back.
					event.beforeText = current.substring(0, fromIndex) + changed + current.substring(fromIndex)
				}

				else -> { // ACTION_SET_NEW_TEXT and any other wholesale replacement
					event.addedCount = length
					event.removedCount = 0
					event.beforeText = ""
				}
			}
			event.text.add(current)
			sendAccessibilityEventUnchecked(event)
		}

		/**
		 * Announces the current cursor position and line content to screen readers after a tap/click.
		 */
		private fun announceCursorPosition(
			line: Int,
			column: Int,
		) {
			if (isReleased) return
			val manager = accessibilityManager ?: return
			if (!manager.isEnabled) return

			val currentText = text
			if (line !in 0 until currentText.lineCount) return
			val lineContent = currentText.getLine(line).toString().trimEnd('\r', '\n')
			val announcement =
				if (lineContent.isBlank()) {
					"Line ${line + 1}, column ${column + 1}"
				} else {
					"Line ${line + 1}, column ${column + 1}: $lineContent"
				}
			// Deprecated in API 36 for live regions and pane titles, which describe a view's state, not a
			// one-off readout of the caret's line.
			@Suppress("DEPRECATION")
			announceForAccessibility(announcement)
		}
		// endregion Accessibility

		override fun copyTextToClipboard(
			text: CharSequence,
			start: Int,
			end: Int,
		) {
			if (includeDebugInfoOnCopy) {
				// Extract selected text first, then prepend build info
				val selectedText = text.subSequence(start, end)
				val textWithBuildInfo = BasicBuildInfo.BASIC_INFO + System.lineSeparator() + selectedText
				doCopy(textWithBuildInfo, 0, textWithBuildInfo.length)
			} else {
				doCopy(text, start, end)
			}
		}

		@VisibleForTesting
		fun doCopy(
			text: CharSequence,
			start: Int,
			end: Int,
		) {
			// This method MUST not contain any other statements
			// It is only used for testing purposes
			// We mock this method in instrumentation tests so that we could capture
			// whatever is being copied to the clipboard, which can then be verified
			super.copyTextToClipboard(text, start, end)
		}

		/**
		 * Analyze the opened file and publish the diagnostics result.
		 */
		open fun analyze() {
			if (isReleased) {
				return
			}
			if (editorLanguage !is IDELanguage) {
				return
			}

			val languageServer = languageServer ?: return
			val file = file ?: return

			editorScope
				.launch {
					val result = safeGet("LSP file analysis") { languageServer.analyze(file.toPath()) }
					languageClient?.publishDiagnostics(result)
				}.logError("LSP file analysis")
		}

		/**
		 * Mark this editor as NOT modified.
		 *
		 * Snapshots the current content so that later edits which return the content to this
		 * state (for example, undoing every change) can clear the modified flag again.
		 */
		open fun markUnmodified() {
			this.isModified = false
			savedText = text.snapshot()
		}

		/**
		 * Marks [saved] as the text on disk. [content] is where it was taken from: if that changed
		 * since, or the editor now shows another text, the editor is still modified.
		 */
		fun markSaved(
			content: Content,
			saved: ContentSnapshot,
		) {
			savedText = saved
			if (text === content && content.documentVersion == saved.version) {
				isModified = false
			} else {
				refreshModifiedState()
			}
		}

		/**
		 * Mark this editor as modified.
		 */
		open fun markModified() {
			this.isModified = true
		}

		/**
		 * Recomputes [isModified] by comparing the current content against the snapshot captured
		 * the last time the file was loaded or saved. The content length is
		 * checked first as a cheap guard so the full content hash is only computed when the lengths
		 * match - i.e. when the edits may have restored the saved state.
		 */
		private fun refreshModifiedState() {
			isModified = savedText?.matches(text) != true
		}

		/**
		 * Notify the language server that the file in this editor is about to be closed.
		 */
		open fun notifyClose() {
			if (isReleased) {
				return
			}
			file ?: run {
				log.info("Cannot notify language server. File is null.")
				return
			}

			dispatchDocumentCloseEvent()

			actionsMenu?.unsubscribeEvents()
			selectionChangeRunner?.also {
				selectionChangeHandler.removeCallbacks(it)
			}

			selectionChangeRunner = null

			ensureWindowsDismissed()
		}

		/**
		 * Called when this editor is selected and visible to the user.
		 */
		open fun onEditorSelected() {
			if (isReleased) {
				return
			}

			file ?: return
			dispatchDocumentSelectedEvent()
		}

		/**
		 * Dispatches the [DocumentSaveEvent] for this editor.
		 */
		open fun dispatchDocumentSaveEvent() {
			if (isReleased) {
				return
			}
			if (file == null) {
				return
			}
			eventDispatcher.dispatch(DocumentSaveEvent(file!!.toPath()))
		}

		/**
		 * Called when the color scheme has been invalidated. This usually happens when the user reloads
		 * the color schemes.
		 */
		@Suppress("unused")
		@Subscribe(threadMode = ThreadMode.MAIN_ORDERED)
		open fun onColorSchemeInvalidated(event: ColorSchemeInvalidatedEvent?) {
			val file = file ?: return
			setupLanguage(file)
		}

		/**
		 * Setup the editor language for the given [file].
		 *
		 * This applies a proper [Language] and the color scheme to the editor.
		 */
		open fun setupLanguage(file: File?) {
			if (isReleased) {
				return
			}
			if (file == null) {
				return
			}

			createLanguage(file) { language ->
				val extension = file.extension
				if (language is TreeSitterLanguage) {
					IDEColorSchemeProvider.readSchemeAsync(
						context = context,
						coroutineScope = editorScope,
						type = extension,
					) { scheme ->
						applyTreeSitterLang(language, extension, scheme)
					}
				} else {
					setEditorLanguage(language)
				}
			}
		}

		/**
		 * Applies the given [TreeSitterLanguage] and the [color scheme][scheme] for the given [file type][type].
		 */
		open fun applyTreeSitterLang(
			language: TreeSitterLanguage,
			type: String,
			scheme: SchemeAndroidIDE?,
		) {
			applyTreeSitterLangInternal(language, type, scheme)
		}

		private fun applyTreeSitterLangInternal(
			language: TreeSitterLanguage,
			type: String,
			scheme: SchemeAndroidIDE?,
		) {
			if (isReleased) {
				return
			}
			var finalScheme =
				if (scheme != null) {
					scheme
				} else {
					log.error("Failed to read current color scheme")
					SchemeAndroidIDE.newInstance(context)
				}

			if (finalScheme is IDEColorScheme) {
				language.setupWith(finalScheme)

				if (finalScheme.getLanguageScheme(type) == null) {
					log.warn("Color scheme does not support file type '{}'", type)
					finalScheme = SchemeAndroidIDE.newInstance(context)
				}
			}

			if (finalScheme is DynamicColorScheme) {
				finalScheme.apply(context)
			}

			colorScheme = finalScheme!!
			setEditorLanguage(language)
		}

		private inline fun createLanguage(
			file: File,
			crossinline callback: (Language?) -> Unit,
		) {
			// 1 -> If the given File object does not represent a file, return emtpy language
			if (!file.isFile) {
				return callback(EmptyLanguage())
			}

			// 2 -> In case a TreeSitterLanguage has been registered for this file type,
			//      Initialize the TreeSitterLanguage asynchronously and then invoke the callback
			if (TreeSitterLanguageProvider.hasTsLanguage(file)) {
				// lazily create TS languages as they need to read files from assets
				setupTsLanguageJob =
					editorScope
						.launch {
							callback(TreeSitterLanguageProvider.forFile(file, context))
						}.also { job ->
							job.invokeOnCompletion { err ->
								if (err != null) {
									log.error(
										"Failed to setup tree sitter language for file: {}",
										file,
										err,
									)
								}

								setupTsLanguageJob = null
							}
						}

				return
			}

			// 3 -> Check if we have ANTLR4 lexer-based languages for this file,
			//      return the language if we do, otherwise return an empty language
			val lang =
				when (FileUtils.getFileExtension(file)) {
					"gradle" -> GroovyLanguage()
					"c", "h", "cc", "cpp", "cxx" -> CppLanguage()
					else -> EmptyLanguage()
				}

			callback(lang)
		}

		override fun setEditorLanguage(lang: Language?) {
			super.setEditorLanguage(lang)
			if (isReleased) {
				return
			}
			dispatchEvent(LanguageUpdateEvent(lang, this))
		}

		private val textProcessorEngine = TextProcessorEngine()

		/**
		 * Initialize the editor.
		 */
		protected open fun initEditor() {
			lineNumberMarginLeft = context.dpToPx(2f).toFloat()

			actionsMenu =
				EditorActionsMenu(this).also {
					it.init()
				}

			markUnmodified()

			searcher = IDEEditorSearcher(this)
			colorScheme = SchemeAndroidIDE.newInstance(context)
			inputType = createInputTypeFlags()

			val window = EditorCompletionWindow(this)
			window.setAdapter(CompletionListAdapter())
			replaceComponent(EditorAutoCompletion::class.java, window)

			getComponent(EditorTextActionWindow::class.java).isEnabled = false

			subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
				if (isReleased) {
					return@subscribeEvent
				}

				// Announce inserted/deleted characters to screen readers, like a standard EditText.
				sendTextChangedAccessibilityEvent(event)

				refreshModifiedState()
				// A pending inline suggestion is anchored to the pre-edit cursor position; any edit
				// invalidates it. The plugin re-issues one after its debounce.
				dismissInlineSuggestion()
				file ?: return@subscribeEvent

				editorScope.launch {
					// Serialised so the version a change is stamped with is never older than the text
					// snapshot taken with it: two edits in one frame land here as two coroutines.
					documentChangeMutex.withLock { dispatchDocumentChangeEvent(event) }
					checkForSignatureHelp(event)
					handleCustomTextReplacement(event)
				}
			}

			subscribeEvent(SelectionChangeEvent::class.java) { event, _ ->
				if (isReleased) {
					return@subscribeEvent
				}

				// Keep the screen reader's caret in sync as the selection moves, like an EditText.
				sendSelectionChangedAccessibilityEvent()

				if (accessibilityManager?.isEnabled == true && event.cause == SelectionChangeEvent.CAUSE_TAP) {
					announceCursorPosition(event.left.line, event.left.column)
				}

				// Moving the cursor away from the anchor makes ghost text meaningless.
				dismissInlineSuggestion()

				if (_diagnosticWindow?.isShowing == true) {
					_diagnosticWindow?.dismiss()
				}

				selectionChangeRunner?.also {
					selectionChangeHandler.removeCallbacks(it)
					selectionChangeHandler.postDelayed(it, SELECTION_CHANGE_DELAY)
				}
			}

			EventBus.getDefault().register(this)
		}

		// Inline suggestions (ghost text)

		/** [GhostTextRenderer] extends [TracingEditorRenderer], so this keeps the block-line
		 * data-race guards while also drawing inline ghost text. */
		override fun onCreateRenderer(): EditorRenderer = GhostTextRenderer(this)

		private var layoutRebuildPending = false

		/** Rebuilds the text layout on the next main-loop turn, coalescing repeat requests from
		 * consecutive skipped frames. See [TracingEditorRenderer.draw]. */
		internal fun rebuildLayout() {
			if (layoutRebuildPending) return
			layoutRebuildPending = true
			post {
				layoutRebuildPending = false
				if (isReleased) return@post
				createLayout()
				invalidate()
			}
		}

		private val ghostRenderer: GhostTextRenderer?
			get() = renderer as? GhostTextRenderer

		/**
		 * Shows [text] as dimmed inline ghost text anchored at the current cursor position, owned by
		 * [pluginId]. Called by the host editor provider when a plugin returns an inline suggestion.
		 * The suggestion is tagged with its owner so a later [dismissInlineSuggestion] from a different
		 * plugin can't clear it. No-op if the editor is released or has no cursor.
		 */
		fun showInlineSuggestion(
			pluginId: String,
			text: String,
		) {
			if (isReleased || text.isEmpty()) return
			val renderer = ghostRenderer ?: return
			val cursor = cursor ?: return
			renderer.setSuggestion(text, cursor.leftLine, cursor.leftColumn, pluginId)
			invalidate()
		}

		/** Removes the showing ghost text only if it is owned by [pluginId]. */
		fun dismissInlineSuggestion(pluginId: String) {
			val renderer = ghostRenderer ?: return
			if (renderer.clearSuggestionFor(pluginId)) {
				invalidate()
			}
		}

		/**
		 * Unconditionally removes any showing ghost text, regardless of owner. Used for IDE-internal
		 * invalidation (an edit or cursor move makes the anchored suggestion meaningless).
		 */
		fun dismissInlineSuggestion() {
			val renderer = ghostRenderer ?: return
			if (renderer.hasSuggestion) {
				renderer.clearSuggestion()
				invalidate()
			}
		}

		/**
		 * Commits any showing ghost text at the cursor and clears it. Returns true if a suggestion was
		 * accepted; false means there was nothing to accept and the caller should fall back to its
		 * normal Tab behaviour. Shared by the hardware Tab key and the symbol bar's tab button, which
		 * is the only way to reach Tab on a phone.
		 */
		fun acceptInlineSuggestion(): Boolean {
			if (isReleased) return false
			val renderer = ghostRenderer ?: return false
			if (!renderer.hasSuggestion) return false
			val suggestion = renderer.takeSuggestion()
			if (suggestion.isNullOrEmpty()) {
				invalidate()
				return false
			}
			commitText(suggestion)
			invalidate()
			return true
		}

		/**
		 * Runs the Tab action for input sources that don't go through the key event pipeline (the
		 * symbol bar). Precedence mirrors the hardware Tab key: ghost text, then snippet tab stop, then
		 * indent/commit.
		 */
		fun dispatchTab() {
			if (isReleased) return
			if (acceptInlineSuggestion()) return

			val controller = snippetController
			if (controller.isInSnippet()) {
				controller.shiftToNextTabStop()
				return
			}

			indentOrCommitTab()
		}

		override fun onKeyDown(
			keyCode: Int,
			event: KeyEvent,
		): Boolean {
			// Accept a showing suggestion on an unmodified Tab: commit it at the cursor and consume the
			// key. Modified Tabs fall through to the editor's own bindings (Shift+Tab unindents or
			// walks back a snippet tab stop; Alt/Ctrl+Tab are ignored), as does a plain Tab with no
			// suggestion, so the completion window keeps its Tab-to-select.
			if (keyCode == KeyEvent.KEYCODE_TAB && event.hasNoModifiers() && acceptInlineSuggestion()) {
				return true
			}
			return super.onKeyDown(keyCode, event)
		}

		private fun handleCustomTextReplacement(event: ContentChangeEvent) {
			val isEnterPress =
				event.action == ContentChangeEvent.ACTION_INSERT &&
					event.changedText.toString().contains("\n")

			if (!isEnterPress) {
				return
			}

			val currentFile = this.file ?: return

			editorScope.launch {
				dispatchDocumentSaveEvent()

				val lineToProcess = event.changeStart.line

				val context =
					ProcessContext(
						content = text,
						file = currentFile,
						cursor =
							text.cursor.apply { //                    set(lineToProcess, text.getLine(lineToProcess).length)
							},
					)

				val result = textProcessorEngine.process(context, isEnterPress)

				if (result != null) {
					withContext(Dispatchers.Main) {
						post {
							val start = result.range.start
							val end = result.range.end

							text.replace(
								start.line,
								start.column,
								end.line,
								end.column,
								result.replacement,
							)

							val newCursorLine = start.line + result.replacement.lines().size - 1
							val newCursorColumn =
								result.replacement
									.lines()
									.last()
									.length

							setSelection(newCursorLine, newCursorColumn)
						}
					}
				}
			}
		}

		private inline fun launchCancellableAsyncWithProgress(
			@StringRes message: Int,
			crossinline action: suspend CoroutineScope.(flashbar: Flashbar, cancelChecker: ICancelChecker) -> Unit,
		): Job? {
			if (isReleased) {
				return null
			}

			return editorScope.launch {
				doAsyncWithProgress(
					action = action,
					configureFlashbar = { builder, cancelChecker ->
						configureFlashbar(builder, message, cancelChecker)
					},
				)
			}
		}

		protected open suspend fun onFindDefinitionResult(result: DefinitionResult?) =
			withContext(Dispatchers.Main) {
				if (isReleased) {
					return@withContext
				}

				val languageClient =
					languageClient ?: run {
						log.error("No language client found to handle the definitions result")
						return@withContext
					}

				if (result == null) {
					log.error("Invalid definitions result from language server (null)")
					flashError(string.msg_no_definition)
					return@withContext
				}

				val locations = result.locations
				if (locations.isEmpty()) {
					log.error("No definitions found")
					flashError(string.msg_no_definition)
					return@withContext
				}

				if (locations.size != 1) {
					languageClient.showLocations(locations)
					return@withContext
				}

				val (file1, range) = locations[0]
				if (DocumentUtils.isSameFile(file1, file!!.toPath())) {
					setSelection(range)
					return@withContext
				}

				languageClient.showDocument(ShowDocumentParams(file1, range))
			}

		protected open suspend fun onFindReferencesResult(result: ReferenceResult?) =
			withContext(Dispatchers.Main) {
				if (isReleased) {
					return@withContext
				}

				val languageClient =
					languageClient ?: run {
						log.error("No language client found to handle the references result")
						return@withContext
					}

				if (result == null) {
					log.error("Invalid references result from language server (null)")
					flashError(string.msg_no_references)
					return@withContext
				}

				val locations = result.locations
				if (locations.isEmpty()) {
					log.error("No references found")
					flashError(string.msg_no_references)
					return@withContext
				}

				if (result.locations.size == 1) {
					val (file, range) = result.locations[0]

					if (DocumentUtils.isSameFile(file, getFile()!!.toPath())) {
						setSelection(range)
						return@withContext
					}
				}

				languageClient.showLocations(result.locations)
			}

		protected open fun dispatchDocumentOpenEvent() {
			if (isReleased) {
				return
			}

			val file = this.file ?: return

			this.fileVersion.set(0)

			val openEvent = DocumentOpenEvent(file.toPath(), text.toString(), fileVersion.get())

			eventDispatcher.dispatch(openEvent)
		}

		protected open fun dispatchDocumentChangeEvent(event: ContentChangeEvent) {
			if (isReleased) {
				return
			}

			val file = file?.toPath() ?: return
			var type = ChangeType.INSERT
			if (event.action == ContentChangeEvent.ACTION_DELETE) {
				type = ChangeType.DELETE
			} else if (event.action == ContentChangeEvent.ACTION_SET_NEW_TEXT) {
				type = ChangeType.NEW_TEXT
			}
			var changeDelta = if (type == ChangeType.NEW_TEXT) 0 else event.changedText.length
			if (type == ChangeType.DELETE) {
				changeDelta = -changeDelta
			}
			val start = event.changeStart
			val end = event.changeEnd
			val changeRange =
				Range(
					Position(start.line, start.column, start.index),
					Position(end.line, end.column, end.index),
				)
			val newText = text.toString()
			// A replaced text is the whole file, so share one copy: two can exhaust the memory (ADFA-7479).
			val changedText = if (type == ChangeType.NEW_TEXT) newText else event.changedText.toString()
			val changeEvent =
				DocumentChangeEvent(
					file,
					changedText,
					newText,
					fileVersion.incrementAndGet(),
					type,
					changeDelta,
					changeRange,
				)

			eventDispatcher.dispatch(changeEvent)
		}

		protected open fun dispatchDocumentSelectedEvent() {
			if (isReleased) {
				return
			}
			val file = file ?: return
			eventDispatcher.dispatch(DocumentSelectedEvent(file.toPath()))
		}

		protected open fun dispatchDocumentCloseEvent() {
			if (isReleased) {
				return
			}
			val file = file ?: return

			eventDispatcher.dispatch(DocumentCloseEvent(file.toPath(), cursorLSPRange))
		}

		/**
		 * Checks if the content change event should trigger signature help. Signature help trigger
		 * characters are :
		 *
		 *
		 *  * `'('` (parentheses)
		 *  * `','` (comma)
		 *
		 *
		 * @param event The content change event.
		 */
		private fun checkForSignatureHelp(event: ContentChangeEvent) {
			if (isReleased) {
				return
			}
			if (languageServer == null) {
				return
			}
			val changeLength = event.changedText.length
			if (event.action != ContentChangeEvent.ACTION_INSERT || changeLength < 1 || changeLength > 2) {
				// change length will be 1 if ',' is inserted
				// changeLength will be 2 as '(' and ')' are inserted at the same time
				return
			}

			val ch = event.changedText[0]
			if (ch == '(' || ch == ',') {
				signatureHelp()
			}
		}

		private fun configureFlashbar(
			builder: Flashbar.Builder,
			@StringRes message: Int,
			cancelChecker: ICancelChecker,
		) {
			builder
				.message(message)
				.primaryActionText(android.R.string.cancel)
				.primaryActionTapListener { bar: Flashbar ->
					cancelChecker.cancel()
					bar.dismiss()
				}
		}

		private inline fun <T> safeGet(
			name: String,
			action: () -> T,
		): T? =
			try {
				action()
			} catch (err: Throwable) {
				logError(err, name)
				null
			}

		private fun Job.logError(action: String): Job =
			apply {
				invokeOnCompletion { err -> logError(err, action) }
			}

		private fun logError(
			err: Throwable?,
			action: String,
		) {
			err ?: return
			if (CancelChecker.isCancelled(err)) {
				log.warn("{} has been cancelled", action)
			} else {
				log.error("{} failed", action)
			}
		}

		override fun setSelectionAround(
			line: Int,
			column: Int,
		) {
			editorFeatures.setSelectionAround(line, column)
		}

		fun setSelectionFromPoint(
			x: Float,
			y: Float,
		) {
			if (isReleased) return

			try {
				val packedPos = getPointPosition(x, y)

				val line = (packedPos ushr 32).toInt()
				val column = (packedPos and 0xffffffffL).toInt()
				if (line < 0 || column < 0) return

				setSelection(line, column)
			} catch (e: Exception) {
				log.error("Error setting selection from point", e)
			}
		}

		/**
		 * Selects the word at the cursor, or if none (e.g. on an operator), selects
		 * the operator at the cursor so the code-action toolbar can be shown.
		 */
		fun selectWordOrOperatorAtCursor() {
			if (isReleased) return
			selectCurrentWord()
			if (cursor.isSelected) return
			val line = cursor.leftLine
			val column = cursor.leftColumn
			val columnCount = text.getColumnCount(line)
			if (column < 0 || column >= columnCount) return
			val range = text.getOperatorRangeAt(line, column) ?: return
			val (startCol, endCol) = range
			setSelectionRegion(line, startCol, line, endCol)
		}
	}
