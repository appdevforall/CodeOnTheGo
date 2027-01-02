package org.appdevforall.codeonthego.plugins.manager.services

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.plugins.PluginPermission
import org.appdevforall.codeonthego.utils.Environment
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginPathAllowlistTest {
	@get:Rule val home = TemporaryFolder()

	private lateinit var saved: List<File?>
	private val repo get() = Environment.LOCAL_MAVEN_DIR

	@Before
	fun setUp() {
		saved = listOf(Environment.ANDROIDIDE_HOME, Environment.ANDROID_HOME, Environment.LOCAL_MAVEN_DIR, Environment.TMP_DIR)
		Environment.ANDROIDIDE_HOME = File(home.root, ".cg")
		Environment.ANDROID_HOME = File(home.root, "android-sdk")
		Environment.LOCAL_MAVEN_DIR = File(home.root, "maven/localMvnRepository")
		Environment.TMP_DIR = File(home.root, "tmp")
	}

	@After
	fun tearDown() {
		Environment.ANDROIDIDE_HOME = saved[0]
		Environment.ANDROID_HOME = saved[1]
		Environment.LOCAL_MAVEN_DIR = saved[2]
		Environment.TMP_DIR = saved[3]
	}

	private fun isAllowed(
		path: File,
		vararg permissions: PluginPermission,
	) = PluginPathAllowlist.isAllowed(path, permissions.toSet(), "test.plugin")

	@Test
	fun `the offline Maven repository needs the environment permission`() {
		val library = File(repo, "com/example/lib/1.0/lib-1.0.jar")

		assertThat(isAllowed(library, PluginPermission.IDE_ENVIRONMENT_WRITE)).isTrue()
		assertThat(isAllowed(library, PluginPermission.FILESYSTEM_WRITE)).isFalse()
	}

	@Test
	fun `a plugin can delete its library, but not the whole offline Maven repository`() {
		val library = File(repo, "com/example").apply { mkdirs() }
		val service = IdeFileServiceImpl("test.plugin", setOf(PluginPermission.IDE_ENVIRONMENT_WRITE))

		assertThat(service.delete(library)).isTrue()
		assertThrows(SecurityException::class.java) { service.delete(repo) }
		assertThrows(SecurityException::class.java) { service.delete(File(repo, "com/..")) }
		assertThat(repo.isDirectory).isTrue()
	}

	@Test
	fun `folders beside the offline Maven repository stay closed`() {
		val outside =
			listOf(
				repo.parentFile!!,
				File(repo.path + "-other/lib.jar"),
				File(repo, "../other/lib.jar"),
				File(Environment.ANDROIDIDE_HOME, "init/init.gradle"),
			)

		outside.forEach { path ->
			assertThat(isAllowed(path, PluginPermission.IDE_ENVIRONMENT_WRITE)).isFalse()
		}
	}
}
