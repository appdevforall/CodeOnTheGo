package org.appdevforall.codeonthego.git.core

import org.eclipse.jgit.api.Git
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GitSystemConfigTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var projectsDir: File
	private lateinit var project: File
	private lateinit var systemConfig: File

	@Before
	fun setUp() {
		projectsDir = tempFolder.newFolder("projects")
		project = gitInit(File(projectsDir, "app"))
		systemConfig = File(tempFolder.newFolder("etc"), "gitconfig")
	}

	@Test
	fun `git trusts a project in the projects folder, owned by another uid as projects on shared storage are`() {
		assertNotEquals(0, git(project, "rev-parse", "--is-inside-work-tree").first)

		GitSystemConfig.trustRepositoriesUnder(systemConfig, projectsDir)

		assertEquals(0 to "true", git(project, "rev-parse", "--is-inside-work-tree"))
	}

	@Test
	fun `git still refuses a repository another uid owns outside the projects folder`() {
		val elsewhere = gitInit(tempFolder.newFolder("elsewhere"))

		GitSystemConfig.trustRepositoriesUnder(systemConfig, projectsDir)

		assertNotEquals(0, git(elsewhere, "rev-parse", "--is-inside-work-tree").first)
	}

	@Test
	fun `keeps the safe directory entries already in the system config`() {
		systemConfig.writeText("[safe]\n\tdirectory = /some/path\n")

		GitSystemConfig.trustRepositoriesUnder(systemConfig, projectsDir)

		assertEquals(
			0 to "/some/path\n${projectsDir.absolutePath}/*",
			git(project, "config", "--system", "--get-all", "safe.directory"),
		)
	}

	@Test
	fun `keeps the entries a user already put in other sections of the system config`() {
		systemConfig.writeText("[user]\n\tname = someone\n")

		GitSystemConfig.trustRepositoriesUnder(systemConfig, projectsDir)

		assertEquals(0 to "someone", git(project, "config", "--system", "user.name"))
		assertEquals(0 to "true", git(project, "rev-parse", "--is-inside-work-tree"))
	}

	@Test
	fun `adds the entry only once`() {
		GitSystemConfig.trustRepositoriesUnder(systemConfig, projectsDir)
		GitSystemConfig.trustRepositoriesUnder(systemConfig, projectsDir)

		assertEquals(
			0 to "${projectsDir.absolutePath}/*",
			git(project, "config", "--system", "--get-all", "safe.directory"),
		)
	}

	private fun gitInit(directory: File): File {
		Git
			.init()
			.setDirectory(directory)
			.call()
			.close()
		return directory
	}

	private fun git(
		directory: File,
		vararg args: String,
	): Pair<Int, String> {
		val builder = ProcessBuilder(listOf("git") + args).directory(directory).redirectErrorStream(true)
		builder.environment().apply {
			keys.removeAll { it.startsWith("GIT_") }
			put("GIT_CONFIG_SYSTEM", systemConfig.path)
			put("GIT_CONFIG_GLOBAL", File(tempFolder.root, "no-global-config").path)
			put("GIT_TEST_ASSUME_DIFFERENT_OWNER", "1")
		}
		val process = builder.start()
		val output =
			process.inputStream
				.bufferedReader()
				.readText()
				.trim()
		return process.waitFor() to output
	}
}
