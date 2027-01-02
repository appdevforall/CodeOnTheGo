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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSaveEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSelectedEvent
import org.appdevforall.codeonthego.projects.FileManager.onDocumentClose
import org.appdevforall.codeonthego.projects.FileManager.onDocumentContentChange
import org.appdevforall.codeonthego.projects.FileManager.onDocumentOpen
import org.greenrobot.eventbus.EventBus
import org.slf4j.LoggerFactory
import java.util.concurrent.CancellationException

/**
 * Dispatches events for the editor.
 *
 * @author Akash Yadav
 */
class EditorEventDispatcher(
	var editor: IDEEditor? = null,
) {
	// A blocking queue would hold a shared Dispatchers.IO thread for every open editor (ADFA-7862).
	private val eventQueue = Channel<DocumentEvent>(Channel.UNLIMITED)
	private var eventDispatcherJob: Job? = null

	companion object {
		private val log = LoggerFactory.getLogger(EditorEventDispatcher::class.java)
	}

	fun init(scope: CoroutineScope) {
		eventDispatcherJob =
			scope
				.launch(Dispatchers.Default) {
					while (isActive) {
						dispatchNextEvent()
					}
				}.also {
					it.invokeOnCompletion { error ->
						if (error != null && error !is CancellationException) {
							log.error("Failed to dispatch editor events", error)
						}
					}
				}
	}

	fun dispatch(event: DocumentEvent) {
		when (event) {
			is DocumentOpenEvent -> onDocumentOpen(event)
			is DocumentChangeEvent -> onDocumentContentChange(event)
			is DocumentCloseEvent -> onDocumentClose(event)
		}

		check(eventQueue.trySend(event).isSuccess) {
			"Failed to dispatch event: $event"
		}
	}

	private suspend fun dispatchNextEvent() {
		val event = eventQueue.receive()

		if (editor?.isReleased != false) {
			return
		}

		when (event) {
			is DocumentOpenEvent -> dispatchOpen(event)
			is DocumentChangeEvent -> dispatchChange(event)
			is DocumentSaveEvent -> dispatchSave(event)
			is DocumentCloseEvent -> dispatchClose(event)
			is DocumentSelectedEvent -> dispatchSelected(event)
			else -> throw IllegalArgumentException("Unknown document event: $event")
		}
	}

	private fun dispatchOpen(event: DocumentOpenEvent) {
		post(event)
	}

	private fun dispatchChange(event: DocumentChangeEvent) {
		post(event)
	}

	private fun dispatchSave(event: DocumentSaveEvent) {
		post(event)
	}

	private fun dispatchClose(event: DocumentCloseEvent) {
		post(event)
	}

	private fun dispatchSelected(event: DocumentSelectedEvent) {
		post(event)
	}

	private fun post(event: DocumentEvent) {
		EventBus.getDefault().post(event)
	}

	fun destroy() {
		editor = null
		eventDispatcherJob?.cancel(CancellationException("Cancellation requested"))
	}
}
