package org.appdevforall.codeonthego.viewmodel

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectDao
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.utils.canonicalProjectLocation
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class RecentProjectsViewModelTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var viewModel: RecentProjectsViewModel
	private lateinit var dao: RecentProjectDao

	@Before
	fun setUp() {
		val application = ApplicationProvider.getApplicationContext<Application>()
		viewModel = RecentProjectsViewModel(application)
		dao = RecentProjectRoomDatabase.getDatabase(application, viewModel.viewModelScope).recentProjectDao()
		runBlocking { dao.deleteAll() }
	}

	@Test
	fun `a project deleted from storage is dropped from Recents and from the database`() =
		runBlocking<Unit> {
			val projectsRoot = tempFolder.newFolder("CodeOnTheGoProjects")
			insert(File(projectsRoot, "Kept").apply { mkdirs() })
			insert(File(projectsRoot, "Deleted"))

			assertThat(loadedProjectNames()).containsExactly("Kept")
			assertThat(dao.dumpAll().orEmpty().map { it.name }).containsExactly("Kept")
		}

	@Test
	fun `a project whose parent folder is unavailable stays in Recents`() =
		runBlocking<Unit> {
			val unmountedVolume = File(tempFolder.root, "unmounted-sd-card")
			insert(File(unmountedVolume, "OnCard"))

			assertThat(loadedProjectNames()).containsExactly("OnCard")
			assertThat(dao.dumpAll().orEmpty().map { it.name }).containsExactly("OnCard")
		}

	@Test
	fun `deleting a project removes a link inside it but not the files the link points to`() =
		runBlocking<Unit> {
			val kept = fileOutsideProjects()
			val project = projectLinkingTo(kept.parentFile, "Linked")
			insert(project)

			finishOnMainLooper(viewModel.deleteProjectByLocation(project.path))

			assertThat(project.exists()).isFalse()
			assertThat(kept.exists()).isTrue()
		}

	@Test
	fun `deleting selected projects removes links inside them but not the files they point to`() =
		runBlocking<Unit> {
			val kept = fileOutsideProjects()
			val project = projectLinkingTo(kept.parentFile, "Linked")
			insert(project)

			finishOnMainLooper(viewModel.deleteSelectedProjects(listOf(project.path)))

			assertThat(project.exists()).isFalse()
			assertThat(kept.exists()).isTrue()
		}

	private fun fileOutsideProjects(): File = tempFolder.newFolder("elsewhere").resolve("keep.txt").apply { writeText("keep") }

	private fun projectLinkingTo(
		target: File,
		name: String,
	): File =
		tempFolder.newFolder("CodeOnTheGoProjects", name).apply {
			resolve("settings.gradle.kts").writeText("")
			Files.createSymbolicLink(resolve("shared").toPath(), target.toPath())
		}

	private fun finishOnMainLooper(job: Job) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (!job.isCompleted) {
			check(System.nanoTime() < deadline) { "Timed out waiting for $job" }
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}

	private suspend fun insert(projectDir: File) {
		dao.insert(
			RecentProject(
				name = projectDir.name,
				createdAt = "0",
				location = projectDir.canonicalProjectLocation(),
			),
		)
	}

	private suspend fun loadedProjectNames(): List<String> {
		viewModel.loadProjects().join()
		shadowOf(Looper.getMainLooper()).idle()
		return viewModel.projects.value
			.orEmpty()
			.map { it.name }
	}
}
