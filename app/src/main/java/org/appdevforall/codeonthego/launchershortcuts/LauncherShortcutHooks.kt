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

package org.appdevforall.codeonthego.launchershortcuts

import org.appdevforall.codeonthego.deeplink.PendingDeepLinkOpen
import org.slf4j.LoggerFactory

/**
 * What Instant Hide's conceal and reveal hooks do for the launcher shortcuts (ADFA-7375), registered by
 * `IDEApplication`. The parts are looked up when a hook runs, not when it is registered: Koin may not be
 * started yet then.
 */
internal class LauncherShortcutHooks(
	private val publisher: () -> AppShortcutPublisher,
	private val pendingOpen: () -> PendingDeepLinkOpen,
) {
	/**
	 * Drops a project switch the editor holds, which would open as the hide closes the editor, and conceals.
	 * [quiet] drops the failure logs, for a real wipe: their stack traces would name the wipe.
	 */
	fun conceal(quiet: Boolean = false) {
		runCatching { pendingOpen().supersede() }
			.onFailure { if (!quiet) logger.warn("Could not drop the pending project switch", it) }
		runCatching { publisher().conceal(quiet) }
			.onFailure { if (!quiet) logger.warn("Could not conceal the launcher shortcuts", it) }
	}

	fun reveal() {
		runCatching { publisher().reveal() }
			.onFailure { logger.warn("Could not restore the launcher shortcuts", it) }
	}

	private companion object {
		private val logger = LoggerFactory.getLogger(LauncherShortcutHooks::class.java)
	}
}
