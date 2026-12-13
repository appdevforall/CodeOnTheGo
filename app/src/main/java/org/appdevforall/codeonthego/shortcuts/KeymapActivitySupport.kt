package org.appdevforall.codeonthego.shortcuts

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.commands.CommandRegistry
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.flashError
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("KeymapActivitySupport")

/** Builds the dispatcher every activity uses, reading the keymap in effect from [store]. */
fun keyShortcutDispatcherFor(store: KeymapStore): KeyShortcutDispatcher =
	KeyShortcutDispatcher({ store.keymap }, CommandRegistry.instance::find)

/**
 * Reloads [store] off the main thread, logs every problem found, and flashes the first one.
 *
 * Cheap when the keymap file is unchanged, so it is safe to call on every resume and document save.
 */
fun ComponentActivity.reloadKeymap(store: KeymapStore) {
	lifecycleScope.launch(Dispatchers.IO) {
		val fileName = store.userFile()?.name ?: return@launch
		val report = store.reloadIfChanged() ?: return@launch
		val first = report.problems.firstOrNull() ?: return@launch
		report.problems.forEach { log.warn("{}: {}", fileName, it.message) }
		withContext(Dispatchers.Main) {
			flashError(getString(R.string.msg_keymap_file_problem, fileName, first.message))
		}
	}
}
