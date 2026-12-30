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

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.repositories.RecentProjectRepository
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecentProjectOpenCheckTest {
	@get:Rule
	val folder = TemporaryFolder()

	private class FakeRecents(
		private val listed: Set<String>,
		private val failing: Boolean = false,
	) : RecentProjectRepository {
		override suspend fun insert(recentProject: RecentProject) = error("not used")

		override suspend fun updateLanguage(
			location: String,
			language: String,
		) = error("not used")

		override suspend fun isListed(location: String): Boolean {
			check(!failing) { "database is closed" }
			return location in listed
		}

		override suspend fun allLocations() = listed

		override suspend fun updateLastModified(
			location: String,
			lastModified: String,
		) = error("not used")

		override fun observeNewest(limit: Int): Flow<List<RecentProject>> = error("not used")
	}

	private fun openable(
		listed: Set<String>,
		location: String,
	) = runBlocking { FakeRecents(listed).isOpenableFromShortcut(location, Dispatchers.Unconfined) }

	@Test
	fun `a failure reading the recent list means the project cannot be opened`() {
		val dir = folder.newFolder("app").absolutePath
		val result = runBlocking { FakeRecents(setOf(dir), failing = true).isOpenableFromShortcut(dir, Dispatchers.Unconfined) }
		assertThat(result).isFalse()
	}

	@Test
	fun `a listed project whose folder exists can be opened`() {
		val dir = folder.newFolder("app").absolutePath
		assertThat(openable(setOf(dir), dir)).isTrue()
	}

	@Test
	fun `a listed project whose folder is gone cannot be opened`() {
		val dir = folder.newFolder("gone")
		val location = dir.absolutePath
		dir.delete()
		assertThat(openable(setOf(location), location)).isFalse()
	}

	@Test
	fun `a folder that is not in the recent list cannot be opened`() {
		val dir = folder.newFolder("unlisted").absolutePath
		assertThat(openable(emptySet(), dir)).isFalse()
	}

	@Test
	fun `a listed location that is a file and not a folder cannot be opened`() {
		val file = folder.newFile("notes.txt").absolutePath
		assertThat(openable(setOf(file), file)).isFalse()
	}
}
