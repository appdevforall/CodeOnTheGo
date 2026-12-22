package org.appdevforall.codeonthego.viewmodel

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.git.core.GitCredentialsManager
import org.appdevforall.codeonthego.git.core.GitRepository
import org.appdevforall.codeonthego.git.core.GitRepositoryManager
import org.appdevforall.codeonthego.git.core.GitRepositoryWatcher
import org.appdevforall.codeonthego.git.core.models.GitBranch
import org.appdevforall.codeonthego.projects.IProjectManager
import org.eclipse.jgit.api.MergeResult.MergeStatus
import org.eclipse.jgit.api.PullResult
import org.eclipse.jgit.api.errors.CanceledException
import org.eclipse.jgit.api.errors.CheckoutConflictException
import org.eclipse.jgit.lib.ProgressMonitor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

@RunWith(JUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class GitBottomSheetViewModelTest {
	@get:Rule
	val instantExecutorRule = InstantTaskExecutorRule()

	@get:Rule
	val mainDispatcherRule = MainDispatcherRule()

	private val credentialsManager = mockk<GitCredentialsManager>(relaxed = true)
	private val repository = mockk<GitRepository>(relaxed = true)
	private lateinit var viewModel: GitBottomSheetViewModel

	@Before
	fun setup() {
		viewModel =
			GitBottomSheetViewModel(
				credentialsManager = credentialsManager,
				isNetworkConnected = { true },
				repository = repository,
				wipeStarted = { false },
			)
	}

	@After
	fun tearDown() {
		unmockkAll()
	}

	@Test
	fun `fetchBranches updates branches state`() =
		runTest {
			val mockBranches =
				listOf(
					GitBranch(name = "main", fullName = "refs/heads/main", isCurrent = true, isRemote = false),
					GitBranch(name = "feature", fullName = "refs/heads/feature", isCurrent = false, isRemote = false),
				)
			coEvery { repository.getBranches() } returns mockBranches

			viewModel.fetchBranches()
			advanceUntilIdle()

			assertEquals(GitBottomSheetViewModel.BranchesUiState.Success(mockBranches), viewModel.branches.value)
		}

	@Test
	fun `checkoutBranch success updates checkoutState to Success until consumed`() =
		runTest {
			coEvery { repository.checkout("feature", false, null) } returns "feature"
			coEvery { repository.getStatus() } returns mockk(relaxed = true)

			var successCalled = false
			viewModel.checkoutBranch("feature", onSuccess = { successCalled = true })
			testScheduler.advanceTimeBy(100)

			val state = viewModel.checkoutState.value
			assertTrue(state is GitBottomSheetViewModel.CheckoutUiState.Success)
			assertEquals("feature", (state as GitBottomSheetViewModel.CheckoutUiState.Success).branchName)
			assertTrue(successCalled)
			coVerify { repository.checkout("feature", false, null) }

			// The terminal state is one-shot: it must survive until the UI consumes it,
			// otherwise a view recreation would replay the toast and the file-list refresh.
			testScheduler.advanceTimeBy(3000)
			assertTrue(viewModel.checkoutState.value is GitBottomSheetViewModel.CheckoutUiState.Success)

			viewModel.resetCheckoutState()
			assertTrue(viewModel.checkoutState.value is GitBottomSheetViewModel.CheckoutUiState.Idle)
		}

	@Test
	fun `checkoutBranch conflict updates checkoutState to Conflicts until consumed`() =
		runTest {
			val conflictPaths = listOf("file1.txt", "file2.txt")
			val exception = mockk<CheckoutConflictException>(relaxed = true)
			every { exception.conflictingPaths } returns conflictPaths
			every { exception.getConflictingPaths() } returns conflictPaths
			coEvery { repository.checkout("feature", false, null) } throws exception

			viewModel.checkoutBranch("feature")
			testScheduler.advanceTimeBy(100)

			val state = viewModel.checkoutState.value
			assertTrue(state is GitBottomSheetViewModel.CheckoutUiState.Conflicts)
			assertEquals(conflictPaths, (state as GitBottomSheetViewModel.CheckoutUiState.Conflicts).conflictingPaths)

			testScheduler.advanceTimeBy(3000)
			assertTrue(viewModel.checkoutState.value is GitBottomSheetViewModel.CheckoutUiState.Conflicts)

			viewModel.resetCheckoutState()
			assertTrue(viewModel.checkoutState.value is GitBottomSheetViewModel.CheckoutUiState.Idle)
		}

	@Test
	fun `mergeBranch success updates mergeState to Success`() =
		runTest {
			val mergeResult = mockk<org.eclipse.jgit.api.MergeResult>(relaxed = true)
			every { mergeResult.mergeStatus } returns MergeStatus.FAST_FORWARD
			coEvery { repository.merge("feature-login") } returns mergeResult
			coEvery { repository.getStatus() } returns mockk(relaxed = true)

			viewModel.mergeBranch("feature-login")
			testScheduler.advanceTimeBy(100)

			val state = viewModel.mergeState.value
			assertTrue(state is GitBottomSheetViewModel.MergeUiState.Success)
			assertEquals("feature-login", (state as GitBottomSheetViewModel.MergeUiState.Success).targetBranch)
			coVerify { repository.merge("feature-login") }
		}

	@Test
	fun `mergeBranch already up to date updates mergeState to AlreadyUpToDate`() =
		runTest {
			val mergeResult = mockk<org.eclipse.jgit.api.MergeResult>(relaxed = true)
			every { mergeResult.mergeStatus } returns MergeStatus.ALREADY_UP_TO_DATE
			coEvery { repository.merge("main") } returns mergeResult

			viewModel.mergeBranch("main")
			testScheduler.advanceTimeBy(100)

			val state = viewModel.mergeState.value
			assertTrue(state is GitBottomSheetViewModel.MergeUiState.AlreadyUpToDate)
			assertEquals("main", (state as GitBottomSheetViewModel.MergeUiState.AlreadyUpToDate).targetBranch)
		}

	@Test
	fun `mergeBranch conflict updates mergeState to Conflicts`() =
		runTest {
			val mergeResult = mockk<org.eclipse.jgit.api.MergeResult>(relaxed = true)
			every { mergeResult.mergeStatus } returns MergeStatus.CONFLICTING
			coEvery { repository.merge("feature-conflict") } returns mergeResult
			val mockStatus = mockk<org.appdevforall.codeonthego.git.core.models.GitStatus>(relaxed = true)
			every { mockStatus.conflicted } returns
				listOf(
					org.appdevforall.codeonthego.git.core.models.FileChange(
						"conflicted.txt",
						org.appdevforall.codeonthego.git.core.models.ChangeType.CONFLICTED,
					),
				)
			coEvery { repository.getStatus() } returns mockStatus

			viewModel.mergeBranch("feature-conflict")
			testScheduler.advanceTimeBy(100)

			val state = viewModel.mergeState.value
			assertTrue(state is GitBottomSheetViewModel.MergeUiState.Conflicts)
			val conflictState = state as GitBottomSheetViewModel.MergeUiState.Conflicts
			assertEquals("feature-conflict", conflictState.targetBranch)
			assertEquals(listOf("conflicted.txt"), conflictState.conflictingFiles)
		}

	@Test
	fun `mergeBranch error updates mergeState to Error`() =
		runTest {
			coEvery { repository.merge("non-existent") } throws IllegalArgumentException("Branch not found")

			viewModel.mergeBranch("non-existent")
			testScheduler.advanceTimeBy(100)

			val state = viewModel.mergeState.value
			assertTrue(state is GitBottomSheetViewModel.MergeUiState.Error)
			val errorState = state as GitBottomSheetViewModel.MergeUiState.Error
			assertEquals("non-existent", errorState.targetBranch)
			assertEquals(org.appdevforall.codeonthego.resources.R.string.git_merge_failed, errorState.errorResId)
			assertEquals(listOf("non-existent"), errorState.errorArgs)
		}

	@Test
	fun `fetchBranches error updates branches state to Error`() =
		runTest {
			coEvery { repository.getBranches() } throws RuntimeException("Git error")

			viewModel.fetchBranches()
			advanceUntilIdle()

			val state = viewModel.branches.value
			assertTrue(state is GitBottomSheetViewModel.BranchesUiState.Error)
			assertEquals("Git error", (state as GitBottomSheetViewModel.BranchesUiState.Error).message)
		}

	@Test
	fun `refreshStatus preserves gitStatus when branch fetching fails`() =
		runTest {
			val mockStatus = mockk<org.appdevforall.codeonthego.git.core.models.GitStatus>(relaxed = true)
			coEvery { repository.getStatus() } returns mockStatus
			coEvery { repository.getCurrentBranch() } returns GitBranch("main", "refs/heads/main", true, false)
			coEvery { repository.getLocalCommitsCount() } returns 2
			coEvery { repository.getBranches() } throws RuntimeException("Branch failure")

			viewModel.refreshStatus()
			advanceUntilIdle()

			assertEquals(mockStatus, viewModel.gitStatus.value)
			assertEquals("main", viewModel.currentBranch.value)
			assertTrue(viewModel.branches.value is GitBottomSheetViewModel.BranchesUiState.Error)
		}

	@Test
	fun `refreshStatus cancels in-flight previous refresh job`() =
		runTest {
			val firstStatus = mockk<org.appdevforall.codeonthego.git.core.models.GitStatus>(relaxed = true)
			val secondStatus = mockk<org.appdevforall.codeonthego.git.core.models.GitStatus>(relaxed = true)

			coEvery { repository.getStatus() } coAnswers {
				delay(1000)
				firstStatus
			} andThenAnswer {
				secondStatus
			}
			coEvery { repository.getCurrentBranch() } returns GitBranch("main", "refs/heads/main", true, false)
			coEvery { repository.getLocalCommitsCount() } returns 0
			coEvery { repository.getBranches() } returns emptyList()

			val firstJob = viewModel.refreshStatus()
			val secondJob = viewModel.refreshStatus()
			advanceUntilIdle()

			assertTrue(firstJob.isCancelled)
			assertTrue(secondJob.isCompleted)
			assertEquals(secondStatus, viewModel.gitStatus.value)
		}

	@Test
	fun `initializeRepository clears currentRepository when opening fails`() =
		runTest {
			mockkObject(IProjectManager.Companion)
			val mockProjectManager = mockk<IProjectManager>(relaxed = true)
			every { mockProjectManager.projectDirPath } returns "/mock/path"
			every {
				IProjectManager.getInstance()
			} returns mockProjectManager

			mockkObject(GitRepositoryManager)
			coEvery {
				GitRepositoryManager.openRepository(any())
			} throws RuntimeException("Corrupt repository")

			viewModel.initializeRepository(force = true)
			advanceUntilIdle()

			assertEquals(null, viewModel.currentRepository)
			assertEquals(false, viewModel.isGitRepository.value)
			assertEquals(org.appdevforall.codeonthego.git.core.models.GitStatus.EMPTY, viewModel.gitStatus.value)
			assertEquals(null, viewModel.currentBranch.value)
			assertEquals(GitBottomSheetViewModel.BranchesUiState.None, viewModel.branches.value)
		}

	@Test
	fun `isProjectWatermarkEnabled reflects repository setting on refreshStatus`() =
		runTest {
			coEvery { repository.isCommitWatermarkEnabled() } returns false
			coEvery { repository.getStatus() } returns mockk(relaxed = true)

			viewModel.refreshStatus()
			advanceUntilIdle()

			assertEquals(false, viewModel.isProjectWatermarkEnabled.value)
		}

	@Test
	fun `setProjectWatermarkEnabled updates state flow and delegates to repository`() =
		runTest {
			viewModel.setProjectWatermarkEnabled(false)
			assertEquals(false, viewModel.isProjectWatermarkEnabled.value)

			advanceUntilIdle()
			coVerify { repository.setCommitWatermarkEnabled(false) }

			viewModel.setProjectWatermarkEnabled(true)
			assertEquals(true, viewModel.isProjectWatermarkEnabled.value)

			advanceUntilIdle()
			coVerify { repository.setCommitWatermarkEnabled(true) }
		}

	@Test
	fun `setProjectWatermarkEnabled rolls back state flow and invokes onError when repository write fails`() =
		runTest {
			coEvery { repository.setCommitWatermarkEnabled(false) } coAnswers {
				delay(50.milliseconds)
				throw IOException("Disk write failed")
			}

			var errorInvoked: Throwable? = null
			viewModel.setProjectWatermarkEnabled(false) { error ->
				errorInvoked = error
			}
			assertEquals(false, viewModel.isProjectWatermarkEnabled.value)

			advanceUntilIdle()

			// State flow should have rolled back to previous value (true)
			assertEquals(true, viewModel.isProjectWatermarkEnabled.value)
			assertNotNull(errorInvoked)
			assertEquals("Disk write failed", errorInvoked?.message)
		}

	@Test
	fun `rapid setProjectWatermarkEnabled calls cancel prior in-flight write and commit latest value`() =
		runTest {
			coEvery { repository.setCommitWatermarkEnabled(any()) } coAnswers {
				delay(100.milliseconds)
			}

			viewModel.setProjectWatermarkEnabled(false)
			viewModel.setProjectWatermarkEnabled(true)

			advanceUntilIdle()

			org.junit.Assert.assertEquals(true, viewModel.isProjectWatermarkEnabled.value)
			coVerify(exactly = 1) { repository.setCommitWatermarkEnabled(true) }
		}

	@Test
	fun `initGitRepository delegates to GitRepositoryManager and calls initializeRepository`() =
		runTest {
			mockkObject(IProjectManager.Companion)
			val mockProjectManager = mockk<IProjectManager>(relaxed = true)
			every { mockProjectManager.projectDirPath } returns "/mock/path"
			every { IProjectManager.getInstance() } returns mockProjectManager

			mockkObject(GitRepositoryManager)
			coEvery { GitRepositoryManager.initRepository(any()) } returns mockk(relaxed = true)

			viewModel.initGitRepository()
			advanceUntilIdle()

			coVerify { GitRepositoryManager.initRepository(File("/mock/path")) }
		}

	@Test
	fun `initGitRepository handles exceptions smoothly`() =
		runTest {
			mockkObject(IProjectManager.Companion)
			val mockProjectManager = mockk<IProjectManager>(relaxed = true)
			every { mockProjectManager.projectDirPath } returns "/mock/path"
			every { IProjectManager.getInstance() } returns mockProjectManager

			mockkObject(GitRepositoryManager)
			coEvery { GitRepositoryManager.initRepository(any()) } throws RuntimeException("Init failed")

			// Should not throw
			viewModel.initGitRepository()
			advanceUntilIdle()

			coVerify { GitRepositoryManager.initRepository(File("/mock/path")) }
		}

	@Test
	fun `watcher triggers refreshStatus when file changes occur`() =
		runTest {
			var watcherCallback: (suspend () -> Unit)? = null
			val fakeWatcher = mockk<GitRepositoryWatcher>(relaxed = true)
			val customViewModel =
				GitBottomSheetViewModel(
					credentialsManager = credentialsManager,
					isNetworkConnected = { true },
					repository = repository,
					watcherFactory = { _, _, onStateChanged ->
						watcherCallback = onStateChanged
						fakeWatcher
					},
					wipeStarted = { false },
				)

			coVerify { fakeWatcher.start() }

			coEvery { repository.getStatus() } returns mockk(relaxed = true)
			watcherCallback?.invoke()
			advanceUntilIdle()

			coVerify { repository.getStatus() }
		}

	@Test
	fun `commitChanges pauses watcher during operation and resumes after`() =
		runTest {
			val fakeWatcher = mockk<GitRepositoryWatcher>(relaxed = true)
			mockkObject(IProjectManager.Companion)
			val mockProjectManager = mockk<IProjectManager>(relaxed = true)
			every { mockProjectManager.projectDirPath } returns "/mock/path"
			every { IProjectManager.getInstance() } returns mockProjectManager

			val customViewModel =
				GitBottomSheetViewModel(
					credentialsManager = credentialsManager,
					isNetworkConnected = { true },
					repository = repository,
					watcherFactory = { _, _, _ -> fakeWatcher },
					wipeStarted = { false },
				)

			coEvery { repository.stageFiles(any()) } answers {
				verify { fakeWatcher.pause() }
			}
			coEvery { repository.commit(any(), any(), any()) } returns mockk(relaxed = true)

			customViewModel.commitChanges("test", listOf("file1.kt")) {}
			advanceUntilIdle()

			verify { fakeWatcher.pause() }
			verify { fakeWatcher.resume() }
		}

	@Test
	fun `push pauses watcher during operation and resumes after`() =
		runTest {
			val fakeWatcher = mockk<GitRepositoryWatcher>(relaxed = true)
			val customViewModel =
				GitBottomSheetViewModel(
					credentialsManager = credentialsManager,
					isNetworkConnected = { true },
					repository = repository,
					watcherFactory = { _, _, _ -> fakeWatcher },
					wipeStarted = { false },
				)

			coEvery { repository.push(any()) } answers {
				verify { fakeWatcher.pause() }
				emptyList()
			}

			customViewModel.push("user", "token")
			advanceUntilIdle()

			verify { fakeWatcher.pause() }
			verify { fakeWatcher.resume() }
		}

	private fun wipedViewModel(): GitBottomSheetViewModel {
		coEvery { repository.pull(any(), any(), any()) } returns mockk<PullResult>(relaxed = true) { every { isSuccessful } returns true }
		return GitBottomSheetViewModel(
			credentialsManager = credentialsManager,
			isNetworkConnected = { true },
			repository = repository,
			watcherFactory = { _, _, _ -> mockk(relaxed = true) },
			wipeStarted = { true },
		)
	}

	@Test
	fun `a push or pull stops once a wipe has started`() =
		runTest {
			val wiped = wipedViewModel()
			val monitors = mutableListOf<ProgressMonitor?>()
			coEvery { repository.push(any(), any(), captureNullable(monitors)) } returns emptyList()
			coEvery { repository.pull(any(), any(), captureNullable(monitors)) } returns
				mockk<PullResult>(relaxed = true) { every { isSuccessful } returns true }

			wiped.push("user", "token")
			advanceUntilIdle()
			wiped.pull("user", "token")
			advanceUntilIdle()

			assertEquals(2, monitors.size)
			assertTrue(monitors.all { it?.isCancelled == true })
		}

	@Test
	fun `a push or pull that ends after a wipe started saves no login`() =
		runTest {
			val wiped = wipedViewModel()
			coEvery { repository.push(any(), any(), any()) } returns emptyList()

			wiped.push("user", "token")
			advanceUntilIdle()
			wiped.pull("user", "token")
			advanceUntilIdle()

			coVerify(exactly = 0) { credentialsManager.saveCredentialsIfNeeded(any(), any()) }
		}

	@Test
	fun `a push or pull that ends after a wipe started shows no outcome over the disguise`() =
		runTest {
			val wiped = wipedViewModel()
			coEvery { repository.push(any(), any(), any()) } returns emptyList()

			// Read before the reset to idle runs: an outcome flashes over whatever screen is in front.
			wiped.push("user", "token")
			assertEquals(GitBottomSheetViewModel.PushUiState.Pushing, wiped.pushState.value)
			wiped.pull("user", "token")
			assertEquals(GitBottomSheetViewModel.PullUiState.Pulling, wiped.pullState.value)
			coEvery { repository.push(any(), any(), any()) } throws CanceledException("stopped")
			wiped.push("user", "token")
			assertEquals(GitBottomSheetViewModel.PushUiState.Pushing, wiped.pushState.value)
		}

	@Test
	fun `a pull stopped by a wipe takes no failure path, which logs`() =
		runTest {
			val wiped = wipedViewModel()
			coEvery { repository.pull(any(), any(), any()) } throws CanceledException("stopped")

			wiped.pull("user", "token")

			// Read before the reset to idle runs: the failure paths log the exception.
			assertEquals(GitBottomSheetViewModel.PullUiState.Pulling, wiped.pullState.value)
		}

	@Test
	fun `onCleared stops and closes repoWatcher`() =
		runTest {
			val fakeWatcher = mockk<GitRepositoryWatcher>(relaxed = true)
			val customViewModel =
				GitBottomSheetViewModel(
					credentialsManager = credentialsManager,
					isNetworkConnected = { true },
					repository = repository,
					watcherFactory = { _, _, _ -> fakeWatcher },
					wipeStarted = { false },
				)

			customViewModel.onCleared()
			verify { fakeWatcher.close() }
		}
}
