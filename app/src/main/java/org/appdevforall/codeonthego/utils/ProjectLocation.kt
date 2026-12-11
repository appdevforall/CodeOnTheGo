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
 *  along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.utils

import java.io.File

/**
 * Returns a stable path for identifying the same project across app entry points, or the absolute path
 * when the canonical one cannot be resolved. Catches only [Exception] and [LinkageError], so a
 * VirtualMachineError still crashes.
 */
internal fun File.canonicalProjectLocation(): String =
	try {
		canonicalPath
	} catch (e: Exception) {
		absolutePath
	} catch (e: LinkageError) {
		absolutePath
	}

internal fun File.isDeletedProjectDirectory(): Boolean {
	val parent = parentFile ?: return false
	return !exists() && parent.isDirectory && parent.canRead()
}
