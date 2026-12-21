package org.appdevforall.codeonthego.viewmodel

import android.app.Application
import android.database.SQLException
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.application
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.adapters.RecentProjectsAdapter
import org.appdevforall.codeonthego.models.ProjectFile
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectDao
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectMaintenance
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.services.builder.BuildOutputLocation
import org.appdevforall.codeonthego.templates.Language
import org.appdevforall.codeonthego.utils.FileUtils
import org.appdevforall.codeonthego.utils.canonicalProjectLocation
import org.appdevforall.codeonthego.utils.duplicateProjectDirectory
import org.appdevforall.codeonthego.utils.getCreatedTime
import org.appdevforall.codeonthego.utils.getLastModifiedTime
import org.appdevforall.codeonthego.utils.isDeletedProjectDirectory
import org.appdevforall.codeonthego.utils.readProjectLanguage
import org.appdevforall.codeonthego.utils.reconcileRecentProjectLocations
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.TreeSet

enum class SortCriteria {
	NAME,
	DATE_CREATED,
	DATE_MODIFIED,
}

data class FilterState(
	val query: String = "",
	val sort: SortCriteria? = null,
	val ascending: Boolean = true,
) {
	val hasAny: Boolean get() = sort != null || query.isNotEmpty()
}

class RecentProjectsViewModel(
	application: Application,
) : AndroidViewModel(application) {
	companion object {
		private val logger = LoggerFactory.getLogger(RecentProjectsViewModel::class.java)
		private val projectLocationReconciliationMutex = Mutex()

		@Volatile private var projectLocationsReconciled = false
		private const val LOCATION_RECONCILIATION_KEY = "recent_project_locations_reconciled"
	}

	private val _projects = MutableLiveData<List<ProjectFile>>()
	private var allProjects: List<ProjectFile> = emptyList()
	val projects: LiveData<List<ProjectFile>> = _projects
	private val _filterEvents = MutableSharedFlow<Unit>()
	val filterEvents = _filterEvents
	var didBootstrap = false
	private var currentQuery: String = ""
	private var currentSort: SortCriteria? = null
	private var isAscending: Boolean = true

	private val _filterState = MutableStateFlow(FilterState())
	val filterState: StateFlow<FilterState> = _filterState.asStateFlow()

	val currentSortCriteria: SortCriteria? get() = currentSort
	val currentSortAscending: Boolean get() = isAscending
	val hasActiveFilters: Boolean
		get() = _filterState.value.hasAny

	private val _deletionStatus = MutableSharedFlow<Boolean>(replay = 1)
	val deletionStatus = _deletionStatus.asSharedFlow()

	private val _renameStatus = MutableSharedFlow<Boolean>()
	val renameStatus = _renameStatus.asSharedFlow()

	private val _duplicateStatus = MutableSharedFlow<Boolean>()
	val duplicateStatus = _duplicateStatus.asSharedFlow()

	// Get the database and DAO instance
	private val recentProjectDatabase: RecentProjectRoomDatabase =
		RecentProjectRoomDatabase.getDatabase(application, viewModelScope)
	private val recentProjectDao: RecentProjectDao = recentProjectDatabase.recentProjectDao()

	fun loadProjects(): Job =
		viewModelScope.launch(Dispatchers.IO) {
			val projectsFromDb =
				try {
					loadProjectsFromDatabase()
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					logger.error("Failed to load recent projects", e)
					try {
						recentProjectDao.dumpAll() ?: emptyList()
					} catch (fallbackError: CancellationException) {
						throw fallbackError
					} catch (fallbackError: Exception) {
						logger.error("Failed to load recent projects after reconciliation error", fallbackError)
						emptyList()
					}
				}
			allProjects =
				withoutDeletedProjects(projectsFromDb).map { ProjectFile(it.location, it.createdAt, it.lastModified) }
			applyFilters()
		}

	private suspend fun withoutDeletedProjects(projects: List<RecentProject>): List<RecentProject> {
		val (deleted, present) = projects.partition { File(it.location).isDeletedProjectDirectory() }
		if (deleted.isNotEmpty()) {
			try {
				recentProjectDao.deleteByIds(deleted.map { it.id })
			} catch (e: SQLException) {
				logger.error("Failed to remove deleted projects from Recents", e)
			}
		}
		return present
	}

	private suspend fun loadProjectsFromDatabase(): List<RecentProject> {
		if (projectLocationsReconciled) {
			return recentProjectDao.dumpAll() ?: emptyList()
		}

		// SQLite cannot resolve filesystem aliases; reconcile legacy rows once before reading Recents.
		return projectLocationReconciliationMutex.withLock {
			if (projectLocationsReconciled) {
				return@withLock recentProjectDao.dumpAll() ?: emptyList()
			}

			val projects =
				recentProjectDatabase.withTransaction {
					val maintenanceDao = recentProjectDatabase.maintenanceDao()
					val complete = maintenanceDao.isCompleted(LOCATION_RECONCILIATION_KEY) == true
					if (!complete) {
						reconcileCanonicalProjectLocations()
						maintenanceDao.setCompleted(
							RecentProjectMaintenance(LOCATION_RECONCILIATION_KEY, completed = true),
						)
					}
					recentProjectDao.dumpAll() ?: emptyList()
				}
			projectLocationsReconciled = true
			projects
		}
	}

	private suspend fun reconcileCanonicalProjectLocations() {
		val projects = recentProjectDao.dumpAll() ?: emptyList()
		val reconciled = reconcileRecentProjectLocations(projects)
		val retainedIds = reconciled.mapTo(mutableSetOf()) { it.id }
		val duplicateIds = projects.filterNot { it.id in retainedIds }.map { it.id }
		if (duplicateIds.isNotEmpty()) {
			recentProjectDao.deleteByIds(duplicateIds)
		}
		val originalById = projects.associateBy { it.id }
		reconciled.forEach { project ->
			if (originalById[project.id] != project) {
				recentProjectDao.update(project)
			}
		}
	}

	fun notifyFiltersSaved() {
		viewModelScope.launch {
			_filterEvents.emit(Unit)
		}
	}

	private suspend fun applyFilters() {
		_filterState.value = FilterState(currentQuery, currentSort, isAscending)
		withContext(Dispatchers.Default) {
			var result = allProjects

			if (currentQuery.isNotEmpty()) {
				result = result.filter { it.name.contains(currentQuery, ignoreCase = true) }
			}

			val criteria = currentSort
			if (criteria != null) {
				result =
					when (criteria) {
						SortCriteria.NAME -> result.sortedBy { it.name.lowercase() }
						SortCriteria.DATE_CREATED -> result.sortedBy { it.createdAt }
						SortCriteria.DATE_MODIFIED -> result.sortedBy { it.lastModified }
					}
				if (!isAscending) {
					result = result.reversed()
				}
			}
			_projects.postValue(result)
		}
	}

	suspend fun onSearchQuery(query: String) {
		currentQuery = query.trim()
		applyFilters()
	}

	suspend fun onSortSelected(criteria: SortCriteria?) {
		currentSort = criteria
		applyFilters()
	}

	suspend fun onSortDirectionChanged(ascending: Boolean) {
		isAscending = ascending
		applyFilters()
	}

	suspend fun clearFilters() {
		currentSort = null
		isAscending = true
		currentQuery = ""
		applyFilters()
	}

	suspend fun clearSort() {
		currentSort = null
		isAscending = true
		applyFilters()
	}

	suspend fun getProjectByLocation(location: String): RecentProject? =
		withContext(Dispatchers.IO) {
			recentProjectDao.getProjectByLocation(File(location).canonicalProjectLocation())
		}

	fun renameTargetExists(
		project: ProjectFile,
		newName: String,
	): Boolean {
		if (newName.equals(project.name, ignoreCase = true)) return false
		val projectDirectory = File(project.path).parentFile ?: return false
		val targetPath = File(projectDirectory, newName).absolutePath
		return allProjects.any { it.path == targetPath }
	}

	fun insertProjectFromFolder(
		name: String,
		location: String,
	) = viewModelScope.launch(Dispatchers.IO) {
		val projectLocation = File(location).canonicalProjectLocation()
		// Check by location so different projects may share a name without blocking import.
		val existingProject = recentProjectDao.getProjectByLocation(projectLocation)
		if (existingProject == null) {
			val createdAt = getCreatedTime(projectLocation)
			val modifiedAt = getLastModifiedTime(projectLocation)
			val unknown = Language.Unknown.lang
			val detectedLanguage = readProjectLanguage(File(projectLocation))
			val languageToStore = if (detectedLanguage != unknown) detectedLanguage else unknown
			recentProjectDao.insert(
				RecentProject(
					location = projectLocation,
					name = name,
					createdAt = createdAt.toString(),
					lastModified = modifiedAt.toString(),
					templateName = unknown,
					language = languageToStore,
				),
			)
		}
	}

	fun deleteProject(project: ProjectFile) = deleteProjectByLocation(project.path)

	suspend fun removeProjectFromRecents(location: String) =
		withContext(Dispatchers.IO) {
			try {
				recentProjectDao.deleteByLocation(File(location).canonicalProjectLocation())
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				logger.error("Failed to remove missing project from Recents", e)
			}
		}

	/** ADFA-4930: the project's relocated build output goes with it. Call on [Dispatchers.IO]. */
	private fun removeBuildOutput(location: String) {
		val removed = BuildOutputLocation.removeTreesOf(getApplication<Application>().noBackupFilesDir, File(location))
		if (removed > 0) logger.info("Deleted {} build output tree(s) of {}", removed, location)
	}

	fun deleteProjectByLocation(location: String) =
		viewModelScope.launch {
			try {
				val success =
					withContext(Dispatchers.IO) {
						val projectLocation = File(location).canonicalProjectLocation()
						val projectToDelete =
							recentProjectDao.getProjectByLocation(projectLocation)
								?: return@withContext null
						val isDeleted = FileUtils.delete(projectToDelete.location)

						if (isDeleted) {
							recentProjectDao.deleteByLocation(projectToDelete.location)
							removeBuildOutput(projectToDelete.location)
						}
						projectToDelete.takeIf { isDeleted }
					}

				if (success != null) {
					// Update LiveData
					val currentList = _projects.value ?: emptyList()
					allProjects = allProjects.filter { it.path != success.location }
					_projects.value = currentList.filter { it.path != success.location }
					_deletionStatus.emit(true)
				} else {
					// Emit failure if files couldn't be deleted
					_deletionStatus.emit(false)
				}
			} catch (e: IOException) {
				logger.error("An I/O error occurred during project deletion", e)
				_deletionStatus.emit(false)
			} catch (e: SQLException) {
				logger.error("A database error occurred during project deletion", e)
				_deletionStatus.emit(false)
			} catch (e: SecurityException) {
				logger.error("Security error during project deletion", e)
				_deletionStatus.emit(false)
			}
			vacuumDatabase()
		}

	fun updateProject(renamedFile: RecentProjectsAdapter.RenamedFile) =
		updateProject(
			renamedFile.oldName,
			renamedFile.newName,
			renamedFile.oldPath,
			renamedFile.newPath,
		)

	fun updateProject(
		oldName: String,
		newName: String,
		oldLocation: String,
		newLocation: String,
	) = viewModelScope.launch(Dispatchers.IO) {
		try {
			val modifiedAt = System.currentTimeMillis().toString()
			val newProjectLocation = File(newLocation).canonicalProjectLocation()
			recentProjectDao.updateNameAndLocation(
				oldLocation = oldLocation,
				newName = newName,
				newLocation = newProjectLocation,
			)
			recentProjectDao.updateLastModified(
				location = newProjectLocation,
				lastModified = modifiedAt,
			)
			loadProjects()
			_renameStatus.emit(true)
		} catch (e: SQLException) {
			logger.error("Failed to update project after rename ($oldName -> $newName)", e)
			val rolledBack = File(newLocation).renameTo(File(oldLocation))
			if (rolledBack) {
				logger.info("Rolled back filesystem rename: $newLocation -> $oldLocation")
			} else {
				logger.error("Rollback failed; filesystem and DB are out of sync (disk=$newLocation, db=$oldLocation)")
			}
			_renameStatus.emit(false)
		}
	}

	/** Every name already used in the folder [project] is in, [project]'s own included; lookups ignore case. */
	suspend fun siblingNames(project: ProjectFile): Set<String> =
		withContext(Dispatchers.IO) {
			File(project.path)
				.parentFile
				?.list()
				.orEmpty()
				.toCollection(TreeSet(String.CASE_INSENSITIVE_ORDER))
		}

	/** Copies [project] to a new folder named [newName] beside it and adds the copy to Recents. */
	fun duplicateProject(
		project: ProjectFile,
		newName: String,
	) = viewModelScope.launch {
		val duplicated = withContext(Dispatchers.IO) { duplicateIntoRecents(File(project.path), newName) }
		if (duplicated) loadProjects().join()
		_duplicateStatus.emit(duplicated)
	}

	private suspend fun duplicateIntoRecents(
		source: File,
		newName: String,
	): Boolean {
		val target = File(source.parentFile, newName)
		var copied = false
		var added = false
		try {
			val original =
				recentProjectDao.getProjectByLocation(source.canonicalProjectLocation())
					?: throw IOException("$source is not in Recents")
			duplicateProjectDirectory(source, target)
			copied = true
			val location = target.canonicalProjectLocation()
			val now = System.currentTimeMillis().toString()
			recentProjectDao.deleteByLocation(location)
			recentProjectDao.insert(
				original.copy(
					id = 0,
					name = newName,
					location = location,
					createdAt = now,
					lastModified = now,
				),
			)
			added = true
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			logger.error("Failed to duplicate {} as {}", source, target, e)
		} finally {
			if (copied && !added) FileUtils.delete(target)
		}
		return added
	}

	fun updateProjectModifiedDate(location: String) =
		viewModelScope.launch(Dispatchers.IO) {
			val modifiedAt = System.currentTimeMillis()
			recentProjectDao.updateLastModified(
				location = File(location).canonicalProjectLocation(),
				lastModified = modifiedAt.toString(),
			)
			loadProjects()
		}

	fun deleteSelectedProjects(selectedLocations: List<String>) =
		viewModelScope.launch {
			if (selectedLocations.isEmpty()) {
				return@launch
			}

			var allDeletionsSucceeded = true

			try {
				withContext(Dispatchers.IO) {
					val canonicalLocations = selectedLocations.map { File(it).canonicalProjectLocation() }
					val projectsToDelete = recentProjectDao.getProjectsByLocations(canonicalLocations)
					val successfullyDeletedLocations = mutableListOf<String>()

					for (project in projectsToDelete) {
						// Delete from storage
						val isDeletedFromStorage = FileUtils.delete(project.location)

						if (isDeletedFromStorage) {
							successfullyDeletedLocations.add(project.location)
							removeBuildOutput(project.location)
						} else {
							logger.warn("Failed to delete project files from storage: ${project.location}")
							allDeletionsSucceeded = false
						}
					}

					if (successfullyDeletedLocations.isNotEmpty()) {
						// Delete from database
						recentProjectDao.deleteByLocations(successfullyDeletedLocations)
					}
				}

				vacuumDatabase()
				loadProjects()

				_deletionStatus.emit(allDeletionsSucceeded)
			} catch (e: Exception) {
				logger.error("An exception occurred during project deletion", e)
				_deletionStatus.emit(false)
			}
		}

	private suspend fun vacuumDatabase() {
		withContext(Dispatchers.IO) {
			runCatching {
				recentProjectDatabase.vacuum()
			}
		}
	}
}
