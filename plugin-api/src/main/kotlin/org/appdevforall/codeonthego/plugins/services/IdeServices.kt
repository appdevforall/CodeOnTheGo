
package org.appdevforall.codeonthego.plugins.services

import android.app.Activity
import org.appdevforall.codeonthego.plugins.extensions.IProject
import java.io.File
import java.io.InputStream
import java.util.concurrent.CompletableFuture

/**
 * Service interface that provides access to Code On the Go project information.
 * This service should be registered by AndroidIDE and made available to plugins
 * that have the FILESYSTEM_READ permission.
 */
interface IdeProjectService {
	/**
	 * Gets the currently active/open project.
	 * @return The current project, or null if no project is open
	 */
	fun getCurrentProject(): IProject?

	/**
	 * Gets all projects currently loaded in the IDE.
	 * @return List of all loaded projects
	 */
	fun getAllProjects(): List<IProject>

	/**
	 * Finds a project by its root directory path.
	 * @param path The root directory path of the project
	 * @return The project at the given path, or null if not found
	 */
	fun getProjectByPath(path: File): IProject?

	/**
	 * Requests the IDE to open the project rooted at [projectDir], replacing the project
	 * that is currently open. Dispatches asynchronously: a `true` return means the open was
	 * requested and the editor is being launched, not that the project has finished loading.
	 * Poll [getCurrentProject] to observe completion.
	 *
	 * Requires the FILESYSTEM_READ permission.
	 *
	 * Default-implemented (no-op, returns false) so adding it is a backward-compatible
	 * interface extension: existing implementers and any prebuilt plugin-api lib keep
	 * compiling; the host overrides it.
	 *
	 * @param projectDir The root directory of the project to open
	 * @return true if the open request was dispatched, false if it was rejected or the IDE
	 *   has no foreground activity available to host the editor
	 */
	fun openProject(projectDir: File): Boolean = false

	/**
	 * Resolves the build context (compile/intermediate classpaths, runtime dex files,
	 * selected variant, resource APK, and whether a build is needed) for the module that
	 * owns the given file.
	 *
	 * Defaults to returning null, so an implementor that does not override it reports
	 * "unavailable" (mirrors the default on [IdeUIService.openPluginScreen]). The default body
	 * is not a compatibility shim: an IDE older than 26.28 has no such method and the call fails
	 * with `NoSuchMethodError`. Floor `plugin.min_ide_version` at 26.28 to use it.
	 * The IDE does not enforce the floor at install (see PLUGIN_API_CHANGELOG.md), so a plugin
	 * that also supports older IDEs must catch `NoSuchMethodError` around the call.
	 *
	 * @param filePath The absolute path of a source file owned by the module
	 * @return The module context, or null if no module can be resolved
	 */
	fun getModuleContext(filePath: String): ModuleContext? = null

	/**
	 * Registers [listener] to hear when the editor opens and closes a project. A listener added
	 * while a project is open hears [ProjectLifecycleListener.onProjectOpened] for it first, since
	 * plugins often load after the editor reopened the last project. Registering the same listener
	 * twice has no effect. The IDE drops
	 * the listener when the plugin is disabled or unloads, so register it from
	 * [org.appdevforall.codeonthego.plugins.IPlugin.activate]. Available since 26.48.
	 *
	 * Requires the FILESYSTEM_READ permission.
	 *
	 * @throws SecurityException if the plugin lacks FILESYSTEM_READ.
	 */
	fun addProjectLifecycleListener(listener: ProjectLifecycleListener) {}

	/** Unregisters a listener added with [addProjectLifecycleListener]. Available since 26.48. */
	fun removeProjectLifecycleListener(listener: ProjectLifecycleListener) {}
}

/**
 * Hears the editor open and close a project. Calls arrive in order on one background thread
 * shared by every plugin, so return quickly and hand slow work to your own thread.
 * Available since 26.48.
 */
interface ProjectLifecycleListener {
	/**
	 * The editor started opening the project rooted at [projectDir], or the project was already open
	 * when this listener was added. The IDE does not wait for this call: the project's sync may
	 * already be running, so do not rely on finishing work before it starts. A later sync or build
	 * of the same project does not call this again. [projectDir] is canonical, or absolute if the
	 * IDE could not resolve it.
	 */
	fun onProjectOpened(projectDir: File)

	/** The editor closed the project rooted at [projectDir], as given to [onProjectOpened]. */
	fun onProjectClosed(projectDir: File)
}

/**
 * Hears the editor write a file to disk: the user saving, the IDE saving before a build, or a
 * plugin calling [IdeEditorService.saveFile]. Typing alone, without a save, is never reported.
 * Calls arrive in order on one background thread shared by every plugin, so return quickly.
 * Available since 26.48.
 */
fun interface FileSaveListener {
	/**
	 * [file] is canonical, the same form as a project directory, so `file.startsWith(dir)` works. A
	 * path the IDE could not resolve is absolute instead, and may not match.
	 */
	fun onFileSaved(file: File)
}

/**
 * 0-based cursor position inside an editor buffer.
 */
data class CursorPosition(
	val line: Int,
	val column: Int,
	val index: Int,
)

/**
 * 0-based selection range. Inclusive of start, exclusive of end (matches the underlying editor).
 */
data class SelectionRange(
	val startLine: Int,
	val startColumn: Int,
	val endLine: Int,
	val endColumn: Int,
)

/**
 * Notified when the user switches between open files, or to a plugin tab. The file now shown is
 * passed, or null when no file is shown: all files are closed, or a plugin tab is selected. So
 * null does not mean that no files are open.
 */
fun interface FileChangeListener {
	fun onFileChanged(file: File?)
}

/**
 * Listener for editor content changes. Notified when the user types or programmatically
 * modifies editor content. Used for features like inline code suggestions.
 */
fun interface EditorContentChangeListener {
	/**
	 * Called when editor content changes.
	 * @param fileContent The full file content after the change
	 * @param cursorLine The 0-based line number of the cursor
	 * @param cursorColumn The 0-based column number of the cursor
	 * @param language The language ID of the file (e.g., "kotlin", "java", "xml")
	 */
	fun onContentChanged(
		fileContent: String,
		cursorLine: Int,
		cursorColumn: Int,
		language: String,
	)
}

/**
 * Service interface that provides access to Code On the Go editor state and open files.
 * Read methods require FILESYSTEM_READ. Methods that mutate editor state (open/save) require
 * FILESYSTEM_WRITE.
 */
interface IdeEditorService {
	fun getCurrentFile(): File?

	fun getOpenFiles(): List<File>

	fun isFileOpen(file: File): Boolean

	fun getCurrentSelection(): String?

	fun getCurrentFileContent(): String?

	fun getFileContent(file: File): String?

	fun getCurrentCursorPosition(): CursorPosition?

	fun getCurrentSelectionRange(): SelectionRange?

	fun getCurrentLineText(): String?

	fun getLineText(
		file: File,
		lineNumber: Int,
	): String?

	fun getLineCount(file: File): Int

	fun getWordAtCursor(): String?

	fun getCurrentLanguageId(): String?

	fun getFileLanguageId(file: File): String?

	fun isFileModified(file: File): Boolean

	fun getModifiedFiles(): List<File>

	/**
	 * Schedules the given file to be opened in the editor. The open itself runs asynchronously
	 * on the IDE's editor thread - a `true` return means the request was dispatched, not that
	 * the file is already open or that it exists, is readable, or was handled by this IDE
	 * rather than delegated (image viewer, another plugin, etc.). Poll [isFileOpen] if you
	 * need to confirm completion.
	 */
	fun openFile(file: File): Boolean

	/** See [openFile]. The caret is moved to the given 0-based position once the open completes. */
	fun openFileAt(
		file: File,
		line: Int,
		column: Int,
	): Boolean

	/**
	 * Schedules a save of the active editor tab. Runs asynchronously; a `true` return means
	 * the save was dispatched, not that the buffer has been flushed to disk. Poll
	 * [isFileModified] on the current file to confirm completion. Prefer [saveFile] when you
	 * know which file you want persisted - this one follows focus, which the user controls.
	 */
	fun saveCurrentFile(): Boolean

	/**
	 * Saves [file]'s open buffer to disk, whatever tab currently has focus, and suspends until
	 * the write completes - unlike [saveCurrentFile], which only reports that a save was
	 * dispatched for the focused tab.
	 *
	 * Await it from a coroutine on any dispatcher, the main one included: the write is
	 * marshalled to the editor's own write thread and nothing blocks while it runs. Do not
	 * bridge it with `runBlocking` on the main thread - `runBlocking` parks the main thread
	 * without draining its looper, and the write resumes through the main dispatcher, so the
	 * call would never complete. The IDE bounds its own wait, so a `withTimeout` of your own is
	 * optional - and cannot abandon a write already in progress: once bytes start moving the
	 * save runs to completion, so cancelling never leaves the file written but the buffer
	 * flagged dirty.
	 *
	 * Returns `true` when the buffer is on disk (including "was already clean"), `false` when
	 * the file has no open editor or the write failed. Authorization failures throw
	 * [SecurityException] rather than returning `false`, as they do for every other write
	 * method here: the caller lacks FILESYSTEM_WRITE, or [file] is outside the plugin's
	 * allowed roots.
	 *
	 * The default body is a convenience for the host's own implementers, not a compatibility
	 * shim for callers: an older IDE ships an `IdeEditorService` with no `saveFile` at all, so a
	 * call there fails with `NoSuchMethodError`. Floor `plugin.min_ide_version` at the release
	 * that introduced this - see PLUGIN_API_CHANGELOG.md.
	 */
	suspend fun saveFile(file: File): Boolean = false

	fun insertTextAtCursor(text: String): Boolean

	fun replaceSelection(text: String): Boolean

	fun appendToLine(
		file: File,
		line: Int,
		text: String,
	): Boolean

	fun prependToLine(
		file: File,
		line: Int,
		text: String,
	): Boolean

	fun replaceLine(
		file: File,
		line: Int,
		newText: String,
	): Boolean

	fun insertLineBefore(
		file: File,
		line: Int,
		text: String,
	): Boolean

	fun deleteLine(
		file: File,
		line: Int,
	): Boolean

	fun replaceRange(
		file: File,
		range: SelectionRange,
		newText: String,
	): Boolean

	/**
	 * Draws (or moves) a remote peer's cursor - a small colored, named caret badge -
	 * inside the editor for [file] at the 0-based [line]/[column]. Cursors are keyed by
	 * [peerId]: calling again for the same (file, peerId) repositions the existing cursor.
	 * [peerColor] is an ARGB int. No-op (returns false) if the file isn't open in an editor.
	 * Visual overlay only - never mutates file content. Requires FILESYSTEM_READ.
	 *
	 * Default-implemented (no-op) so adding it is a backward-compatible interface extension:
	 * existing implementers and any prebuilt plugin-api lib keep compiling; the host overrides it.
	 */
	fun showPeerCursor(
		file: File,
		line: Int,
		column: Int,
		peerId: String,
		peerName: String,
		peerColor: Int,
	): Boolean = false

	/** Hides the cursor for [peerId] in [file], if present. Default-implemented no-op. */
	fun hidePeerCursor(
		file: File,
		peerId: String,
	): Boolean = false

	/** Removes all remote peer cursors in [file]. Default-implemented no-op. */
	fun clearPeerCursors(file: File) {}

	fun addFileChangeListener(listener: FileChangeListener)

	fun removeFileChangeListener(listener: FileChangeListener)

	/**
	 * Registers a listener to be notified when editor content changes.
	 * @param listener The listener to register
	 */
	fun addContentChangeListener(listener: EditorContentChangeListener) {}

	/**
	 * Unregisters an editor content change listener.
	 * @param listener The listener to unregister
	 */
	fun removeContentChangeListener(listener: EditorContentChangeListener) {}

	/**
	 * Registers [listener] to hear each file the editor saves. Registering the same listener twice
	 * has no effect. The IDE drops the listener when the plugin is disabled or unloads, so register
	 * it from [org.appdevforall.codeonthego.plugins.IPlugin.activate]. Available since 26.48.
	 *
	 * Requires the FILESYSTEM_READ permission.
	 *
	 * @throws SecurityException if the plugin lacks FILESYSTEM_READ.
	 */
	fun addFileSaveListener(listener: FileSaveListener) {}

	/** Unregisters a listener added with [addFileSaveListener]. Available since 26.48. */
	fun removeFileSaveListener(listener: FileSaveListener) {}

	/**
	 * Shows an inline suggestion (ghost text) at the cursor position.
	 * The suggestion is displayed semi-transparently and can be dismissed.
	 * @param text The suggestion text to display
	 */
	fun showInlineSuggestion(text: String) {}

	/**
	 * Dismisses any currently displayed inline suggestion.
	 */
	fun dismissInlineSuggestion() {}
}

/**
 * Service interface that provides access to Code On the Go's UI context for dialogs and UI operations.
 * This service should be registered by Code On the Go and made available to plugins
 * that need to show dialogs or perform UI operations.
 */
interface IdeUIService {
	/**
	 * Gets the current Activity context that can be used for showing dialogs.
	 * @return The current Activity, or null if no activity is available
	 */
	fun getCurrentActivity(): Activity?

	/**
	 * Checks if UI operations are currently possible.
	 * @return true if UI operations can be performed, false otherwise
	 */
	fun isUIAvailable(): Boolean

	/**
	 * Opens a fullscreen host surface for a plugin-owned Fragment.
	 *
	 * The host app owns only the generic container. The plugin owns the Fragment class and all
	 * feature-specific behavior.
	 */
	fun openPluginScreen(
		pluginId: String,
		fragmentClassName: String,
		title: String? = null,
	): Boolean = false

	/**
	 * Asks the IDE to rebuild the editor toolbar, re-evaluating each plugin
	 * [org.appdevforall.codeonthego.plugins.extensions.ToolbarAction]'s dynamic providers
	 * ([org.appdevforall.codeonthego.plugins.extensions.ToolbarAction.iconProvider],
	 * `isEnabledProvider`, `isVisibleProvider`). Call this after changing plugin state
	 * that those providers depend on - e.g. to swap a toolbar icon between
	 * idle/active/processing states.
	 *
	 * Safe to call from any thread; the rebuild is marshalled to the UI thread. A no-op
	 * when no editor is in the foreground. Default implementation does nothing so older
	 * hosts remain source/binary compatible.
	 */
	fun refreshToolbarActions() {}

	companion object {
		const val ACTION_OPEN_PLUGIN_SCREEN = "org.appdevforall.codeonthego.plugins.OPEN_PLUGIN_SCREEN"
		const val EXTRA_PLUGIN_ID = "org.appdevforall.codeonthego.plugins.extra.PLUGIN_ID"
		const val EXTRA_FRAGMENT_CLASS_NAME = "org.appdevforall.codeonthego.plugins.extra.FRAGMENT_CLASS_NAME"
		const val EXTRA_TITLE = "org.appdevforall.codeonthego.plugins.extra.TITLE"
	}
}

/**
 * Service interface that provides access to Code On the Go's build system status and operations.
 * This service should be registered by Code On the Go and made available to plugins
 * that need to monitor build status or trigger builds.
 */
interface IdeBuildService {
	/**
	 * Checks if a build/sync operation is currently in progress.
	 * @return true if a build is running, false otherwise
	 */
	fun isBuildInProgress(): Boolean

	/**
	 * Checks if the Gradle tooling server is started and ready.
	 * @return true if the tooling server is available, false otherwise
	 */
	fun isToolingServerStarted(): Boolean

	/**
	 * Registers a callback to be notified when build status changes.
	 * @param callback The callback to register
	 */
	fun addBuildStatusListener(callback: BuildStatusListener)

	/**
	 * Unregisters a build status callback.
	 * @param callback The callback to unregister
	 */
	fun removeBuildStatusListener(callback: BuildStatusListener)

	/**
	 * Executes the given Gradle task paths (e.g. ":app:assembleDebug") and completes with
	 * true on success, false on failure/cancellation. Since 26.42, no tasks, or a task name
	 * starting with `-`, completes with false without building.
	 *
	 * Default completes with false, so an implementor that does not override it reports "not
	 * executed". The default body is not a compatibility shim: an IDE older than 26.28 has no
	 * such method and the call fails with `NoSuchMethodError`. Floor `plugin.min_ide_version`
	 * at 26.28 to use it, or at 26.42 to rely on the checks above.
	 * The IDE does not enforce the floor at install (see PLUGIN_API_CHANGELOG.md), so a plugin
	 * that also supports older IDEs must catch `NoSuchMethodError` around the call.
	 */
	fun executeTasks(vararg tasks: String): CompletableFuture<Boolean> = CompletableFuture.completedFuture(false)

	/**
	 * Runs [tasks] (e.g. ":app:testDebugUnitTest") with Gradle [arguments] (e.g. "--tests",
	 * "com.example.FooTest", "-Pkey=value", "--info") through the IDE's tooling server, the same
	 * Gradle daemon the IDE builds with. The output goes to the Build Output pane; read it
	 * afterwards with [getBuildOutput]. A task option such as `--tests` or `--rerun` applies to
	 * the last task in [tasks], as on a command line.
	 *
	 * Only one build runs at a time. If one is already running, the tooling server has not
	 * started, or a task name starts with `-`, the future completes with [GradleTaskResult.Refused]
	 * at once and no build starts. While this build runs, a sync or build the user starts is
	 * refused.
	 *
	 * Non-empty [arguments] need the `system.commands` permission (`--init-script` runs any code
	 * in the IDE's Gradle daemon); without it this throws [SecurityException].
	 *
	 * The default body is not a compatibility shim: an IDE older than 26.42 has no such method
	 * and the call fails with `NoSuchMethodError`. Floor `plugin.min_ide_version` at 26.42 to use
	 * it.
	 * The IDE does not enforce the floor at install (see PLUGIN_API_CHANGELOG.md), so a plugin
	 * that also supports older IDEs must catch `NoSuchMethodError` around the call.
	 */
	fun executeTasks(
		tasks: List<String>,
		arguments: List<String> = emptyList(),
	): CompletableFuture<GradleTaskResult> =
		CompletableFuture.completedFuture(GradleTaskResult.Refused("Running Gradle tasks is not supported"))

	/**
	 * Asks Gradle to cancel the running build, whoever started it. The future completes with
	 * true if the request was accepted, false if no build is running or the tooling server is
	 * down. The cancelled run's own future then completes with [GradleTaskResult.Cancelled].
	 * Needs the `system.commands` permission; without it this throws [SecurityException].
	 *
	 * Floor `plugin.min_ide_version` at 26.42 to use it (see [executeTasks]).
	 */
	fun cancelBuild(): CompletableFuture<Boolean> = CompletableFuture.completedFuture(false)

	/**
	 * Builds and runs the app on the connected device.
	 * @param callback The callback to be invoked when the operation completes
	 */
	fun runApp(callback: BuildAndLaunchCallback) {
		callback.onComplete(false, "Not implemented")
	}

	/**
	 * Triggers a Gradle sync operation.
	 * @param callback The callback to be invoked when the sync completes
	 */
	fun triggerGradleSync(callback: GradleSyncCallback) {
		callback.onComplete(false, "")
	}

	/**
	 * Gets the latest build output logs.
	 * @return The build output as a string, or null if no build output is available
	 */
	fun getBuildOutput(): String? = null

	/**
	 * Lists the Gradle tasks of the open project, root project and modules alike, as Gradle
	 * reported them at the last sync. Empty when no project is open or it has not synced. A task
	 * added to a build script since then appears only after the next sync.
	 *
	 * Floor `plugin.min_ide_version` at 26.42 to use it (see [executeTasks]).
	 */
	fun getTasks(): List<GradleTaskInfo> = emptyList()

	/**
	 * Whether [startQuickBuild] can run for the open project, and if not, why. Needs no permission.
	 *
	 * The default body is not a compatibility shim (see [executeTasks]): floor
	 * `plugin.min_ide_version` at 26.43 to use the Quick Build methods.
	 */
	fun getQuickBuildAvailability(): QuickBuildAvailability =
		QuickBuildAvailability.Unavailable(QuickBuildUnavailableReason.NOT_SUPPORTED, "Quick Build is not supported")

	/**
	 * Starts Quick Build exactly as a tap on its toolbar button does: open files are saved first,
	 * the user is asked before an app installed under the project's application ID is replaced,
	 * and the run shows in the toolbar, Build Output and on-screen messages like any other.
	 *
	 * The future completes once, with a [QuickBuildResult]. It completes with
	 * [QuickBuildResult.Refused] at once when Quick Build is unavailable
	 * ([getQuickBuildAvailability]), another build or Quick Build is running, or no editor is in
	 * the foreground. A run that has not settled after 30 minutes completes with
	 * [QuickBuildResult.Failed], or [QuickBuildResult.Cancelled] if it was asked to stop. Needs no
	 * permission, like [runApp].
	 */
	fun startQuickBuild(): CompletableFuture<QuickBuildResult> =
		CompletableFuture.completedFuture(QuickBuildResult.Refused("Quick Build is not supported"))

	/**
	 * Asks the running Quick Build to stop, whoever started it, as a tap on its stop icon does, or
	 * drops a [startQuickBuild] still saving the open files or asking the user. Completes with true
	 * if one was running and was asked to stop. Its [startQuickBuild] future, if any, reports what
	 * actually happened: usually [QuickBuildResult.Cancelled], but a stop that comes too late
	 * to stop the build lets it finish, as [QuickBuildResult.Reloaded] for example. Needs the
	 * `system.commands` permission, like [cancelBuild]; without it this throws [SecurityException].
	 */
	fun cancelQuickBuild(): CompletableFuture<Boolean> = CompletableFuture.completedFuture(false)

	/** What the Quick Build button shows now. Needs no permission. */
	fun getQuickBuildStatus(): QuickBuildState = QuickBuildState.UNAVAILABLE
}

/**
 * A Gradle task of the open project, as listed by [IdeBuildService.getTasks].
 *
 * @param path The task path to run it by, e.g. ":app:testDebugUnitTest".
 * @param projectPath The path of the project that owns the task, e.g. ":app" or ":" for the root.
 * @param group The task's group, e.g. "verification"; null for a task with no group.
 */
data class GradleTaskInfo(
	val path: String,
	val name: String,
	val projectPath: String,
	val group: String?,
	val description: String?,
)

/**
 * Outcome of [IdeBuildService.executeTasks] with Gradle arguments.
 */
sealed class GradleTaskResult {
	/** The build ran and succeeded. */
	data object Success : GradleTaskResult()

	/**
	 * The build ran and failed. [reason] names the failure (e.g. "BUILD_FAILED"); the log is in
	 * [IdeBuildService.getBuildOutput].
	 */
	data class Failed(
		val reason: String,
	) : GradleTaskResult()

	/** The build never started. [reason] says why, e.g. another build is in progress. */
	data class Refused(
		val reason: String,
	) : GradleTaskResult()

	/** The build started and was cancelled, by [IdeBuildService.cancelBuild] or by the user. */
	data object Cancelled : GradleTaskResult()
}

/**
 * Callback interface for build and launch operations.
 */
fun interface BuildAndLaunchCallback {
	/**
	 * Called when the build and launch operation completes.
	 * @param success true if the operation succeeded, false otherwise
	 * @param message A message describing the result
	 */
	fun onComplete(
		success: Boolean,
		message: String,
	)
}

/**
 * Callback interface for Gradle sync operations.
 */
fun interface GradleSyncCallback {
	/**
	 * Called when the Gradle sync operation completes.
	 * @param success true if the sync succeeded, false otherwise
	 * @param output The sync output
	 */
	fun onComplete(
		success: Boolean,
		output: String,
	)
}

/**
 * Service interface that provides file editing capabilities for plugins.
 * This service should be registered by Code On the Go and made available to plugins
 * that have the FILESYSTEM_WRITE permission.
 */
interface IdeFileService {
	/**
	 * Reads the entire content of a file.
	 * @param file The file to read
	 * @return The file content as a string, or null if the file cannot be read
	 */
	fun readFile(file: File): String?

	/**
	 * Writes content to a file, replacing any existing content.
	 * @param file The file to write to
	 * @param content The content to write
	 * @return true if the write operation was successful, false otherwise
	 */
	fun writeFile(
		file: File,
		content: String,
	): Boolean

	/**
	 * Appends content to the end of a file.
	 * @param file The file to append to
	 * @param content The content to append
	 * @return true if the append operation was successful, false otherwise
	 */
	fun appendToFile(
		file: File,
		content: String,
	): Boolean

	/**
	 * Inserts content after the first occurrence of a pattern in a file.
	 * @param file The file to modify
	 * @param pattern The pattern to search for
	 * @param content The content to insert after the pattern
	 * @return true if the insertion was successful, false otherwise
	 */
	fun insertAfterPattern(
		file: File,
		pattern: String,
		content: String,
	): Boolean

	/**
	 * Replaces all occurrences of old text with new text in a file.
	 * @param file The file to modify
	 * @param oldText The text to replace
	 * @param newText The replacement text
	 * @return true if the replacement was successful, false otherwise
	 */
	fun replaceInFile(
		file: File,
		oldText: String,
		newText: String,
	): Boolean

	/**
	 * Writes binary content to a file, replacing any existing content.
	 * Use this instead of [writeFile] for non-text data: UTF-8 transcoding in
	 * [writeFile] corrupts arbitrary bytes.
	 * @param file The file to write to
	 * @param data The bytes to write
	 * @return true if the write operation was successful, false otherwise
	 */
	fun writeBinary(
		file: File,
		data: ByteArray,
	): Boolean

	/**
	 * Writes content from an input stream to a file, replacing any existing
	 * content. Preferred for large payloads (archives, toolchain assets) since
	 * no intermediate buffer of the full payload is held in memory.
	 *
	 * The caller owns [input] and is responsible for closing it.
	 * @param file The file to write to
	 * @param input The stream to read from
	 * @return The number of bytes written, or -1 if the operation failed
	 */
	fun writeStream(
		file: File,
		input: InputStream,
	): Long

	/**
	 * Deletes a file or directory. Directories are removed recursively.
	 * Required for plugins that need to clean up installed assets in
	 * [org.appdevforall.codeonthego.plugins.IPlugin.deactivate].
	 * @param file The file or directory to delete
	 * @return true if the deletion was successful, false otherwise
	 */
	fun delete(file: File): Boolean

	/**
	 * Lists files in a directory.
	 * @param dir The directory to list (or null for project root)
	 * @param recursive Whether to list recursively
	 * @return List of files, or empty list if the directory cannot be read
	 */
	fun listFiles(
		dir: File?,
		recursive: Boolean = false,
	): List<File>
}

/**
 * Callback interface for build status changes.
 */
interface BuildStatusListener {
	/**
	 * Called when a build starts.
	 */
	fun onBuildStarted()

	/**
	 * Called when a build finishes successfully.
	 */
	fun onBuildFinished()

	/**
	 * Called when a build fails or is cancelled.
	 * @param error The error message, or null if cancelled
	 */
	fun onBuildFailed(error: String?)
}

/**
 * Service interface that provides project modification capabilities for plugins.
 *
 * This service is separate from [IdeProjectService] (which provides read-only project
 * information) to distinguish between project introspection and project modification.
 * Plugins that need to add dependencies, create resources, or delete files should use this service.
 *
 * This service should be registered by Code On the Go and made available to plugins
 * that have the PROJECT_STRUCTURE permission and need to modify project files
 * (build files, resources, etc.).
 */
interface IdeProjectManipulationService {
	/**
	 * Adds a dependency to a Gradle build file.
	 * @param dependencyString The dependency line including configuration, e.g., 'implementation("io.coil-kt:coil:2.6.0")'
	 * @param buildFilePath Relative path to build file, e.g., 'app/build.gradle.kts'
	 * @return true if the dependency was added successfully, false otherwise
	 */
	fun addDependency(
		dependencyString: String,
		buildFilePath: String,
	): Boolean = false

	/**
	 * Adds a string resource to the strings.xml file.
	 * @param name The resource name, e.g., 'welcome_message'
	 * @param value The string content, e.g., 'Hello, World!'
	 * @return true if the string resource was added successfully, false otherwise
	 */
	fun addStringResource(
		name: String,
		value: String,
	): Boolean = false

	/**
	 * Deletes a file from the project.
	 * @param path The path to the file to delete
	 * @return true if the file was deleted successfully, false otherwise
	 */
	fun deleteFile(path: String): Boolean = false
}

/**
 * Module context data returned by [IdeProjectService.getModuleContext]. All paths are absolute host paths.
 *
 * This is additive API: it carries the project-model data an on-device compiler/renderer
 * needs (classpaths, runtime dex, selected variant, resource APK) without exposing any
 * host-internal project types to the plugin.
 */
data class ModuleContext(
	val modulePath: String?,
	val variantName: String,
	val compileClasspaths: List<File>,
	val intermediateClasspaths: List<File>,
	val runtimeDexFiles: List<File>,
	val resourceApk: File?,
	val needsBuild: Boolean,
)
