package org.appdevforall.codeonthego.viewmodel

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.models.ProjectFile
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectDao
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.utils.canonicalProjectLocation
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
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

	@Test
	fun `a duplicate is added to Recents with the original's template and language`() =
		runBlocking<Unit> {
			val original = tempFolder.newFolder("CodeOnTheGoProjects", "App").apply { resolve("settings.gradle.kts").writeText("") }
			dao.insert(
				RecentProject(
					name = "App",
					createdAt = "0",
					location = original.canonicalProjectLocation(),
					templateName = "Empty Activity",
					language = "kotlin",
				),
			)

			assertThat(duplicate(original, "App copy")).isTrue()

			val copy = File(original.parentFile, "App copy")
			assertThat(copy.resolve("settings.gradle.kts").exists()).isTrue()
			val row = dao.getProjectByLocation(copy.canonicalProjectLocation())
			assertThat(row?.name).isEqualTo("App copy")
			assertThat(row?.templateName).isEqualTo("Empty Activity")
			assertThat(row?.language).isEqualTo("kotlin")
			assertThat(loadedProjectNames()).containsExactly("App", "App copy")
		}

	@Test
	fun `a duplicate onto a name already taken changes neither the folder nor Recents`() =
		runBlocking<Unit> {
			val original = tempFolder.newFolder("CodeOnTheGoProjects", "App").apply { resolve("settings.gradle.kts").writeText("") }
			val taken = tempFolder.newFolder("CodeOnTheGoProjects", "Taken").apply { resolve("keep.txt").writeText("keep") }
			insert(original)

			assertThat(duplicate(original, "Taken")).isFalse()

			assertThat(taken.list()).asList().containsExactly("keep.txt")
			assertThat(loadedProjectNames()).containsExactly("App")
		}

	@Test
	fun `a duplicate that fails in an unexpected way reports the failure`() =
		runBlocking<Unit> {
			val original = tempFolder.newFolder("CodeOnTheGoProjects", "App").apply { resolve("settings.gradle.kts").writeText("") }
			insert(original)

			assertThat(duplicate(original, "App\u0000copy")).isFalse()

			assertThat(loadedProjectNames()).containsExactly("App")
		}

	@Test
	fun `a duplicate named like a deleted project does not take over its Recents entry`() =
		runBlocking<Unit> {
			val original = tempFolder.newFolder("CodeOnTheGoProjects", "App").apply { resolve("settings.gradle.kts").writeText("") }
			val deleted = File(original.parentFile, "Deleted")
			insert(original)
			dao.insert(
				RecentProject(
					name = "Deleted",
					createdAt = "0",
					location = deleted.canonicalProjectLocation(),
					templateName = "Old template",
					language = "java",
				),
			)

			assertThat(duplicate(original, "Deleted")).isTrue()

			val row = dao.getProjectByLocation(deleted.canonicalProjectLocation())
			assertThat(row?.templateName).isEqualTo("unknown")
			assertThat(row?.language).isEqualTo("unknown")
			assertThat(row?.createdAt).isNotEqualTo("0")
		}

	@Test
	fun `names taken beside a project include folders not in Recents and its own, in any case`() =
		runBlocking<Unit> {
			val original = tempFolder.newFolder("CodeOnTheGoProjects", "App")
			tempFolder.newFolder("CodeOnTheGoProjects", "App copy")
			insert(original)

			val taken = viewModel.siblingNames(ProjectFile(original.path, "0", "0"))

			assertThat(listOf("App copy", "app COPY", "App", "app", "App copy 2").filter { it in taken })
				.containsExactly("App copy", "app COPY", "App", "app")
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

	private suspend fun duplicate(
		project: File,
		newName: String,
	): Boolean? =
		coroutineScope {
			val status = async(Dispatchers.Unconfined) { viewModel.duplicateStatus.first() }
			finishOnMainLooper(viewModel.duplicateProject(ProjectFile(project.path, "0", "0"), newName))
			if (status.isCompleted) status.await() else null.also { status.cancel() }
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
