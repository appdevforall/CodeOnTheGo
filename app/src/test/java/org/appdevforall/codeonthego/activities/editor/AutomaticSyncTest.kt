package org.appdevforall.codeonthego.activities.editor

import android.content.Intent
import android.os.Looper
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.activities.editor.ProjectHandlerActivity.Companion.shouldOpenSavedModel
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.project.AndroidModels
import org.appdevforall.codeonthego.project.GradleModels
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.services.builder.GradleBuildService
import org.appdevforall.codeonthego.tooling.api.messages.InitializeProjectParams
import org.appdevforall.codeonthego.tooling.api.messages.result.InitializeResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure
import org.appdevforall.codeonthego.tooling.api.sync.ProjectSyncHelper
import org.appdevforall.codeonthego.tooling.api.sync.ProjectSyncHelper.SyncReason
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** What the editor asks the tooling server for when opening a project syncs by itself. */
@RunWith(RobolectricTestRunner::class)
@Config(application = AutomaticSyncTest.TestApp::class)
class AutomaticSyncTest {
	open class TestApp : BaseApplication()

	@get:Rule
	val temporaryFolder = TemporaryFolder()

	private val stopped = InitializeResult.Failure(Failure.BUILD_CANCELLED)
	private val failed = InitializeResult.Failure(Failure.BUILD_FAILED)
	private val requests = LinkedBlockingQueue<InitializeProjectParams>()

	@Before
	fun setUp() {
		val service = mockk<GradleBuildService>(relaxed = true)
		every { service.isToolingServerStarted() } returns true
		every { service.initializeProject(any()) } answers {
			val params = firstArg<InitializeProjectParams>()
			requests.add(params)
			// The user stops the sync; the saved model's own open is left pending.
			if (params.needsGradleSync) CompletableFuture.completedFuture(stopped) else CompletableFuture()
		}
		Lookup.getDefault().update(BuildService.KEY_BUILD_SERVICE, service)
	}

	@After
	fun tearDown() {
		Lookup.getDefault().unregister(BuildService.KEY_BUILD_SERVICE)
		unmockkAll()
	}

	@Test
	fun `stopping a sync for missing library JARs opens the project on its saved model`() {
		val activity = editorFor(projectMissingLibraryJar())

		activity.initializeProject()

		assertThat(nextRequest()?.needsGradleSync).isTrue()
		assertThat(nextRequest()?.needsGradleSync).isFalse()
	}

	@Test
	fun `an automatic sync on a cold open keeps the saved build variant`() {
		val activity = editorFor(projectMissingLibraryJar())

		activity.initializeProject()

		val sync = nextRequest()!!
		assertThat(sync.needsGradleSync).isTrue()
		assertThat(sync.androidParams.variantSelections).containsExactly(":app", "release")
	}

	@Test
	fun `a failed or stopped sync for missing library JARs opens the saved model`() {
		assertThat(shouldOpenSavedModel(SyncReason.MISSING_LIBRARY_JARS, stopped, isClosing = false)).isTrue()
		assertThat(shouldOpenSavedModel(SyncReason.MISSING_LIBRARY_JARS, failed, isClosing = false)).isTrue()
	}

	@Test
	fun `a sync the saved model can't stand in for stays failed`() {
		assertThat(shouldOpenSavedModel(SyncReason.SAVED_MODEL_UNUSABLE, failed, isClosing = false)).isFalse()
	}

	@Test
	fun `a forced sync, or the saved model's own open, stays failed`() {
		assertThat(shouldOpenSavedModel(syncReason = null, failed, isClosing = false)).isFalse()
	}

	@Test
	fun `nothing opens in an editor that is closing`() {
		assertThat(shouldOpenSavedModel(SyncReason.MISSING_LIBRARY_JARS, stopped, isClosing = true)).isFalse()
	}

	@Test
	fun `nothing opens when the tooling server never answered`() {
		assertThat(shouldOpenSavedModel(SyncReason.MISSING_LIBRARY_JARS, result = null, isClosing = false)).isFalse()
	}

	/** Built but not created: creating the full editor is beyond a JVM test. */
	private fun editorFor(projectDir: File): ProjectHandlerActivity {
		mockkObject(IProjectManager.Companion)
		every { IProjectManager.getInstance() } returns ProjectManagerImpl().apply { projectPath = projectDir.path }
		return Robolectric.buildActivity(EditorHandlerActivity::class.java, Intent()).get()
	}

	/** The next request, running the main looper meanwhile; null if none comes within 10 seconds. */
	private fun nextRequest(): InitializeProjectParams? {
		repeat(200) {
			shadowOf(Looper.getMainLooper()).idle()
			requests.poll(50, TimeUnit.MILLISECONDS)?.let { return it }
		}
		return null
	}

	/** A synced project whose only change since is that Gradle pruned an AAR's extracted directory. */
	private fun projectMissingLibraryJar(): File {
		val projectDir = temporaryFolder.newFolder("project")
		projectDir.resolve("build.gradle").writeText("plugins { id 'java' }")
		val extracted = temporaryFolder.root.resolve("caches/9.6.1/transforms/a")
		val library =
			AndroidModels.Library
				.newBuilder()
				.setKey("a")
				.setType(AndroidModels.LibraryType.ExternalAndroidLibrary)
				.setArtifactPath(temporaryFolder.newFile("a.aar").path)
				.setAndroidLibraryData(
					AndroidModels.AndroidLibraryData
						.newBuilder()
						.addCompileJarFilePaths(extracted.resolve("jars/classes.jar").path)
						.setManifestFilePath(extracted.resolve("AndroidManifest.xml").path),
				).build()
		val android =
			AndroidModels.AndroidProject
				.newBuilder()
				.setConfiguredVariantName("release")
				.setVariantDependencies(AndroidModels.VariantDependencies.newBuilder().putLibraries("a", library))
		val build =
			GradleModels.GradleBuild
				.newBuilder()
				.setRootProject(GradleModels.GradleProject.newBuilder().setPath(":"))
				.addSubProject(
					GradleModels.GradleProject
						.newBuilder()
						.setPath(":app")
						.setAndroidProject(android),
				).build()
		val metaFile = ProjectSyncHelper.syncMetaFileForProject(projectDir)
		metaFile.parentFile!!.mkdirs()
		ProjectSyncHelper.writeGradleBuildSync(build, ProjectSyncHelper.cacheFileForProject(projectDir))
		val meta = runBlocking { ProjectSyncHelper.createSyncMeta(projectDir, includeChecksum = true) }
		ProjectSyncHelper.writeSyncMetaSync(meta, metaFile)
		return projectDir
	}
}
