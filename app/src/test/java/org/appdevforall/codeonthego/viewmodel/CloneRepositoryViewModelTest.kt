package org.appdevforall.codeonthego.viewmodel

import android.app.Application
import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.git.core.GitCredentialsManager
import org.appdevforall.codeonthego.git.core.GitRepositoryManager
import org.appdevforall.codeonthego.git.core.models.CloneRepoUiState
import org.appdevforall.codeonthego.security.SecureShredder
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.isNetworkConnected
import org.eclipse.jgit.api.errors.TransportException
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.junit.After
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.nio.file.Files

@RunWith(JUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class CloneRepositoryViewModelTest {
	@get:Rule
	val instantExecutorRule = InstantTaskExecutorRule()

	@get:Rule
	val mainDispatcherRule = MainDispatcherRule()

	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var viewModel: CloneRepositoryViewModel
	private val context = mockk<Application>(relaxed = true)
	private val credentialsManager = mockk<GitCredentialsManager>(relaxed = true)

	// Whether a wipe has started, as the view model sees it.
	private var wiped = false

	private val savedProjectsDir = Environment.PROJECTS_DIR

	@Before
	fun setup() {
		// Stub the connectivity check so cloneRepository() proceeds to the
		// GitRepositoryManager call these tests are actually exercising.
		mockkStatic(Context::isNetworkConnected)
		every { context.isNetworkConnected() } returns true

		mockkObject(GitRepositoryManager)
		viewModel = CloneRepositoryViewModel(context, credentialsManager, wipeStarted = { wiped })

		// Mock the application string responses for error messages
		every { context.getString(any(), *anyVararg()) } answers {
			val varargs = it.invocation.args[1] as Array<*>
			"Clone failed: ${varargs[0]}"
		}
	}

	@After
	fun tearDown() {
		// A clone's clean-up returns from the IO thread to the main dispatcher, which the rule resets
		// after this: let it finish first, or it fails a later test.
		runBlocking {
			withTimeoutOrNull(2000) {
				viewModel.viewModelScope.coroutineContext.job.children
					.forEach { it.join() }
			}
		}
		unmockkAll()
		Environment.PROJECTS_DIR = savedProjectsDir
	}

	@Test
	fun `initial state should be empty and clone button disabled`() {
		val state = viewModel.uiState.value
		assertTrue(state is CloneRepoUiState.Idle)
		assertEquals("", (state as CloneRepoUiState.Idle).url)
		assertEquals("", state.localPath)
		assertFalse(state.isCloneButtonEnabled)
	}

	@Test
	fun `when state is reset, values are cleared`() {
		viewModel.onInputChanged(
			url = "https://github.com/user/repo.git",
			path = "/sdcard/path",
		)

		viewModel.resetState()

		val state = viewModel.uiState.value
		assertTrue(state is CloneRepoUiState.Idle)
		assertEquals("", (state as CloneRepoUiState.Idle).url)
		assertEquals("", state.localPath)
		assertFalse(state.isCloneButtonEnabled)
	}

	@Test
	fun `when input is valid, clone button is enabled`() {
		viewModel.onInputChanged(
			url = "https://github.com/user/repo.git",
			path = "/sdcard/path",
		)

		val state = viewModel.uiState.value
		assertTrue(state is CloneRepoUiState.Idle)
		assertTrue((state as CloneRepoUiState.Idle).isCloneButtonEnabled)
	}

	@Test
	fun `when input is invalid, clone button is disabled`() {
		viewModel.onInputChanged(
			url = "",
			path = "",
		)

		val state = viewModel.uiState.value
		assertTrue(state is CloneRepoUiState.Idle)
		assertFalse((state as CloneRepoUiState.Idle).isCloneButtonEnabled)
	}

	@Test
	fun `cloning into non-empty directory sets error status`() {
		val folder = tempFolder.newFolder("existing_repo")
		File(folder, "keep.me").createNewFile()

		viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath)

		val state = viewModel.uiState.value
		assertTrue(state is CloneRepoUiState.Error)
		assertEquals(R.string.destination_directory_not_empty, (state as CloneRepoUiState.Error).errorResId)
	}

	@Test
	fun `cloneRepository success updates UI state correctly`() =
		runTest {
			val folder = tempFolder.newFolder("NewProject")
			val url = "https://github.com/username/newproject.git"

			coEvery {
				GitRepositoryManager.cloneRepository(any(), any(), any(), any())
			} returns mockk()

			viewModel.cloneRepository(url, folder.absolutePath)
			advanceUntilIdle()

			val state = viewModel.uiState.value
			assertTrue(state is CloneRepoUiState.Success)
			assertEquals(folder.absolutePath, (state as CloneRepoUiState.Success).localPath)

			coVerify(exactly = 1) {
				GitRepositoryManager.cloneRepository(
					url = url,
					destDir = any(),
					credentialsProvider = null,
					progressMonitor = any(),
				)
			}
		}

	@Test
	fun `a clone stops once a wipe has started`() =
		runTest {
			val folder = tempFolder.newFolder("NewProject")
			val monitors = mutableListOf<ProgressMonitor?>()
			coEvery { GitRepositoryManager.cloneRepository(any(), any(), any(), captureNullable(monitors)) } returns mockk()

			viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath)
			advanceUntilIdle()

			// JGit asks the monitor whether to stop as it fetches and checks out.
			wiped = true
			assertTrue(monitors.single()!!.isCancelled)
		}

	// A clone the wipe overtakes, finished or stopped, into [folder]: a file it wrote, and whether its
	// cleanup ran. A cleanup deletes on the IO thread, then settles the state to idle; it is given real
	// time to, so it neither races the asserts nor outlives the test.
	// [screenGone]: the clone screen has closed, as the disguise closes it, which cancels the view
	// model's work; JGit runs on, and the manager throws on its return.
	private suspend fun cloneOvertakenByWipe(
		folder: File,
		finishes: Boolean,
		screenGone: Boolean = false,
		wipe: Boolean = true,
		checkout: () -> Unit = {},
	): Pair<File, Boolean> {
		val fetched = File(folder, "README.md")
		coEvery { GitRepositoryManager.cloneRepository(any(), any(), any(), any()) } answers {
			fetched.writeText("fetched")
			checkout()
			if (wipe) wiped = true
			if (screenGone) {
				viewModel.viewModelScope.cancel()
				throw CancellationException("screen gone")
			}
			if (!finishes) throw TransportException("cancelled")
			mockk()
		}
		viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath, "user", "token")
		val cleaned =
			withContext(Dispatchers.Default) {
				withTimeoutOrNull(1000) { viewModel.uiState.first { it is CloneRepoUiState.Idle } } != null
			}
		return fetched to cleaned
	}

	@Test
	fun `a clone that ends after a wipe started saves no login and shows no outcome`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.root
			val (cloned, cleaned) = cloneOvertakenByWipe(tempFolder.newFolder("NewProject"), finishes = true)

			coVerify(exactly = 0) { credentialsManager.saveCredentialsIfNeeded(any(), any()) }
			// The clone screen flashes its outcome over whatever screen is in front.
			assertTrue(viewModel.uiState.value is CloneRepoUiState.Cloning)
			// In the projects folder it stays, for the wipe to shred: a plain delete would leave it on the flash.
			assertFalse(cleaned)
			assertTrue(cloned.exists())
		}

	@Test
	fun `a clone a wipe stops in the projects folder shows no error and is left to the shred`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.root
			val (fetched, cleaned) = cloneOvertakenByWipe(tempFolder.newFolder("NewProject"), finishes = false)

			assertFalse(viewModel.uiState.value is CloneRepoUiState.Error)
			assertFalse(cleaned)
			assertTrue(fetched.exists())
		}

	@Test
	fun `a clone the wipe overtakes outside the projects folder is deleted, finished or not`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			// Started there before Instant Wipe was on: the wipe never reaches it.
			val (stopped, _) = cloneOvertakenByWipe(tempFolder.newFolder("Stopped"), finishes = false)
			assertFalse(stopped.exists())

			wiped = false
			val (finished, _) = cloneOvertakenByWipe(tempFolder.newFolder("Finished"), finishes = true)
			assertFalse(finished.exists())
		}

	@Test
	fun `a clone outside the projects folder is deleted behind a wipe even once its screen is gone`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			val (fetched, _) = cloneOvertakenByWipe(tempFolder.newFolder("Outside"), finishes = true, screenGone = true)
			assertFalse(fetched.exists())
		}

	@Test
	fun `a clone the wipe overtakes outside the projects folder is overwritten, not only deleted`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			mockkObject(SecureShredder)
			val (fetched, _) = cloneOvertakenByWipe(tempFolder.newFolder("Outside"), finishes = true)
			assertFalse(fetched.exists())
			verify { SecureShredder.shredTree(fetched, any(), any()) }
		}

	@Test
	fun `with no wipe, a clone whose screen closes keeps what it cloned`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.root
			val (cloned, _) = cloneOvertakenByWipe(tempFolder.newFolder("Hidden"), finishes = true, screenGone = true, wipe = false)
			assertTrue(cloned.exists())
			// No error for a screen that is gone: the cancellation is not taken for a failed clone.
			assertFalse(viewModel.uiState.value is CloneRepoUiState.Error)
		}

	@Test
	fun `deleting a clone the wipe overtakes never follows a link out of it`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			val photos = tempFolder.newFolder("DCIM")
			val photo = File(photos, "photo.jpg").apply { writeText("photo") }
			val folder = tempFolder.newFolder("Outside")
			// A repository can check out a link to anywhere on the phone.
			val (fetched, _) =
				cloneOvertakenByWipe(folder, finishes = true) {
					Files.createSymbolicLink(File(folder, "docs").toPath(), photos.toPath())
				}
			assertFalse(fetched.exists())
			assertTrue(photo.exists())
		}

	@Test
	fun `cloneRepository failure updates UI with error message`() =
		runTest {
			val folder = tempFolder.newFolder("NewProject")
			val errorMsg = "Network Timeout"

			coEvery {
				GitRepositoryManager.cloneRepository(any(), any(), any(), any())
			} throws Exception(errorMsg)

			viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath)
			advanceUntilIdle()

			val state = viewModel.uiState.value
			assertTrue(state is CloneRepoUiState.Error)
			Assert.assertNotNull((state as CloneRepoUiState.Error).errorMessage)
			assertTrue(state.errorMessage!!.contains(errorMsg))
		}

	@Test
	fun `test clone repository with auth is successful`() =
		runTest {
			val folder = tempFolder.newFolder("AuthProject")
			val url = "https://github.com/username/newproject.git"

			coEvery {
				GitRepositoryManager.cloneRepository(any(), any(), any(), any())
			} returns mockk()

			viewModel.cloneRepository(
				url = url,
				localPath = folder.absolutePath,
				username = "username",
				token = "token",
			)
			advanceUntilIdle()

			val state = viewModel.uiState.value
			assertTrue(state is CloneRepoUiState.Success)

			coVerify(exactly = 1) {
				GitRepositoryManager.cloneRepository(
					url = url,
					destDir = folder,
					credentialsProvider = ofType(UsernamePasswordCredentialsProvider::class),
					progressMonitor = any(),
				)
			}
		}

	@Test
	fun `cloneRepository when offline sets error state with retry`() {
		every { context.isNetworkConnected() } returns false

		viewModel.cloneRepository("https://github.com/username/newproject.git", tempFolder.newFolder("OfflineProject").absolutePath)

		val state = viewModel.uiState.value
		assertTrue(state is CloneRepoUiState.Error)
		assertEquals(R.string.no_internet_connection, (state as CloneRepoUiState.Error).errorResId)
		assertTrue(state.canRetry)
	}

	@Test
	fun `cloneRepository fails if destination directory does not exist after clone`() =
		runTest {
			val folder = File(tempFolder.root, "MissingFolder")

			coEvery {
				GitRepositoryManager.cloneRepository(any(), any(), any(), any())
			} returns mockk()

			viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath)
			advanceUntilIdle()

			val state = viewModel.uiState.value
			assertTrue(state is CloneRepoUiState.Error)
			Assert.assertNotNull((state as CloneRepoUiState.Error).errorMessage)
			assertTrue(state.errorMessage!!.contains("Destination directory was not created"))
		}
}
