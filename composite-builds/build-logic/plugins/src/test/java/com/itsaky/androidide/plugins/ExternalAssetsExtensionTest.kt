package com.itsaky.androidide.plugins

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.plugins.extension.AssetSource
import com.itsaky.androidide.plugins.util.DownloadUtils
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class ExternalAssetsExtensionTest {
	@get:Rule
	val tmp = TemporaryFolder()

	@Before
	fun resetPruneGuard() = DownloadUtils.resetPruneGuardForTests()

	@Test
	fun staleEntryRequestedByALaterJarDependencyIsNotPruned() {
		val home = tmp.newFolder("home")
		val project =
			ProjectBuilder
				.builder()
				.withProjectDir(tmp.newFolder("project"))
				.withGradleUserHomeDir(home)
				.build()
		project.configurations.create("api")
		val cache = File(home, "cogo-external-assets")

		fun staleEntry(name: String): String {
			val sha = MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).joinToString("") { "%02x".format(it) }
			File(cache, "$sha/$name.jar").apply { parentFile.mkdirs() }.writeText(name)
			File(cache, sha).setLastModified(System.currentTimeMillis() - 31L * 24 * 60 * 60 * 1000)
			return sha
		}
		val first = staleEntry("first")
		val second = staleEntry("second")
		val unused = staleEntry("unused")
		val extension = project.objects.newInstance(ExternalAssetsExtension::class.java, project)

		for ((name, sha) in listOf("first" to first, "second" to second)) {
			extension.jarDependency(name) {
				configuration = "api"
				// Unreachable: only the cache can supply the jar, as in an offline build.
				source = AssetSource.External(File(tmp.root, "offline.jar").toURI(), sha)
			}
		}

		assertThat(File(cache, unused).exists()).isTrue()
		// Gradle closes the service when the build ends.
		val service =
			project.gradle.sharedServices.registrations
				.getByName("pruneExternalAssetCache")
				.service
				.get()
		(service as AutoCloseable).close()
		assertThat(File(cache, first).exists()).isTrue()
		assertThat(File(cache, second).exists()).isTrue()
		assertThat(File(cache, unused).exists()).isFalse()
	}
}
