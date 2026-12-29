

package org.appdevforall.codeonthego.floating.model

import android.content.Context
import android.view.MotionEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.appdevforall.codeonthego.floating.window.FloatingWindowState
import org.appdevforall.codeonthego.floating.window.WindowBounds
import org.appdevforall.codeonthego.floating.window.WindowMode

/**
 * The single source of truth for which tabs are currently floating and the state of their windows.
 *
 * Both sides of the same process observe [windows]: the floating window service reconciles overlay
 * windows from it, while the editor activity reconciles its docked tab strip (rendering a
 * placeholder for any tab that is currently floating). All transitions are plain state edits, so
 * neither side needs a static reference to the other.
 */
object DockingManager {
	private val _windows = MutableStateFlow<List<FloatingTab>>(emptyList())
	val windows: StateFlow<List<FloatingTab>> = _windows.asStateFlow()

	private val _events = MutableSharedFlow<DockingEvent>(extraBufferCapacity = 16)
	val events: SharedFlow<DockingEvent> = _events.asSharedFlow()

	/** Whether the windows stay out of screenshots and screen recordings (FLAG_SECURE). The app sets it. */
	val secure = MutableStateFlow(false)

	/**
	 * Makes a filter for each window's touches; null for none. The filter takes a touch and what passes one on
	 * to the window's content, and returns whether the touch was handled. The app sets it as it starts.
	 */
	var touchFilter: ((Context) -> (MotionEvent, (MotionEvent) -> Boolean) -> Boolean)? = null

	fun isFloating(id: String): Boolean = _windows.value.any { it.id == id }

	fun find(id: String): FloatingTab? = _windows.value.firstOrNull { it.id == id }

	/** Float [content] in a new window. No-op if a window with the same id already exists. */
	fun undock(
		content: DockableContent,
		bounds: WindowBounds,
	) {
		_windows.update { current ->
			if (current.any { it.id == content.id }) {
				return@update current
			}
			current + FloatingTab(content, FloatingWindowState(bounds = bounds))
		}
	}

	/** Remove the floating window for [id] and signal that the tab should return to the dock. */
	fun dock(id: String): DockableContent? = remove(id)?.also { _events.tryEmit(DockingEvent.Redock(it)) }

	/** Remove the floating window for [id] and signal that the tab should be closed entirely. */
	fun close(id: String): DockableContent? = remove(id)?.also { _events.tryEmit(DockingEvent.Close(it)) }

	/**
	 * Remove the floating window for [id] without emitting a [DockingEvent]. For a caller that has
	 * already torn the tab down itself and must not have a listener act on it a second time.
	 */
	fun remove(id: String): DockableContent? {
		val tab = find(id) ?: return null
		_windows.update { current -> current.filterNot { it.id == id } }
		return tab.content
	}

	fun updateBounds(
		id: String,
		bounds: WindowBounds,
	) {
		mutate(id) { it.copy(bounds = bounds) }
	}

	fun setMode(
		id: String,
		mode: WindowMode,
	) {
		mutate(id) { state ->
			when (mode) {
				WindowMode.MAXIMIZED, WindowMode.MINIMIZED -> {
					if (state.mode == WindowMode.NORMAL) {
						state.copy(mode = mode, restoreBounds = state.bounds)
					} else {
						state.copy(mode = mode)
					}
				}

				WindowMode.NORMAL -> {
					state.copy(mode = mode, bounds = state.restoreBounds)
				}
			}
		}
	}

	private fun mutate(
		id: String,
		transform: (FloatingWindowState) -> FloatingWindowState,
	) {
		_windows.update { current ->
			current.map { tab ->
				if (tab.id == id) tab.copy(state = transform(tab.state)) else tab
			}
		}
	}
}
