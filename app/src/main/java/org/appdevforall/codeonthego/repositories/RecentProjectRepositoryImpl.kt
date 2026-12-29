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

package org.appdevforall.codeonthego.repositories

import kotlinx.coroutines.flow.Flow
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectDao

class RecentProjectRepositoryImpl(
	private val recentProjectDao: RecentProjectDao,
) : RecentProjectRepository {
	override suspend fun insert(recentProject: RecentProject) = recentProjectDao.insert(recentProject)

	override suspend fun updateLanguage(
		location: String,
		language: String,
	) = recentProjectDao.updateLanguage(location, language)

	override suspend fun isListed(location: String) = recentProjectDao.getProjectByLocation(location) != null

	override suspend fun allLocations(): Set<String> =
		recentProjectDao
			.dumpAll()
			.orEmpty()
			.map { it.location }
			.toSet()

	override fun observeNewest(limit: Int): Flow<List<RecentProject>> = recentProjectDao.observeNewest(limit)

	override suspend fun updateLastModified(
		location: String,
		lastModified: String,
	) = recentProjectDao.updateLastModified(location, lastModified)
}
