package com.itsaky.androidide.git.core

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

	private lateinit var repo: File
	private lateinit var systemConfig: File

	@Before
	fun setUp() {
		repo = tempFolder.newFolder("repo")
		Git
			.init()
			.setDirectory(repo)
			.call()
			.close()
		systemConfig = File(tempFolder.newFolder("etc"), "gitconfig")
	}

	@Test
	fun `git trusts a repository owned by another uid, as projects on shared storage are`() {
		assertNotEquals(0, git("rev-parse", "--is-inside-work-tree").first)

		GitSystemConfig.trustAllRepositories(systemConfig)

		assertEquals(0 to "true", git("rev-parse", "--is-inside-work-tree"))
	}

	@Test
	fun `keeps the entries a user already put in the system config`() {
		systemConfig.writeText("[user]\n\tname = someone\n")

		GitSystemConfig.trustAllRepositories(systemConfig)

		assertEquals(0 to "someone", git("config", "--system", "user.name"))
		assertEquals(0 to "true", git("rev-parse", "--is-inside-work-tree"))
	}

	@Test
	fun `adds the wildcard only once`() {
		GitSystemConfig.trustAllRepositories(systemConfig)
		GitSystemConfig.trustAllRepositories(systemConfig)

		assertEquals(0 to "*", git("config", "--system", "--get-all", "safe.directory"))
	}

	private fun git(vararg args: String): Pair<Int, String> {
		val builder = ProcessBuilder(listOf("git") + args).directory(repo).redirectErrorStream(true)
		builder.environment().apply {
			keys.removeAll { it.startsWith("GIT_CONFIG") }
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
