package com.itsaky.androidide.tooling.api.sync

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.project.AndroidModels
import com.itsaky.androidide.project.GradleModels
import com.itsaky.androidide.project.JavaModels
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File

/**
 * Tests that opening a project whose saved model names a library JAR that has since been deleted
 * (for example by Gradle pruning its transforms cache) syncs, instead of reusing that model.
 */
@RunWith(JUnit4::class)
class MissingLibraryJarSyncTest {
	@get:Rule
	val temporaryFolder = TemporaryFolder()

	private val gradleCache: File by lazy { temporaryFolder.newFolder("gradle-cache") }

	@Test
	fun `sync is not needed when every library JAR in the saved model exists`() {
		val projectDir = seedProject()
		val model =
			androidModel(
				projectDir,
				aarJar = existing("transforms/a/jars/classes.jar"),
				aarManifest = existing("transforms/a/AndroidManifest.xml"),
			)
		seedSyncFiles(projectDir, model)

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `sync is needed when an AAR compile JAR in the saved model is missing`() {
		val projectDir = seedProject()
		val missing = missing("transforms/a/jars/classes.jar")
		seedSyncFiles(projectDir, androidModel(projectDir, aarJar = missing, aarManifest = missing("transforms/a/AndroidManifest.xml")))

		assertThat(checkSyncNeeded(projectDir)).isTrue()
	}

	@Test
	fun `sync is needed when an external JAR in the saved model is missing`() {
		val projectDir = seedProject()
		val missing = missing("modules-2/b.jar")
		seedSyncFiles(projectDir, androidModel(projectDir, externalJar = missing))

		assertThat(checkSyncNeeded(projectDir)).isTrue()
	}

	@Test
	fun `sync is needed when a Java project dependency JAR in the saved model is missing`() {
		val projectDir = seedProject()
		val java =
			JavaModels.JavaProject
				.newBuilder()
				.addDependency(JavaModels.JavaDependency.newBuilder().setJarFilePath(missing("modules-2/c.jar").path))
				.build()
		val model =
			GradleModels.GradleBuild
				.newBuilder()
				.setRootProject(GradleModels.GradleProject.newBuilder().setJavaProject(java))
				.build()
		seedSyncFiles(projectDir, model)

		assertThat(checkSyncNeeded(projectDir)).isTrue()
	}

	@Test
	fun `the first missing JAR in the saved model is the one reported`() {
		val projectDir = seedProject()
		val missing = missing("modules-2/named-in-log.jar")
		seedSyncFiles(projectDir, androidModel(projectDir, externalJar = missing))

		val found = runBlocking { ProjectSyncHelper.findMissingLibraryJar(ProjectSyncHelper.cacheFileForProject(projectDir)) }

		assertThat(found).isEqualTo(missing)
	}

	@Test
	fun `a missing module build output does not force a sync`() {
		val projectDir = seedProject()
		val buildOutputs = missing("app/build/intermediates/R.jar")
		val model = androidModel(projectDir, classesJar = buildOutputs, classJar = missing("app/build/classes.jar"))
		seedSyncFiles(projectDir, model)

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a missing boot classpath JAR does not force a sync`() {
		// A sync can't restore the SDK's android.jar, so syncing for it would repeat on every open.
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(projectDir, bootJar = missing("sdk/android.jar")))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a JAR missing from an AAR whose extracted directory is still there does not force a sync`() {
		val projectDir = seedProject()
		val model =
			androidModel(
				projectDir,
				aarJar = missing("transforms/res-only/jars/classes.jar"),
				aarManifest = existing("transforms/res-only/AndroidManifest.xml"),
			)
		seedSyncFiles(projectDir, model)
		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `an unreadable project cache is left to the existing paths`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, GradleModels.GradleBuild.getDefaultInstance())
		ProjectSyncHelper.cacheFileForProject(projectDir).writeBytes(byteArrayOf(0, 1, 2, 3))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	private fun checkSyncNeeded(projectDir: File) = runBlocking { ProjectSyncHelper.checkSyncNeeded(projectDir) }

	private fun existing(path: String): File = File(gradleCache, path).apply { parentFile.mkdirs() }.also { it.writeText("x") }

	private fun missing(path: String): File = File(gradleCache, path)

	private fun androidModel(
		projectDir: File,
		aarJar: File? = null,
		aarManifest: File? = null,
		externalJar: File? = null,
		classesJar: File? = null,
		classJar: File? = null,
		bootJar: File = existing("sdk/android.jar"),
	): GradleModels.GradleBuild {
		val deps = AndroidModels.VariantDependencies.newBuilder()
		aarJar?.let {
			val data =
				AndroidModels.AndroidLibraryData
					.newBuilder()
					.addCompileJarFilePaths(it.path)
					.setManifestFilePath((aarManifest ?: existing("transforms/default/AndroidManifest.xml")).path)
			deps.putLibraries(
				"aar",
				AndroidModels.Library
					.newBuilder()
					.setKey("aar")
					.setType(AndroidModels.LibraryType.ExternalAndroidLibrary)
					.setAndroidLibraryData(data)
					.build(),
			)
		}
		externalJar?.let {
			deps.putLibraries(
				"jar",
				AndroidModels.Library
					.newBuilder()
					.setKey("jar")
					.setType(AndroidModels.LibraryType.ExternalJavaLibrary)
					.setArtifactPath(it.path)
					.build(),
			)
		}
		val android =
			AndroidModels.AndroidProject
				.newBuilder()
				.setVariantDependencies(deps)
				.addBootClassPaths(bootJar.path)
		classesJar?.let { android.setClassesJarPath(it.path) }
		classJar?.let {
			android.addVariant(
				AndroidModels.AndroidVariant
					.newBuilder()
					.setMainArtifact(AndroidModels.AndroidArtifact.newBuilder().addClassJarPaths(it.path)),
			)
		}
		return GradleModels.GradleBuild
			.newBuilder()
			.setRootProject(GradleModels.GradleProject.newBuilder().setPath(":"))
			.addSubProject(
				GradleModels.GradleProject
					.newBuilder()
					.setPath(":app")
					.setProjectDirPath(projectDir.path)
					.setAndroidProject(android),
			).build()
	}

	private fun seedProject(): File {
		val projectDir = temporaryFolder.newFolder("project")
		projectDir.resolve("build.gradle").writeText("plugins { id 'java' }")
		return projectDir
	}

	/** Write the cache and the matching sync metadata the way a completed sync leaves them. */
	private fun seedSyncFiles(
		projectDir: File,
		model: GradleModels.GradleBuild,
	) {
		val metaFile = ProjectSyncHelper.syncMetaFileForProject(projectDir)
		metaFile.parentFile.mkdirs()
		ProjectSyncHelper.writeGradleBuildSync(model, ProjectSyncHelper.cacheFileForProject(projectDir))
		val meta = runBlocking { ProjectSyncHelper.createSyncMeta(projectDir, includeChecksum = true) }
		ProjectSyncHelper.writeSyncMetaSync(meta, metaFile)
	}
}
