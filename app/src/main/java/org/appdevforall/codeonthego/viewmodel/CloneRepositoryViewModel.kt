package org.appdevforall.codeonthego.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.git.core.GitCredentialsManager
import org.appdevforall.codeonthego.git.core.GitRepositoryManager
import org.appdevforall.codeonthego.git.core.models.CloneRepoUiState
import org.appdevforall.codeonthego.git.core.parseGitRepositoryUrl
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.security.SecureShredder
import org.appdevforall.codeonthego.services.builder.deleteWithoutFollowingLinks
import org.appdevforall.codeonthego.utils.WipeProjectScope
import org.appdevforall.codeonthego.utils.isNetworkConnected
import org.eclipse.jgit.api.errors.TransportException
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import java.io.EOFException
import java.io.File
import java.net.UnknownHostException

class CloneRepositoryViewModel(
	application: Application,
	private val credentialsManager: GitCredentialsManager,
	// Whether a wipe has started: a clone then stops, and ends with no outcome shown and no login saved.
	private val wipeStarted: () -> Boolean = { Neutralization.isNeutralized(application) },
) : AndroidViewModel(application) {
	private val _uiState = MutableStateFlow<CloneRepoUiState>(CloneRepoUiState.Idle())
	val uiState: StateFlow<CloneRepoUiState> = _uiState.asStateFlow()

	@Volatile
	private var isCloneCancelled = false

	fun onInputChanged(
		url: String,
		path: String,
	) {
		val normalizedUrl = parseGitRepositoryUrl(url)
		val currentState = _uiState.value
		if (currentState is CloneRepoUiState.Idle) {
			_uiState.update {
				currentState.copy(
					url = url,
					localPath = path,
					isCloneButtonEnabled = normalizedUrl != null && path.isNotBlank(),
				)
			}
		} else if (currentState is CloneRepoUiState.Error) {
			_uiState.update {
				CloneRepoUiState.Idle(
					url = url,
					localPath = path,
					isCloneButtonEnabled = normalizedUrl != null && path.isNotBlank(),
				)
			}
		}
	}

	fun resetState() {
		_uiState.value = CloneRepoUiState.Idle()
	}

	fun cloneRepository(
		url: String,
		localPath: String,
		username: String? = null,
		token: String? = null,
	) {
		val normalizedUrl = parseGitRepositoryUrl(url)
		if (normalizedUrl == null) {
			_uiState.update {
				CloneRepoUiState.Error(
					url = url,
					localPath = localPath,
					errorResId = R.string.msg_invalid_url,
				)
			}
			return
		}

		isCloneCancelled = false
		val destDir = File(localPath)
		val isExistingDir = destDir.exists()
		if (isExistingDir && destDir.listFiles()?.isNotEmpty() == true) {
			_uiState.update {
				CloneRepoUiState.Error(
					url = normalizedUrl,
					localPath = localPath,
					errorResId = R.string.destination_directory_not_empty,
				)
			}
			return
		}

		if (!application.isNetworkConnected()) {
			_uiState.update {
				CloneRepoUiState.Error(
					url = normalizedUrl,
					localPath = localPath,
					errorResId = R.string.no_internet_connection,
					canRetry = true,
				)
			}
			return
		}

		viewModelScope.launch {
			var hasCloned = false
			_uiState.update {
				CloneRepoUiState.Cloning(
					url = normalizedUrl,
					localPath = localPath,
					statusTextResId = R.string.initialising_clone,
				)
			}
			try {
				val credentials =
					if (!username.isNullOrBlank() && !token.isNullOrBlank()) {
						UsernamePasswordCredentialsProvider(username, token)
					} else {
						null
					}

				val progressMonitor =
					object : ProgressMonitor {
						private var totalWork = 0
						private var completedWork = 0
						private var currentTaskTitle = ""

						override fun start(totalTasks: Int) {}

						override fun beginTask(
							title: String,
							totalWork: Int,
						) {
							this.currentTaskTitle = title
							this.totalWork = totalWork
							this.completedWork = 0
							updateProgressUI()
						}

						override fun update(completed: Int) {
							this.completedWork += completed
							updateProgressUI()
						}

						override fun endTask() {}

						// JGit runs on in this process after a wipe starts, and would write the clone
						// back into the projects folder behind the shred.
						override fun isCancelled(): Boolean = isCloneCancelled || wipeStarted()

						override fun showDuration(enabled: Boolean) {}

						private fun updateProgressUI() {
							val percentage =
								if (totalWork > 0) {
									((completedWork.toFloat() / totalWork.toFloat()) * 100).toInt()
								} else {
									0
								}

							val progressMsg =
								if (totalWork > 0) {
									"$currentTaskTitle: $percentage% -- ($completedWork/$totalWork)"
								} else {
									currentTaskTitle
								}

							_uiState.update { currentState ->
								if (currentState is CloneRepoUiState.Cloning) {
									currentState.copy(
										cloneProgress = progressMsg,
										clonePercentage = percentage,
										isCancellable = true,
										statusTextResId = if (isCloneCancelled) R.string.cancelling_clone else R.string.cloning_repo,
									)
								} else {
									currentState
								}
							}
						}
					}

				GitRepositoryManager.cloneRepository(normalizedUrl, destDir, credentials, progressMonitor)

				if (!destDir.exists()) {
					throw Exception("Destination directory was not created.")
				}

				hasCloned = true
				// Behind the disguise: no outcome shows over it and no login is saved.
				if (wipeStarted()) return@launch
				_uiState.update {
					CloneRepoUiState.Success(localPath = localPath)
				}
				credentialsManager.saveCredentialsIfNeeded(username, token)
			} catch (e: CancellationException) {
				// The screen closed: the clean-up below decides; no error is shown on a screen that is gone.
				throw e
			} catch (e: Exception) {
				// A wipe stopped it: no error shows over the disguise.
				if (wipeStarted()) return@launch
				// Error handling
				if (isCloneCancelled) {
					_uiState.update {
						CloneRepoUiState.Idle(
							url = normalizedUrl,
							localPath = localPath,
							isCloneButtonEnabled = true,
						)
					}
					return@launch
				}

				val isNetworkError = e is TransportException && e.cause is UnknownHostException
				val isConnectionDrop =
					e.cause is EOFException ||
						e.message?.contains("Unexpected end of stream") == true ||
						e.message?.contains("Software caused connection abort") == true

				val errorResId =
					when {
						isNetworkError -> R.string.no_internet_connection
						isConnectionDrop -> R.string.connection_lost
						else -> null
					}

				val errorMessage =
					if (errorResId == null) {
						e.message ?: application.getString(R.string.unknown_error)
					} else {
						null
					}

				_uiState.update {
					CloneRepoUiState.Error(
						url = normalizedUrl,
						localPath = localPath,
						errorResId = errorResId,
						errorMessage = errorMessage?.let { application.getString(R.string.clone_failed, it) },
						canRetry = true,
					)
				}
			} finally {
				// Clean up partial clone directories. Behind a wipe, finished or not, a clone in the projects
				// folder is left to the wipe's shred, and one outside, which the wipe never reaches, is
				// shredded here; not cancellable, as the disguise closes this screen. JGit itself deletes a
				// clone stopped during the fetch. With no wipe, a screen closed mid-clone keeps the clone.
				// A link in the clone never leads the delete out of it.
				val wipe = wipeStarted()
				// A clone that finished with no wipe needs nothing here: no thread hop, as before.
				if (wipe || !hasCloned) {
					withContext(if (wipe) NonCancellable + Dispatchers.IO else Dispatchers.IO) {
						val remove = if (wipe) !WipeProjectScope.isInside(destDir, projectsRoot()) else !hasCloned
						if (!remove) return@withContext
						val clone = if (isExistingDir) destDir.listFiles().orEmpty().toList() else listOf(destDir)
						clone.forEach {
							if (wipe) {
								// No cache folders: a fresh clone was never built, so a build folder in it is the repository's.
								runCatching { SecureShredder.shredTree(it) }
							} else {
								deleteWithoutFollowingLinks(it)
							}
						}
						_uiState.update {
							if (it !is CloneRepoUiState.Cloning) {
								it
							} else {
								CloneRepoUiState.Idle(
									url = normalizedUrl,
									localPath = localPath,
									isCloneButtonEnabled = true,
								)
							}
						}
					}
				}
			}
		}
	}

	fun cancelClone() {
		isCloneCancelled = true

		_uiState.update { currentState ->
			if (currentState is CloneRepoUiState.Cloning) {
				currentState.copy(statusTextResId = R.string.cancelling_clone)
			} else {
				currentState
			}
		}
	}
}
