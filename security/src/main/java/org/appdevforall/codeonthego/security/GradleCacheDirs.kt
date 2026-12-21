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
package org.appdevforall.codeonthego.security

import java.io.File

/**
 * The folders Gradle writes inside a project, which Instant Wipe plain-deletes instead of overwriting
 * (ADFA-6510): they hold only what a build regenerates, and overwriting them would slow the wipe.
 */
object GradleCacheDirs {
	private val NAMES = setOf("build", ".gradle")
	private val SCRIPTS = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")

	/**
	 * Whether [dir] is a `build` or `.gradle` folder that Gradle made: beside a Gradle build or settings
	 * script, and holding none itself. The name alone is not enough: a source package or a project named
	 * `build` holds the user's source, and so does a module named `build`, which has its own script.
	 */
	fun isCache(dir: File): Boolean {
		if (dir.name !in NAMES || !dir.isDirectory) return false
		val parent = dir.parentFile ?: return false
		return SCRIPTS.any { File(parent, it).isFile } && SCRIPTS.none { File(dir, it).isFile }
	}
}
