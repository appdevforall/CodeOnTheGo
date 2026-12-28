package org.appdevforall.codeonthego.tooling.api.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.project.AndroidModels
import org.appdevforall.codeonthego.project.Common
import org.appdevforall.codeonthego.project.GradleModels
import org.appdevforall.codeonthego.project.JavaModels
import org.appdevforall.codeonthego.tooling.api.sync.ProjectSyncHelper.SyncReason
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File

/**
 * Tests that opening a project whose saved model names a library JAR Gradle pruned from its
 * transforms cache syncs, instead of reusing that model, and that nothing a sync can't rebuild
 * offline forces one.
 */
@RunWith(JUnit4::class)
class MissingLibraryJarSyncTest {
	@get:Rule
	val temporaryFolder = TemporaryFolder()

	private val gradleHome: File by lazy { temporaryFolder.newFolder("home", ".gradle") }

	@Test
	fun `sync is not needed when every library JAR in the saved model exists`() {
		val projectDir = seedProject()
		val jar = existing(TRANSFORMS + "a/jars/classes.jar")
		val manifest = existing(TRANSFORMS + "a/AndroidManifest.xml")
		seedSyncFiles(projectDir, androidModel(aar(jar = jar, manifest = manifest)))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `sync is needed when an AAR's transformed JARs are pruned and the AAR is still there`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(aar(jar = missing(TRANSFORMS + "a/jars/classes.jar"))))

		assertThat(checkSyncNeeded(projectDir)).isTrue()
	}

	@Test
	fun `only missing library JARs are reported as a sync the saved model can stand in for`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "a/a.jar"))))
		assertThat(syncReason(projectDir)).isEqualTo(SyncReason.MISSING_LIBRARY_JARS)

		projectDir.resolve("build.gradle").appendText("\n// changed")

		assertThat(syncReason(projectDir)).isEqualTo(SyncReason.SAVED_MODEL_UNUSABLE)
	}

	@Test
	fun `pruned transforms of an AAR whose download is gone too do not force a sync`() {
		// Rebuilding them would need the network; offline the sync fails.
		val projectDir = seedProject()
		val jar = missing(TRANSFORMS + "a/jars/classes.jar")
		seedSyncFiles(projectDir, androidModel(aar(jar = jar, artifact = missing(MODULES + "a.aar"))))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a JAR missing from an AAR whose extracted directory is still there does not force a sync`() {
		val projectDir = seedProject()
		val jar = missing(TRANSFORMS + "res-only/jars/classes.jar")
		val manifest = existing(TRANSFORMS + "res-only/AndroidManifest.xml")
		seedSyncFiles(projectDir, androidModel(aar(jar = jar, manifest = manifest)))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `sync is needed when a transformed external JAR is pruned`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(missing("caches/transforms-4/b/transformed/b.jar"))))

		assertThat(checkSyncNeeded(projectDir)).isTrue()
	}

	@Test
	fun `a pruned transformed external JAR whose download is gone too does not force a sync`() {
		// Gradle prunes unused transforms after 7 days and unused downloads after 30. Rebuilding
		// the JAR would need the network; offline the sync fails and loads no model.
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "b/b.jar"), downloaded = false)))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `an empty download directory does not count as the download`() {
		// The download's directory may outlive the JAR in it, so the JAR itself has to be there.
		val projectDir = seedProject()
		File(gradleHome, MODULES + "g/b/1/0123abcd").mkdirs()
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "b/b-1.jar"), downloaded = false, name = "b")))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a sources or javadoc JAR left in the download directory does not count as the download`() {
		// Fetched separately, they can outlive the main JAR; a sync would need the network.
		val projectDir = seedProject()
		existing(MODULES + "g/b/1/0123abcd/b-1-sources.jar")
		existing(MODULES + "g/b/1/4567cdef/b-1-javadoc.jar")
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "b/b-1.jar"), downloaded = false, name = "b")))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `another classifier JAR left in the download directory does not count as the download`() {
		// Only the file the transform read lets a sync rebuild it offline.
		val projectDir = seedProject()
		existing(MODULES + "g/b/1/0123abcd/b-1-tests.jar")
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "b/b-1.jar"), downloaded = false, name = "b")))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a classified input counts only when that classified file is there`() {
		// The model records no classifier, so the input's name comes from the transformed JAR's.
		val plainOnly = seedProject("plain-only")
		existing(MODULES + "g/b/1/0123abcd/b-1.jar")
		seedSyncFiles(plainOnly, androidModel(javaLib(missing(TRANSFORMS + "b/b-1-jdk8.jar"), downloaded = false, name = "b")))
		val classified = seedProject("classified")
		seedSyncFiles(classified, androidModel(javaLib(missing(TRANSFORMS + "c/c-1-jdk8.jar"), name = "c")))

		assertThat(checkSyncNeeded(plainOnly)).isFalse()
		assertThat(checkSyncNeeded(classified)).isTrue()
	}

	@Test
	fun `a Jetifier output counts its input without the jetified- prefix`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "b/jetified-b-1.jar"), name = "b")))

		assertThat(checkSyncNeeded(projectDir)).isTrue()
	}

	@Test
	fun `a pruned transformed external JAR without Maven coordinates does not force a sync`() {
		// With no coordinates its download can't be found, so a sync might need the network.
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "b/b.jar"), coordinates = false)))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a pruned download outside the transforms cache does not force a sync`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(missing(MODULES + "b.jar"))))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a missing local files() JAR does not force a sync`() {
		// A sync writes the same path again, so syncing for it would repeat on every open.
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(projectDir.resolve("app/libs/local.jar"))))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a Java project's dependency JAR counts only when it is a transform output`() {
		val inCache = seedProject("in-cache")
		seedSyncFiles(inCache, javaModel(missing(TRANSFORMS + "c/c.jar")))
		val outside = seedProject("outside")
		seedSyncFiles(outside, javaModel(missing(MODULES + "c.jar")))

		assertThat(checkSyncNeeded(inCache)).isTrue()
		assertThat(checkSyncNeeded(outside)).isFalse()
	}

	@Test
	fun `a Java project's pruned transform output whose download is gone too does not force a sync`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, javaModel(missing(TRANSFORMS + "c/c.jar"), downloaded = false))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `the first missing JAR in the saved model is the one reported`() {
		val projectDir = seedProject()
		val first = missing(TRANSFORMS + "first/first.jar")
		val second = missing(TRANSFORMS + "second/second.jar")
		seedSyncFiles(projectDir, androidModel(javaLib(first, key = "a"), javaLib(second, key = "b")))

		val found = runBlocking { ProjectSyncHelper.findMissingLibraryJar(ProjectSyncHelper.cacheFileForProject(projectDir)) }

		assertThat(found).isEqualTo(first)
	}

	@Test
	fun `module build outputs and the boot classpath do not force a sync`() {
		val projectDir = seedProject()
		val classesJar = projectDir.resolve("app/build/classes.jar").path
		val android =
			AndroidModels.AndroidProject
				.newBuilder()
				.addBootClassPaths(missing("sdk/android.jar").path)
				.setClassesJarPath(projectDir.resolve("app/build/intermediates/R.jar").path)
				.addVariant(
					AndroidModels.AndroidVariant
						.newBuilder()
						.setMainArtifact(AndroidModels.AndroidArtifact.newBuilder().addClassJarPaths(classesJar)),
				)
		val app =
			GradleModels.GradleProject
				.newBuilder()
				.setPath(":app")
				.setAndroidProject(android)
		seedSyncFiles(projectDir, build(subProject = app))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a missing transform output that isn't a JAR or AAR does not force a sync`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "d/res.zip"))))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `an upper-case JAR extension counts too`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, androidModel(javaLib(missing(TRANSFORMS + "e/vendor.JAR"))))

		assertThat(checkSyncNeeded(projectDir)).isTrue()
	}

	@Test
	fun `an external library without an artifact path does not force a sync`() {
		// An unset path would read as File(""), which never exists. The transforms-only rule
		// already drops it; the explicit guard is belt and braces.
		val projectDir = seedProject()
		val library =
			AndroidModels.Library
				.newBuilder()
				.setKey("no-artifact")
				.setType(AndroidModels.LibraryType.ExternalJavaLibrary)
				.build()
		seedSyncFiles(projectDir, androidModel(library))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `a project library does not force a sync`() {
		val projectDir = seedProject()
		val library =
			AndroidModels.Library
				.newBuilder()
				.setKey(":lib")
				.setType(AndroidModels.LibraryType.Project)
				.setArtifactPath(missing(TRANSFORMS + "lib/lib.jar").path)
				.build()
		seedSyncFiles(projectDir, androidModel(library))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	@Test
	fun `an Android root project is checked too`() {
		val projectDir = seedProject()
		val deps = AndroidModels.VariantDependencies.newBuilder().putLibraries("b", javaLib(missing(TRANSFORMS + "b/b.jar")))
		val android = AndroidModels.AndroidProject.newBuilder().setVariantDependencies(deps)
		val root =
			GradleModels.GradleProject
				.newBuilder()
				.setPath(":")
				.setAndroidProject(android)
		seedSyncFiles(
			projectDir,
			GradleModels.GradleBuild
				.newBuilder()
				.setRootProject(root)
				.build(),
		)

		assertThat(checkSyncNeeded(projectDir)).isTrue()
	}

	@Test
	fun `an unreadable project cache is left to the existing paths`() {
		val projectDir = seedProject()
		seedSyncFiles(projectDir, GradleModels.GradleBuild.getDefaultInstance())
		ProjectSyncHelper.cacheFileForProject(projectDir).writeBytes(byteArrayOf(0, 1, 2, 3))

		assertThat(checkSyncNeeded(projectDir)).isFalse()
	}

	private fun checkSyncNeeded(projectDir: File) = syncReason(projectDir) != null

	private fun syncReason(projectDir: File) = runBlocking { ProjectSyncHelper.checkSyncNeeded(projectDir) }

	private fun existing(path: String): File = File(gradleHome, path).apply { parentFile.mkdirs() }.also { it.writeText("x") }

	private fun missing(path: String): File = File(gradleHome, path)

	/** An external AAR: by default its download exists and its extracted directory is gone. */
	private fun aar(
		jar: File,
		manifest: File = File(jar.parentFile.parentFile, "AndroidManifest.xml"),
		artifact: File = existing(MODULES + "${jar.parentFile.parentFile.name}.aar"),
	): AndroidModels.Library =
		AndroidModels.Library
			.newBuilder()
			.setKey(jar.path)
			.setType(AndroidModels.LibraryType.ExternalAndroidLibrary)
			.setArtifactPath(artifact.path)
			.setAndroidLibraryData(
				AndroidModels.AndroidLibraryData
					.newBuilder()
					.addCompileJarFilePaths(jar.path)
					.setManifestFilePath(manifest.path),
			).build()

	/**
	 * An external JAR with Maven coordinates `g:<name>:1`, transformed into [jar]. A transform keeps
	 * its input's file name, so by default the download is `<jar name without jetified->` in
	 * `modules-2`; [downloaded] false leaves it out, as Gradle's 30-day cleanup does.
	 */
	private fun javaLib(
		jar: File,
		key: String = jar.path,
		downloaded: Boolean = true,
		coordinates: Boolean = true,
		name: String = inputNameOf(jar).substringBeforeLast('.'),
	): AndroidModels.Library {
		if (downloaded) existing(MODULES + "g/$name/1/0123abcd/${inputNameOf(jar)}")
		val library =
			AndroidModels.Library
				.newBuilder()
				.setKey(key)
				.setType(AndroidModels.LibraryType.ExternalJavaLibrary)
				.setArtifactPath(jar.path)
		if (coordinates) {
			library.setLibraryInfo(
				Common.LibraryInfo
					.newBuilder()
					.setGroup("g")
					.setName(name)
					.setVersion("1"),
			)
		}
		return library.build()
	}

	private fun inputNameOf(transformed: File): String = transformed.name.removePrefix("jetified-")

	private fun androidModel(vararg libraries: AndroidModels.Library): GradleModels.GradleBuild {
		val deps = AndroidModels.VariantDependencies.newBuilder()
		libraries.forEach { deps.putLibraries(it.key, it) }
		val android =
			AndroidModels.AndroidProject
				.newBuilder()
				.setVariantDependencies(deps)
				.addBootClassPaths(existing("sdk/android.jar").path)
		return build(
			subProject =
				GradleModels.GradleProject
					.newBuilder()
					.setPath(":app")
					.setAndroidProject(android),
		)
	}

	/** A Java module depending on `g:<jar name>:1`, transformed into [jar]; its download is in `modules-2` when [downloaded]. */
	private fun javaModel(
		jar: File,
		downloaded: Boolean = true,
	): GradleModels.GradleBuild {
		val name = jar.nameWithoutExtension
		if (downloaded) existing(MODULES + "g/$name/1/0123abcd/${jar.name}")
		val coordinates =
			Common.LibraryInfo
				.newBuilder()
				.setGroup("g")
				.setName(name)
				.setVersion("1")
		val dependency =
			JavaModels.JavaDependency
				.newBuilder()
				.setJarFilePath(jar.path)
				.setExternalLibrary(JavaModels.JavaExternalLibraryDependency.newBuilder().setLibraryInfo(coordinates))
		val java =
			JavaModels.JavaProject
				.newBuilder()
				.addDependency(dependency)
		return build(
			subProject =
				GradleModels.GradleProject
					.newBuilder()
					.setPath(":lib")
					.setJavaProject(java),
		)
	}

	private fun build(subProject: GradleModels.GradleProject.Builder): GradleModels.GradleBuild =
		GradleModels.GradleBuild
			.newBuilder()
			.setRootProject(GradleModels.GradleProject.newBuilder().setPath(":"))
			.addSubProject(subProject)
			.build()

	private fun seedProject(name: String = "project"): File {
		val projectDir = temporaryFolder.newFolder(name)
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

	private companion object {
		const val TRANSFORMS = "caches/9.6.1/transforms/"
		const val MODULES = "caches/modules-2/files-2.1/"
	}
}
