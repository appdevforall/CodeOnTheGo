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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import java.io.File

/**
 * Whether a recent-project shortcut may open [location] (ADFA-3010): the project must still be in
 * the user's recent list, and its folder must still exist. A shortcut is a stored location that can
 * be stale, so nothing else is trusted. Reads the database and the disk, so it runs on [dispatcher];
 * any failure answers false.
 */
internal suspend fun RecentProjectRepository.isOpenableFromShortcut(
	location: String,
	dispatcher: CoroutineDispatcher = Dispatchers.IO,
): Boolean =
	try {
		withContext(dispatcher) { isListed(location) && File(location).isDirectory }
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		// A failure reading the list or the disk counts as "not there", so a tap never crashes the app.
		false
	}
