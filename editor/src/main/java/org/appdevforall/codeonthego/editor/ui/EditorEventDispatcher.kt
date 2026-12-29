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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentCloseEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentEvent
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentOpenEvent
import org.appdevforall.codeonthego.projects.FileManager.onDocumentClose
import org.appdevforall.codeonthego.projects.FileManager.onDocumentContentChange
import org.appdevforall.codeonthego.projects.FileManager.onDocumentOpen
import org.greenrobot.eventbus.EventBus
import org.slf4j.LoggerFactory

/**
 * Dispatches events for the editor.
 *
 * @author Akash Yadav
 */
class EditorEventDispatcher(
	@Volatile var editor: IDEEditor? = null,
) {
	fun dispatch(event: DocumentEvent) {
		when (event) {
			is DocumentOpenEvent -> onDocumentOpen(event)
			is DocumentChangeEvent -> onDocumentContentChange(event)
			is DocumentCloseEvent -> onDocumentClose(event)
		}

		check(eventQueue.trySend(QueuedEvent(this, event)).isSuccess) {
			"Failed to dispatch event: $event"
		}
	}

	private fun post(event: DocumentEvent) {
		// The editor is released right after it sends the close event, so that one is still due (ADFA-7904).
		if (event !is DocumentCloseEvent && editor?.isReleased != false) {
			return
		}

		EventBus.getDefault().post(event)
	}

	fun destroy() {
		editor = null
	}

	private class QueuedEvent(
		val sender: EditorEventDispatcher,
		val event: DocumentEvent,
	)

	companion object {
		private val log = LoggerFactory.getLogger(EditorEventDispatcher::class.java)

		/**
		 * Shared by all editors: a file closed in one editor and reopened in another must be reported in
		 * that order, or language servers forget the open file. A blocking queue would hold a shared
		 * Dispatchers.IO thread while it waits (ADFA-7862).
		 */
		private val eventQueue = Channel<QueuedEvent>(Channel.UNLIMITED)

		init {
			CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
				for (queued in eventQueue) {
					try {
						queued.sender.post(queued.event)
					} catch (e: Exception) {
						// One failure must not stop the events of every editor.
						log.error("Failed to dispatch editor event for {}", queued.event.file, e)
					}
				}
			}
		}
	}
}
