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
import io.mockk.slot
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
import org.appdevforall.codeonthego.app.OutsideDeletes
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

	// Whether Instant Wipe allows a clone into a folder, as the view model asks it as a clone starts.
	private var allowed = true

	private val savedProjectsDir = Environment.PROJECTS_DIR

	@Before
	fun setup() {
		// Stub the connectivity check so cloneRepository() proceeds to the
		// GitRepositoryManager call these tests are actually exercising.
		mockkStatic(Context::isNetworkConnected)
		every { context.isNetworkConnected() } returns true

		mockkObject(GitRepositoryManager)
		// Where a stopped clone's delete is listed for the wipe (OutsideDeletes).
		every { context.noBackupFilesDir } returns tempFolder.newFolder("no_backup")
		viewModel = CloneRepositoryViewModel(context, credentialsManager, cloneAllowed = { allowed })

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
		Environment.PROJECTS_DIR = savedProjectsDir
		unmockkAll()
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
				GitRepositoryManager.cloneRepository(any(), any(), any(), any(), any())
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
					stopped = any(),
				)
			}
		}

	@Test
	fun `turning Instant Wipe on stops a clone outside the projects folder`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			val folder = tempFolder.newFolder("Outside")
			val monitors = mutableListOf<ProgressMonitor?>()
			coEvery { GitRepositoryManager.cloneRepository(any(), any(), any(), captureNullable(monitors), any()) } answers {
				// JGit asks the monitor whether to stop as it fetches and checks out.
				assertFalse(monitors.single()!!.isCancelled)
				RunningClones.stopOutside(Environment.PROJECTS_DIR)
				assertTrue(monitors.single()!!.isCancelled)
				throw TransportException("cancelled")
			}

			viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath)
			advanceUntilIdle()

			assertEquals(1, monitors.size)
		}

	// A clone into [folder] during which Instant Wipe is turned on when [arm]: a file it wrote, and the
	// clones that stopped, once each has ended. [screenGone]: the clone screen has closed, which cancels
	// the view model's work; JGit runs on, and the manager throws on its return. [afterStop] runs in the
	// clone once it is stopped.
	private suspend fun cloneWhileArming(
		folder: File,
		finishes: Boolean,
		screenGone: Boolean = false,
		arm: Boolean = true,
		afterStop: (fetched: File) -> Unit = {},
		checkout: () -> Unit = {},
	): Pair<File, List<RunningClones.Clone>> {
		val fetched = File(folder, "README.md")
		var stopped = emptyList<RunningClones.Clone>()
		coEvery { GitRepositoryManager.cloneRepository(any(), any(), any(), any(), any()) } answers {
			fetched.writeText("fetched")
			checkout()
			if (arm) stopped = RunningClones.stopOutside(Environment.PROJECTS_DIR)
			afterStop(fetched)
			if (screenGone) {
				viewModel.viewModelScope.cancel()
				throw CancellationException("screen gone")
			}
			if (!finishes) throw TransportException("cancelled")
			mockk()
		}
		viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath, "user", "token")
		// The clean-up deletes on the IO thread after the outcome shows: wait for the clone's work to end,
		// longer than an afterStop that waits two seconds.
		withContext(Dispatchers.Default) {
			withTimeoutOrNull(5000) {
				viewModel.viewModelScope.coroutineContext.job.children
					.forEach { it.join() }
			}
		}
		return fetched to stopped
	}

	@Test
	fun `a clone Instant Wipe stops is told to stop its transfer`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			val stopped = slot<() -> Boolean>()
			var before = true
			coEvery { GitRepositoryManager.cloneRepository(any(), any(), any(), any(), capture(stopped)) } answers {
				before = stopped.captured()
				RunningClones.stopOutside(Environment.PROJECTS_DIR)
				throw TransportException("stopped")
			}

			viewModel.cloneRepository("https://github.com/username/newproject.git", tempFolder.newFolder("Outside").absolutePath)

			assertFalse(before)
			assertTrue(stopped.captured())
		}

	@Test
	fun `what a clone Instant Wipe stops has written goes at once, while its transfer is stalled`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			val folder = tempFolder.newFolder("Outside")
			val fetched = File(folder, "README.md")
			val stalled = CountDownLatch(1)
			var goneWhileStalled = false
			coEvery { GitRepositoryManager.cloneRepository(any(), any(), any(), any(), any()) } answers {
				fetched.writeText("fetched")
				RunningClones.stopOutside(Environment.PROJECTS_DIR)
				// The transfer is stalled: no read comes back for it to fail on.
				val deadline = System.currentTimeMillis() + 2000
				while (fetched.exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
				goneWhileStalled = !fetched.exists()
				stalled.countDown()
				throw TransportException("stopped")
			}

			viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath)
			stalled.await(5, TimeUnit.SECONDS)

			assertTrue(goneWhileStalled)
		}

	@Test
	fun `a clone Instant Wipe stops is deleted, finished or not, and the screen says why`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			listOf(false, true).forEach { finishes ->
				val (fetched, stopped) = cloneWhileArming(tempFolder.newFolder("Outside$finishes"), finishes)

				assertEquals(1, stopped.size)
				assertFalse(fetched.exists())
				val state = viewModel.uiState.value as CloneRepoUiState.Error
				assertTrue(state.errorMessage!!.contains("https://github.com/username/newproject.git"))
			}
			coVerify(exactly = 0) { credentialsManager.saveCredentialsIfNeeded(any(), any()) }
		}

	@Test
	fun `a clone Instant Wipe stops is deleted even once its screen is gone`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			val folder = tempFolder.newFolder("Outside")
			val late = File(folder, "late.txt")
			// A write after the stop's own delete has run: only the clean-up as the clone ends can take it.
			val (fetched, stopped) =
				cloneWhileArming(folder, finishes = true, screenGone = true, afterStop = { fetched ->
					val deadline = System.currentTimeMillis() + 2000
					while (fetched.exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
					late.writeText("written after the stop")
				})

			assertTrue(stopped.single().ended.isCompleted)
			assertFalse(fetched.exists())
			assertFalse(late.exists())
		}

	@Test
	fun `a clone Instant Wipe stops is listed for the wipe while its work is deleted`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			mockkObject(SecureShredder)
			// What the list held at each shred.
			val listed = CopyOnWriteArrayList<List<File>>()
			every { SecureShredder.shredTree(any(), any(), any()) } answers {
				listed += OutsideDeletes.pending(context)
				callOriginal()
			}
			val folder = tempFolder.newFolder("Outside")
			var atStop = emptyList<List<File>>()
			var afterStopDelete = emptyList<File>()

			cloneWhileArming(folder, finishes = true, afterStop = { fetched ->
				// The stop's own delete, on a thread of its own, ends before the clone does; the folder stays
				// listed while the clone runs on, so this waits out the deadline unless it was taken off.
				val deadline = System.currentTimeMillis() + 2000
				while ((fetched.exists() || OutsideDeletes.pending(context).isNotEmpty()) && System.currentTimeMillis() < deadline) {
					Thread.sleep(10)
				}
				atStop = listed.toList()
				afterStopDelete = OutsideDeletes.pending(context)
				// Written after it: only the clean-up as the clone ends deletes it.
				File(folder, "late.txt").writeText("late")
			})

			val atEnd = listed.drop(atStop.size)
			assertTrue(atStop.isNotEmpty() && atStop.all { folder.absoluteFile in it })
			assertTrue(atEnd.isNotEmpty() && atEnd.all { folder.absoluteFile in it })
			// JGit may write on after the stop's delete: only the clone's end takes the folder off.
			assertTrue(folder.absoluteFile in afterStopDelete)
			assertTrue(OutsideDeletes.pending(context).isEmpty())
		}

	@Test
	fun `a clone that ends before its stop's delete does is taken off the list by that delete`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			mockkObject(SecureShredder)
			every { SecureShredder.shredTree(any(), any(), any()) } answers {
				// The stop's delete is slow: it ends only after the clone and its own delete have.
				if (Thread.currentThread().name == "StopClone") {
					val deadline = System.currentTimeMillis() + 3000
					while (viewModel.viewModelScope.coroutineContext.job.children
							.any { it.isActive } &&
						System.currentTimeMillis() < deadline
					) {
						Thread.sleep(10)
					}
				}
				callOriginal()
			}
			val folder = tempFolder.newFolder("Outside")

			val (fetched, _) = cloneWhileArming(folder, finishes = true)
			val deadline = System.currentTimeMillis() + 3000
			while (OutsideDeletes.pending(context).isNotEmpty() && System.currentTimeMillis() < deadline) {
				Thread.sleep(10)
			}

			assertFalse(fetched.exists())
			assertTrue(OutsideDeletes.pending(context).isEmpty())
		}

	@Test
	fun `a clone Instant Wipe stops goes through the wipe's delete`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			mockkObject(SecureShredder)
			val folder = tempFolder.newFolder("Outside")

			val (fetched, _) = cloneWhileArming(folder, finishes = true)

			assertFalse(fetched.exists())
			// The folder was there, empty, before the clone: what the clone wrote in it is what goes.
			verify { SecureShredder.shredTree(fetched, any(), any()) }
		}

	@Test
	fun `a clone in the projects folder runs on when Instant Wipe is turned on`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.root
			val (fetched, stopped) = cloneWhileArming(tempFolder.newFolder("Inside"), finishes = true)

			assertTrue(stopped.isEmpty())
			assertTrue(fetched.exists())
			assertTrue(viewModel.uiState.value is CloneRepoUiState.Success)
		}

	@Test
	fun `a clone into a folder Instant Wipe refuses starts stopped and is deleted`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			allowed = false
			val folder = tempFolder.newFolder("Outside")
			val monitors = mutableListOf<ProgressMonitor?>()
			coEvery { GitRepositoryManager.cloneRepository(any(), any(), any(), captureNullable(monitors), any()) } answers {
				File(folder, "README.md").writeText("fetched")
				assertTrue(monitors.single()!!.isCancelled)
				throw TransportException("cancelled")
			}

			viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath)
			withContext(Dispatchers.Default) { withTimeoutOrNull(2000) { viewModel.uiState.first { it is CloneRepoUiState.Error } } }

			assertFalse(File(folder, "README.md").exists())
		}

	@Test
	fun `a clone whose screen closes keeps what it cloned, and shows no error`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.root
			val (cloned, _) = cloneWhileArming(tempFolder.newFolder("Closed"), finishes = true, screenGone = true, arm = false)

			assertTrue(cloned.exists())
			// No error for a screen that is gone: the cancellation is not taken for a failed clone.
			assertFalse(viewModel.uiState.value is CloneRepoUiState.Error)
		}

	@Test
	fun `deleting a clone never follows a link out of it`() =
		runTest {
			Environment.PROJECTS_DIR = tempFolder.newFolder("Projects")
			val photos = tempFolder.newFolder("DCIM")
			val photo = File(photos, "photo.jpg").apply { writeText("photo") }
			// A repository can check out a link to anywhere on the phone.
			listOf(true, false).forEach { arm ->
				val folder = tempFolder.newFolder("Outside$arm")
				cloneWhileArming(folder, finishes = false, arm = arm) {
					Files.createSymbolicLink(File(folder, "docs").toPath(), photos.toPath())
				}
				assertFalse(File(folder, "README.md").exists())
				assertTrue(photo.exists())
			}
		}

	@Test
	fun `cloneRepository failure updates UI with error message`() =
		runTest {
			val folder = tempFolder.newFolder("NewProject")
			val errorMsg = "Network Timeout"

			coEvery {
				GitRepositoryManager.cloneRepository(any(), any(), any(), any(), any())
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
				GitRepositoryManager.cloneRepository(any(), any(), any(), any(), any())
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
					stopped = any(),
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
				GitRepositoryManager.cloneRepository(any(), any(), any(), any(), any())
			} returns mockk()

			viewModel.cloneRepository("https://github.com/username/newproject.git", folder.absolutePath)
			advanceUntilIdle()

			val state = viewModel.uiState.value
			assertTrue(state is CloneRepoUiState.Error)
			Assert.assertNotNull((state as CloneRepoUiState.Error).errorMessage)
			assertTrue(state.errorMessage!!.contains("Destination directory was not created"))
		}
}
