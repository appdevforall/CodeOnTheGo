package com.itsaky.androidide.plugins.tasks

import com.google.common.truth.Truth.assertThat
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The assetsSkip property lets a build keep a local copy of some assets; a name it does not
 * recognise is a typo that would silently skip nothing, so it fails the build instead.
 */
class DevAssetsDownloadTaskTest {
	@get:Rule
	val tmp = TemporaryFolder()

	// An unroutable URL: any attempt to download it would fail the test.
	private val sdk = Asset("assets/sdk.zip", "http://0.0.0.0:9/sdk.zip")

	private fun task(skippedPaths: List<String>): DevAssetsDownloadTask {
		val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
		return project.tasks
			.register("download", DevAssetsDownloadTask::class.java) {
				assets.set(listOf(sdk))
				skipped.set(skippedPaths)
				rootDir.set(project.layout.projectDirectory)
			}.get()
	}

	@Test
	fun `fails on an assetsSkip name that is not one of its assets`() {
		val error = assertThrows(GradleException::class.java) { task(listOf("assets/typo.zip")).download() }

		assertThat(error).hasMessageThat().contains("assets/typo.zip")
	}

	@Test
	fun `leaves a skipped asset alone without contacting the server`() {
		val task = task(listOf(sdk.localPath))
		val local = File(task.rootDir.get().asFile, sdk.localPath)

		task.download()

		assertThat(local.exists()).isFalse()
	}
}
