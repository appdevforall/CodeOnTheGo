/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.itsaky.androidide.build.config

import org.gradle.api.Project

/**
 * Information about the CI build.
 *
 * @author Akash Yadav
 */
object CI {
	private var commitHash: String? = null
	private var branchName: String? = null
	private var commitEpochSeconds: Long? = null

	/**
	 * Short hash of the commit being built, or "unknown" if git cannot be read. Safe to call
	 * during configuration.
	 */
	fun commitHash(project: Project): String {
		if (commitHash == null) {
			val sha = System.getenv("GITHUB_SHA") ?: "HEAD"
			commitHash = project.gitOutput("rev-parse", "--short", sha)
		}

		return commitHash ?: "unknown"
	}

	/**
	 * Name of the branch being built, or "unknown" if git cannot be read. Safe to call during
	 * configuration.
	 */
	fun branchName(project: Project): String {
		if (branchName == null) {
			branchName = System.getenv("GITHUB_REF_NAME")
				?: project.gitOutput("rev-parse", "--abbrev-ref", "HEAD")
		}

		return branchName ?: "unknown"
	}

	/**
	 * Committer timestamp of the commit being built, in epoch seconds.
	 *
	 * Version strings derive from this rather than from the wall clock, so rebuilding
	 * a commit yields the same version instead of one that changes every minute. That
	 * keeps the generated BuildInfo, and therefore build-info.jar, byte-stable between
	 * rebuilds. See docs/adr/0012-volatile-build-metadata-out-of-abis.md.
	 *
	 * Falls back to the current time if git cannot be read; determinism then no longer
	 * holds, but the build still succeeds.
	 *
	 * This is read during configuration, so it goes through [ProviderFactory.exec]
	 * rather than a raw ProcessBuilder: the configuration cache cannot track an
	 * external process started directly from a build script, but it can track this.
	 */
	fun commitEpochSeconds(project: Project): Long {
		if (commitEpochSeconds == null) {
			val sha = System.getenv("GITHUB_SHA") ?: "HEAD"
			commitEpochSeconds =
				runCatching {
					project.providers
						.exec { spec ->
							spec.workingDir(project.rootProject.projectDir)
							spec.commandLine("git", "show", "-s", "--format=%ct", sha)
							spec.isIgnoreExitValue = true
						}.standardOutput.asText
						.get()
						.trim()
				}.getOrNull()
					?.toLongOrNull()
					?: (System.currentTimeMillis() / 1000L)
		}

		return commitEpochSeconds ?: (System.currentTimeMillis() / 1000L)
	}

	/** Whether the current build is a CI build. */
	val isCiBuild by lazy { "true" == System.getenv("CI") }

	/** Whether the current build is for tests. This is set ONLY in CI builds. */
	val isTestEnv by lazy { "true" == System.getenv("ANDROIDIDE_TEST") }

	// Goes through ProviderFactory.exec for the same reason as commitEpochSeconds: the
	// configuration cache rejects a raw ProcessBuilder started during configuration.
	private fun Project.gitOutput(vararg args: String): String? =
		runCatching {
			val git =
				providers.exec { spec ->
					spec.workingDir(rootProject.projectDir)
					spec.commandLine("git", *args)
					spec.isIgnoreExitValue = true
				}
			git.standardOutput.asText
				.get()
				.trim()
				.takeIf { git.result.get().exitValue == 0 }
		}.onFailure { err ->
			logger.warn("Unable to run command: git ${args.joinToString(" ")}", err)
		}.getOrNull()
}
