package com.itsaky.androidide.utils

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TermuxProcessEnvironmentTest {
	@get:Rule
	val tmp = TemporaryFolder()

	@Test
	fun `git runs in a repository owned by another uid, as projects on shared storage are`() {
		val repo = tmp.newFolder("repo")
		git(repo, isolatedEnv(), "init", "-q")
		git(repo, isolatedEnv(), "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "c")

		val env = isolatedEnv()
		TermuxProcessEnvironment.applyTo(env, tmp.newFolder("termux"))
		env["GIT_TEST_ASSUME_DIFFERENT_OWNER"] = "1"

		assertThat(git(repo, env, "rev-list", "--count", "HEAD")).isEqualTo("1")
	}

	@Test
	fun `keeps the git config entries a plugin passes in`() {
		val repo = tmp.newFolder("repo")
		git(repo, isolatedEnv(), "init", "-q")

		val env = isolatedEnv()
		env["GIT_CONFIG_COUNT"] = "1"
		env["GIT_CONFIG_KEY_0"] = "user.name"
		env["GIT_CONFIG_VALUE_0"] = "plugin"
		TermuxProcessEnvironment.applyTo(env, tmp.newFolder("termux"))
		env["GIT_TEST_ASSUME_DIFFERENT_OWNER"] = "1"

		assertThat(git(repo, env, "config", "user.name")).isEqualTo("plugin")
		assertThat(git(repo, env, "rev-parse", "--is-inside-work-tree")).isEqualTo("true")
	}

	private fun isolatedEnv(): MutableMap<String, String> =
		HashMap(System.getenv()).apply {
			put("GIT_CONFIG_GLOBAL", "/dev/null")
			put("GIT_CONFIG_NOSYSTEM", "1")
		}

	private fun git(
		dir: File,
		env: Map<String, String>,
		vararg args: String,
	): String {
		val process =
			ProcessBuilder(listOf("git", "-C", dir.absolutePath) + args)
				.redirectErrorStream(true)
				.apply {
					environment().clear()
					environment().putAll(env)
				}.start()
		val output =
			process.inputStream
				.bufferedReader()
				.readText()
				.trim()
		process.waitFor()
		return output
	}
}
