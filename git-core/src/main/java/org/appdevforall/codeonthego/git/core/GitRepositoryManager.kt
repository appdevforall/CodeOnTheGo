package org.appdevforall.codeonthego.git.core

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.CredentialsProvider
import java.io.File

/**
 * Utility class for detecting and opening Git repositories.
 */
object GitRepositoryManager {
	/**
	 * Checks if a directory is a Git repository.
	 */
	suspend fun isRepository(dir: File): Boolean =
		withContext(Dispatchers.IO) {
			try {
				FileRepositoryBuilder()
					.readEnvironment()
					.findGitDir(dir)
					.build()
					.use { repository ->
						repository.objectDatabase.exists()
					}
			} catch (e: Exception) {
				Log.e("GitRepositoryManager", "Error checking Git repository: ${e.message}")
				false
			}
		}

	/**
	 * Opens a Git repository at the given directory.
	 * Returns null if no repository is found.
	 */
	suspend fun openRepository(dir: File): GitRepository? =
		withContext(Dispatchers.IO) {
			if (isRepository(dir)) {
				JGitRepository(dir)
			} else {
				null
			}
		}

	/**
	 * Clones a Git repository from the given URL to the specified directory.
	 *
	 * @param url The URL of the repository to clone.
	 * @param destDir The destination directory.
	 * @param credentialsProvider Optional credentials provider for authentication.
	 * @param stopped once true, an HTTP transfer fails at its next read, even inside a large object.
	 * @return The cloned [GitRepository].
	 */
	suspend fun cloneRepository(
		url: String,
		destDir: File,
		credentialsProvider: CredentialsProvider? = null,
		progressMonitor: ProgressMonitor? = null,
		stopped: () -> Boolean = { false },
	): GitRepository =
		withContext(Dispatchers.IO) {
			val cloneCommand =
				Git
					.cloneRepository()
					.setURI(url)
					.setDirectory(destDir)
					.setCloneAllBranches(true)
					.setTransportConfigCallback(StopOnRead(stopped))

			if (progressMonitor != null) {
				cloneCommand.setProgressMonitor(progressMonitor)
			}

			if (credentialsProvider != null) {
				cloneCommand.setCredentialsProvider(credentialsProvider)
			}

			try {
				cloneCommand.call().close()
				JGitRepository(destDir)
			} catch (e: Exception) {
				throw e
			}
		}

	/**
	 * Initializes a new Git repository at the specified directory, and then returns a new
	 * [JGitRepository]
	 */
	suspend fun initRepository(dir: File): GitRepository =
		withContext(Dispatchers.IO) {
			Git
				.init()
				.setDirectory(dir)
				.call()
				.close()
			JGitRepository(dir)
		}
}
