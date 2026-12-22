package org.appdevforall.codeonthego.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentSaveEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileCreationEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileDeletionEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileRenameEvent
import org.appdevforall.codeonthego.events.ListProjectFilesRequestEvent
import org.appdevforall.codeonthego.git.core.GitCredentialsManager
import org.appdevforall.codeonthego.git.core.GitRepository
import org.appdevforall.codeonthego.git.core.GitRepositoryManager
import org.appdevforall.codeonthego.git.core.GitRepositoryWatcher
import org.appdevforall.codeonthego.git.core.models.CommitHistoryUiState
import org.appdevforall.codeonthego.git.core.models.GitBranch
import org.appdevforall.codeonthego.git.core.models.GitStatus
import org.appdevforall.codeonthego.preferences.internal.GitPreferences
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.utils.isNetworkConnected
import org.eclipse.jgit.api.MergeResult.MergeStatus
import org.eclipse.jgit.api.PullResult
import org.eclipse.jgit.api.errors.CheckoutConflictException
import org.eclipse.jgit.api.errors.InvalidRefNameException
import org.eclipse.jgit.api.errors.RefAlreadyExistsException
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

class GitBottomSheetViewModel(
	private val credentialsManager: GitCredentialsManager,
	private val isNetworkConnected: () -> Boolean = { BaseApplication.baseInstance.isNetworkConnected() },
	repository: GitRepository? = null,
	private val watcherFactory: ((GitRepository, CoroutineScope, suspend () -> Unit) -> GitRepositoryWatcher)? = null,
	// Whether a wipe has started: a push or pull then stops, and ends with no outcome shown, no login
	// saved and nothing logged.
	private val wipeStarted: () -> Boolean = { Neutralization.isNeutralized(BaseApplication.baseInstance) },
) : ViewModel() {
	private val log = LoggerFactory.getLogger(GitBottomSheetViewModel::class.java)

	private val _gitStatus = MutableStateFlow(GitStatus.EMPTY)
	val gitStatus: StateFlow<GitStatus> = _gitStatus.asStateFlow()

	private val _currentBranch = MutableStateFlow<String?>(null)
	val currentBranch: StateFlow<String?> = _currentBranch.asStateFlow()

	private val _branches = MutableStateFlow<BranchesUiState>(BranchesUiState.None)
	val branches: StateFlow<BranchesUiState> = _branches.asStateFlow()

	private val _checkoutState = MutableStateFlow<CheckoutUiState>(CheckoutUiState.Idle)
	val checkoutState: StateFlow<CheckoutUiState> = _checkoutState.asStateFlow()

	private val _commitHistory =
		MutableStateFlow<CommitHistoryUiState>(CommitHistoryUiState.Loading)
	val commitHistory: StateFlow<CommitHistoryUiState> = _commitHistory.asStateFlow()

	private val _isGitRepository = MutableStateFlow(false)
	val isGitRepository: StateFlow<Boolean> = _isGitRepository.asStateFlow()

	private val _localCommitsCount = MutableStateFlow(0)
	val localCommitsCount: StateFlow<Int> = _localCommitsCount.asStateFlow()

	private val _pullState = MutableStateFlow<PullUiState>(PullUiState.Idle)
	val pullState: StateFlow<PullUiState> = _pullState.asStateFlow()

	private val _pushState = MutableStateFlow<PushUiState>(PushUiState.Idle)
	val pushState: StateFlow<PushUiState> = _pushState.asStateFlow()

	private val _mergeState = MutableStateFlow<MergeUiState>(MergeUiState.Idle)
	val mergeState: StateFlow<MergeUiState> = _mergeState.asStateFlow()

	private val _isProjectWatermarkEnabled = MutableStateFlow(true)
	val isProjectWatermarkEnabled: StateFlow<Boolean> = _isProjectWatermarkEnabled.asStateFlow()

	private val _watermarkError = MutableSharedFlow<Throwable>(extraBufferCapacity = 1)
	val watermarkError: SharedFlow<Throwable> = _watermarkError.asSharedFlow()

	private val _initError = MutableSharedFlow<Throwable>(extraBufferCapacity = 1)
	val initError: SharedFlow<Throwable> = _initError.asSharedFlow()

	private var initJob: Job? = null
	private var pullResetJob: Job? = null
	private var pushResetJob: Job? = null
	private var watermarkWriteJob: Job? = null

	@Volatile
	private var refreshJob: Job? = null
	internal var repoWatcher: GitRepositoryWatcher? = null
	var currentRepository: GitRepository? = repository
		private set

	init {
		EventBus.getDefault().register(this)
		if (currentRepository == null) {
			initializeRepository()
		} else {
			_isGitRepository.value = true
			startRepoWatcher(currentRepository)
		}
	}

	public override fun onCleared() {
		super.onCleared()
		EventBus.getDefault().unregister(this)
		initJob?.cancel()
		refreshJob?.cancel()
		stopRepoWatcher()
		currentRepository?.close()
	}

	private fun startRepoWatcher(repo: GitRepository?) {
		stopRepoWatcher()
		if (repo == null) return

		val watcher =
			watcherFactory?.invoke(repo, viewModelScope) { refreshStatus() }
				?: repo.createWatcher(
					scope = viewModelScope,
					debounceDelay = 1000.milliseconds,
				) {
					refreshStatus()
				}
		repoWatcher = watcher
		watcher.start()
	}

	private fun stopRepoWatcher() {
		repoWatcher?.close()
		repoWatcher = null
	}

	private suspend fun <T> withGuardedGitOperation(action: suspend () -> T): T {
		repoWatcher?.pause()
		try {
			return action()
		} finally {
			repoWatcher?.resume()
		}
	}

	/**
	 * Initializes or re-initializes the Git repository for the currently open project.
	 *
	 * When [force] is true or if the repository's root directory does not match the active
	 * project directory from [IProjectManager], any previously opened repository is closed
	 * and a new instance is initialized.
	 */
	fun initializeRepository(force: Boolean = false) {
		if (initJob?.isActive == true && !force) {
			return
		}
		initJob?.cancel()
		initJob =
			viewModelScope.launch {
				try {
					val projectDirPath = IProjectManager.getInstance().projectDirPath
					if (projectDirPath.isNullOrBlank()) {
						val previousRepo = currentRepository
						currentRepository = null
						stopRepoWatcher()
						previousRepo?.close()
						_isGitRepository.value = false
						_gitStatus.value = GitStatus.EMPTY
						_currentBranch.value = null
						_branches.value = BranchesUiState.None
						_localCommitsCount.value = 0
						_isProjectWatermarkEnabled.value = true
						return@launch
					}
					val projectDir = File(projectDirPath)
					val currentRoot = currentRepository?.rootDir
					if (force || currentRepository == null || currentRoot?.canonicalPath != projectDir.canonicalPath) {
						val previousRepo = currentRepository
						currentRepository = null
						stopRepoWatcher()
						previousRepo?.close()
						currentRepository = GitRepositoryManager.openRepository(projectDir)
						_isGitRepository.value = currentRepository != null
						startRepoWatcher(currentRepository)
					}
					_isProjectWatermarkEnabled.value = currentRepository?.isCommitWatermarkEnabled() ?: true
					refreshStatus()
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to initialize repository", e)
					val previousRepo = currentRepository
					currentRepository = null
					stopRepoWatcher()
					previousRepo?.close()
					_isGitRepository.value = false
					_gitStatus.value = GitStatus.EMPTY
					_currentBranch.value = null
					_branches.value = BranchesUiState.None
					_localCommitsCount.value = 0
					_isProjectWatermarkEnabled.value = true
				}
			}
	}

	/**
	 * Refreshes the Git status and branch state of the project.
	 * Any previous in-flight refresh job is cancelled to ensure the latest repository state is reflected.
	 * Failures while querying branches are handled separately to preserve valid status and commit count.
	 */
	fun refreshStatus(force: Boolean = false): Job {
		refreshJob?.cancel()
		val job =
			viewModelScope.launch {
				val repo = currentRepository
				if (repo == null) {
					_gitStatus.value = GitStatus.EMPTY
					_currentBranch.value = null
					_branches.value = BranchesUiState.None
					_localCommitsCount.value = 0
					_isProjectWatermarkEnabled.value = true
					return@launch
				}

				try {
					val status = repo.getStatus()
					_gitStatus.value = status
					_currentBranch.value = repo.getCurrentBranch()?.name
					_isProjectWatermarkEnabled.value = repo.isCommitWatermarkEnabled()
					getLocalCommitsCount()
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to refresh git status", e)
					_gitStatus.value = GitStatus.EMPTY
					_currentBranch.value = null
					_localCommitsCount.value = 0
				}

				try {
					_branches.value = BranchesUiState.Success(repo.getBranches())
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to fetch branches during status refresh", e)
					_branches.value = BranchesUiState.Error(e.message)
				}
			}
		refreshJob = job
		return job
	}

	/**
	 * Fetches the list of all local and remote branches from the current repository
	 * and updates the [_branches] flow with [BranchesUiState].
	 */
	fun fetchBranches() {
		viewModelScope.launch {
			_branches.value = BranchesUiState.Loading
			try {
				val repo = currentRepository
				if (repo == null) {
					_branches.value = BranchesUiState.None
					return@launch
				}
				_branches.value = BranchesUiState.Success(repo.getBranches())
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				log.error("Failed to fetch branches", e)
				_branches.value = BranchesUiState.Error(e.message)
			}
		}
	}

	/**
	 * Checks out the given [branchName].
	 *
	 * @param branchName The branch name or remote reference to switch to or create.
	 * @param createNew If true, creates a new branch.
	 * @param startPoint Optional start commit or branch name when creating a new branch.
	 * @param onSuccess Optional callback invoked when the checkout succeeds.
	 */
	fun checkoutBranch(
		branchName: String,
		createNew: Boolean = false,
		startPoint: String? = null,
		onSuccess: (() -> Unit)? = null,
	) {
		viewModelScope.launch {
			withGuardedGitOperation {
				val repository = currentRepository ?: return@withGuardedGitOperation
				_checkoutState.value = CheckoutUiState.CheckingOut
				try {
					val resolvedBranch = repository.checkout(branchName, createNew, startPoint)
					refreshStatus(force = true)
					_checkoutState.value = CheckoutUiState.Success(resolvedBranch)
					onSuccess?.invoke()
				} catch (e: CheckoutConflictException) {
					log.error("Checkout conflict occurred", e)
					_checkoutState.value = CheckoutUiState.Conflicts(e.conflictingPaths ?: emptyList())
				} catch (e: CancellationException) {
					throw e
				} catch (e: RefAlreadyExistsException) {
					log.error("Branch $branchName already exists", e)
					_checkoutState.value =
						CheckoutUiState.Error(
							errorResId = R.string.git_branch_already_exists,
							errorArgs = listOf(branchName),
						)
				} catch (e: InvalidRefNameException) {
					log.error("Invalid branch name $branchName", e)
					_checkoutState.value = CheckoutUiState.Error(errorResId = R.string.git_create_branch_invalid_name)
				} catch (e: Exception) {
					log.error("Checkout failed", e)
					_checkoutState.value = CheckoutUiState.Error()
				}
			}
		}
	}

	suspend fun getLocalCommitsCount() {
		_localCommitsCount.value = currentRepository?.getLocalCommitsCount() ?: 0
	}

	fun commitChanges(
		message: String,
		selectedPaths: List<String>,
		onSuccess: () -> Unit,
	) {
		viewModelScope.launch {
			withGuardedGitOperation {
				try {
					if (selectedPaths.isEmpty()) return@withGuardedGitOperation

					val repository = currentRepository ?: return@withGuardedGitOperation

					val projectDir = File(IProjectManager.getInstance().projectDirPath)
					val filesToStage = selectedPaths.map { File(projectDir, it) }

					repository.stageFiles(filesToStage)

					repository.commit(
						message = message,
						authorName = GitPreferences.userName,
						authorEmail = GitPreferences.userEmail,
					)

					refreshStatus(force = true)
					onSuccess()
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to commit changes", e)
				}
			}
		}
	}

	fun getCommitHistoryList() {
		viewModelScope.launch {
			_commitHistory.value = CommitHistoryUiState.Loading
			try {
				val history = currentRepository?.getHistory()
				if (history.isNullOrEmpty()) {
					_commitHistory.value = CommitHistoryUiState.Empty
				} else {
					_commitHistory.value = CommitHistoryUiState.Success(history)
				}
				getLocalCommitsCount()
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				log.error("Failed to fetch commit history", e)
				_commitHistory.value = CommitHistoryUiState.Error(e.message)
			}
		}
	}

	fun push(
		username: String?,
		token: String?,
	) {
		pushResetJob?.cancel()

		viewModelScope.launch {
			withGuardedGitOperation {
				try {
					if (!isNetworkConnected()) {
						_pushState.value = PushUiState.Error(errorResId = R.string.no_internet_connection)
						return@withGuardedGitOperation
					}

					_pushState.value = PushUiState.Pushing
					val repository = currentRepository ?: return@withGuardedGitOperation
					val credentials = buildCredentials(username, token)
					val results = repository.push(credentialsProvider = credentials, progressMonitor = StopOnWipe(wipeStarted))
					// Behind the disguise: no outcome shows over it, no login is saved and nothing is logged.
					if (wipeStarted()) return@withGuardedGitOperation
					val error =
						results
							.flatMap { it.remoteUpdates }
							.firstOrNull {
								it.status != RemoteRefUpdate.Status.OK &&
									it.status != RemoteRefUpdate.Status.UP_TO_DATE
							}

					if (error != null) {
						handlePushError(error)
						return@withGuardedGitOperation
					}

					handlePushSuccess(username, token)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					if (wipeStarted()) return@withGuardedGitOperation
					if (e.message?.contains("not authorized", ignoreCase = true) == true) {
						credentialsManager.clearCredentials()
						_pushState.value = PushUiState.Error(errorResId = R.string.repo_authorization_error)
						return@withGuardedGitOperation
					}
					_pushState.value = PushUiState.Error(e.message)
				} finally {
					pushResetJob =
						viewModelScope.launch {
							delay(3000.milliseconds)
							_pushState.value = PushUiState.Idle
						}
				}
			}
		}
	}

	private fun buildCredentials(
		username: String?,
		token: String?,
	) = if (!username.isNullOrBlank() && !token.isNullOrBlank()) {
		UsernamePasswordCredentialsProvider(username, token)
	} else {
		null
	}

	private fun handlePushError(update: RemoteRefUpdate) {
		val resId =
			if (update.status == RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD) {
				R.string.push_rejected_nonfastforward
			} else {
				R.string.unknown_error
			}
		_pushState.value =
			PushUiState.Error(
				message = update.message ?: update.status.name,
				errorResId = resId,
			)
	}

	private suspend fun handlePushSuccess(
		username: String?,
		token: String?,
	) {
		_pushState.value = PushUiState.Success
		credentialsManager.saveCredentialsIfNeeded(username, token)
		refreshStatus(force = true)
		getLocalCommitsCount()
		getCommitHistoryList()
	}

	fun pull(
		username: String?,
		token: String?,
	) {
		pullResetJob?.cancel()

		viewModelScope.launch {
			withGuardedGitOperation {
				try {
					if (!isNetworkConnected()) {
						_pullState.value = PullUiState.Error(errorResId = R.string.no_internet_connection)
						return@withGuardedGitOperation
					}

					_pullState.value = PullUiState.Pulling
					val repository = currentRepository ?: return@withGuardedGitOperation
					val credentials = buildCredentials(username, token)
					val result = repository.pull(credentialsProvider = credentials, progressMonitor = StopOnWipe(wipeStarted))
					if (wipeStarted()) return@withGuardedGitOperation

					if (!result.isSuccessful) {
						handlePullError(result)
						return@withGuardedGitOperation
					}

					handlePullSuccess(username, token)
				} catch (e: CheckoutConflictException) {
					// A wipe stopped it: say nothing, as a wipe logs nothing.
					if (wipeStarted()) return@withGuardedGitOperation
					log.error("Pull checkout conflict occurred", e)
					val paths = e.conflictingPaths?.joinToString("\n") ?: ""
					_pullState.value = PullUiState.Error(errorResId = R.string.checkout_conflict_message, errorArgs = listOf(paths))
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					if (wipeStarted()) return@withGuardedGitOperation
					log.error("Pull failed", e)
					if (e.message?.contains("not authorized", ignoreCase = true) == true) {
						credentialsManager.clearCredentials()
						_pullState.value = PullUiState.Error(errorResId = R.string.repo_authorization_error)
						return@withGuardedGitOperation
					}
					_pullState.value = PullUiState.Error(e.message)
				} finally {
					pullResetJob =
						viewModelScope.launch {
							delay(3000.milliseconds)
							_pullState.value = PullUiState.Idle
						}
				}
			}
		}
	}

	private fun handlePullError(result: PullResult) {
		val mergeStatus = result.mergeResult?.mergeStatus
		val statusName = mergeStatus?.name ?: "Unknown error"

		if (mergeStatus == MergeStatus.CONFLICTING) {
			_pullState.value = PullUiState.Conflicts()
			refreshStatus(force = true)
		} else {
			_pullState.value = PullUiState.Error("Pull failed: $statusName")
		}
	}

	private fun handlePullSuccess(
		username: String?,
		token: String?,
	) {
		_pullState.value = PullUiState.Success
		credentialsManager.saveCredentialsIfNeeded(username, token)
		refreshStatus(force = true)
		getCommitHistoryList()
	}

	fun resetPullState() {
		pullResetJob?.cancel()
		_pullState.value = PullUiState.Idle
	}

	fun resetPushState() {
		pushResetJob?.cancel()
		_pushState.value = PushUiState.Idle
	}

	/**
	 * Resets [_checkoutState] to [CheckoutUiState.Idle] once the UI has consumed a terminal state.
	 */
	fun resetCheckoutState() {
		_checkoutState.value = CheckoutUiState.Idle
	}

	/**
	 * Resets [_mergeState] to [MergeUiState.Idle] once the UI has consumed a terminal state.
	 */
	fun resetMergeState() {
		_mergeState.value = MergeUiState.Idle
	}

	/**
	 * Merges [targetBranchName] into the currently checked-out branch and updates [_mergeState].
	 *
	 * @param targetBranchName The name of the branch to merge into HEAD.
	 */
	fun mergeBranch(targetBranchName: String) {
		viewModelScope.launch {
			withGuardedGitOperation {
				val repo = currentRepository ?: return@withGuardedGitOperation
				val currentBranchName = _currentBranch.value ?: "HEAD"
				_mergeState.value = MergeUiState.Merging

				try {
					val result = repo.merge(targetBranchName)
					when (result.mergeStatus) {
						MergeStatus.FAST_FORWARD,
						MergeStatus.FAST_FORWARD_SQUASHED,
						MergeStatus.MERGED,
						MergeStatus.MERGED_SQUASHED,
						MergeStatus.MERGED_SQUASHED_NOT_COMMITTED,
						-> {
							_mergeState.value =
								MergeUiState.Success(
									targetBranch = targetBranchName,
									currentBranch = currentBranchName,
								)
							refreshStatus(force = true)
							getCommitHistoryList()
							getLocalCommitsCount()
						}

						MergeStatus.ALREADY_UP_TO_DATE -> {
							_mergeState.value = MergeUiState.AlreadyUpToDate(targetBranch = targetBranchName)
						}

						MergeStatus.CONFLICTING -> {
							val conflictingFiles = repo.getStatus().conflicted.map { it.path }
							_mergeState.value =
								MergeUiState.Conflicts(
									targetBranch = targetBranchName,
									currentBranch = currentBranchName,
									conflictingFiles = conflictingFiles,
								)
							refreshStatus(force = true)
						}

						else -> {
							log.error("Merge of $targetBranchName ended with status ${result.mergeStatus.name}")
							_mergeState.value =
								MergeUiState.Error(
									targetBranch = targetBranchName,
									errorArgs = listOf(targetBranchName),
								)
						}
					}
				} catch (e: CheckoutConflictException) {
					log.error("Merge blocked by uncommitted local changes", e)
					_mergeState.value =
						MergeUiState.Error(
							targetBranch = targetBranchName,
							errorResId = R.string.git_merge_local_changes,
							errorArgs = listOf(e.conflictingPaths?.joinToString("\n") ?: ""),
						)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to merge branch $targetBranchName", e)
					_mergeState.value =
						MergeUiState.Error(
							targetBranch = targetBranchName,
							errorArgs = listOf(targetBranchName),
						)
				}
			}
		}
	}

	/**
	 * Represents the UI state for the repository branches list.
	 */
	sealed class BranchesUiState {
		/** No repository is opened or branch listing has not been initiated. */
		object None : BranchesUiState()

		/** Branches are currently being queried asynchronously from the repository. */
		object Loading : BranchesUiState()

		/**
		 * Branches were fetched successfully.
		 *
		 * @param branches The list of available local and remote branches (can be empty).
		 */
		data class Success(
			val branches: List<GitBranch>,
		) : BranchesUiState()

		/**
		 * An error occurred while discovering or listing repository branches.
		 *
		 * @param message Human-readable error description or exception message.
		 */
		data class Error(
			val message: String? = null,
		) : BranchesUiState()
	}

	sealed class CheckoutUiState {
		object Idle : CheckoutUiState()

		object CheckingOut : CheckoutUiState()

		data class Success(
			val branchName: String,
		) : CheckoutUiState()

		data class Conflicts(
			val conflictingPaths: List<String> = emptyList(),
		) : CheckoutUiState()

		data class Error(
			val errorResId: Int = R.string.git_checkout_failed,
			val errorArgs: List<String>? = null,
		) : CheckoutUiState()
	}

	sealed class MergeUiState {
		object Idle : MergeUiState()

		object Merging : MergeUiState()

		data class Success(
			val targetBranch: String,
			val currentBranch: String,
		) : MergeUiState()

		data class AlreadyUpToDate(
			val targetBranch: String,
		) : MergeUiState()

		data class Conflicts(
			val targetBranch: String,
			val currentBranch: String,
			val conflictingFiles: List<String> = emptyList(),
		) : MergeUiState()

		data class Error(
			val targetBranch: String? = null,
			val errorResId: Int = R.string.git_merge_failed,
			val errorArgs: List<String>? = null,
		) : MergeUiState()
	}

	sealed class PullUiState {
		object Idle : PullUiState()

		object Pulling : PullUiState()

		object Success : PullUiState()

		data class Conflicts(
			val message: String? = null,
		) : PullUiState()

		data class Error(
			val message: String? = null,
			val errorResId: Int? = R.string.unknown_error,
			val errorArgs: List<String>? = null,
		) : PullUiState()
	}

	sealed class PushUiState {
		object Idle : PushUiState()

		object Pushing : PushUiState()

		object Success : PushUiState()

		data class Error(
			val message: String? = null,
			val errorResId: Int? = R.string.unknown_error,
		) : PushUiState()
	}

	@Subscribe(threadMode = ThreadMode.MAIN)
	fun onDocumentSaved(event: DocumentSaveEvent) {
		refreshStatus()
	}

	@Subscribe(threadMode = ThreadMode.MAIN)
	fun onProjectFilesChanged(event: ListProjectFilesRequestEvent) {
		refreshStatus()
	}

	@Subscribe(threadMode = ThreadMode.MAIN)
	fun onFileCreated(event: FileCreationEvent) {
		refreshStatus()
	}

	@Subscribe(threadMode = ThreadMode.MAIN)
	fun onFileDeleted(event: FileDeletionEvent) {
		refreshStatus()
	}

	@Subscribe(threadMode = ThreadMode.MAIN)
	fun onFileRenamed(event: FileRenameEvent) {
		viewModelScope.launch {
			withGuardedGitOperation {
				try {
					currentRepository?.renamePath(event.file, event.newFile)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to update git on file rename", e)
				} finally {
					refreshStatus()
				}
			}
		}
	}

	fun abortMerge(onSuccess: (() -> Unit)? = null) {
		viewModelScope.launch {
			withGuardedGitOperation {
				try {
					currentRepository?.abortMerge()
					refreshStatus(force = true)
					onSuccess?.invoke()
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to abort merge", e)
				}
			}
		}
	}

	fun resolveConflict(path: String) {
		viewModelScope.launch {
			withGuardedGitOperation {
				try {
					val repository = currentRepository ?: return@withGuardedGitOperation
					val projectDir = File(IProjectManager.getInstance().projectDirPath)
					repository.stageFiles(listOf(File(projectDir, path)))
					refreshStatus(force = true)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to resolve conflict for $path", e)
				}
			}
		}
	}

	fun setProjectWatermarkEnabled(
		enabled: Boolean,
		onError: ((Throwable) -> Unit)? = null,
	) {
		val previous = _isProjectWatermarkEnabled.value
		_isProjectWatermarkEnabled.value = enabled
		watermarkWriteJob?.cancel()
		watermarkWriteJob =
			viewModelScope.launch {
				try {
					currentRepository?.setCommitWatermarkEnabled(enabled)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					log.error("Failed to save commit watermark preference to git config", e)
					_isProjectWatermarkEnabled.value = previous
					_watermarkError.tryEmit(e)
					onError?.invoke(e)
				}
			}
	}

	fun initGitRepository() {
		viewModelScope.launch {
			try {
				val projectDirPath = IProjectManager.getInstance().projectDirPath
				if (projectDirPath.isNotBlank()) {
					GitRepositoryManager.initRepository(File(projectDirPath)).use { }
					initializeRepository(force = true)
				}
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				log.error("Failed to initialize repository", e)
				_initError.tryEmit(e)
			}
		}
	}
}
