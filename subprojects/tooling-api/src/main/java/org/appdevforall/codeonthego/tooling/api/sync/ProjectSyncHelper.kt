package org.appdevforall.codeonthego.tooling.api.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.project.AndroidModels
import org.appdevforall.codeonthego.project.Common
import org.appdevforall.codeonthego.project.FileInfo
import org.appdevforall.codeonthego.project.GradleModels
import org.appdevforall.codeonthego.project.SyncMeta
import org.appdevforall.codeonthego.project.SyncMetaModels
import org.appdevforall.codeonthego.utils.SharedEnvironment
import org.appdevforall.codeonthego.utils.sha256
import org.jetbrains.annotations.VisibleForTesting
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.collections.iterator
import kotlin.io.path.pathString

/**
 * Utility functions to work with project sync metadata.
 *
 * @author Akash Yadav
 */
object ProjectSyncHelper {
	/** Why [checkSyncNeeded] asks for a sync. */
	enum class SyncReason {
		/** The saved model is missing, or no longer describes the project. */
		SAVED_MODEL_UNUSABLE,

		/** The saved model still describes the project, but names library JARs that are gone. */
		MISSING_LIBRARY_JARS,
	}

	/**
	 * Version of the on-disk project sync files.
	 *
	 * Bump this whenever a persisted proto schema changes incompatibly. A stored version that
	 * differs from this one discards the sync files and forces a full sync. The models are
	 * produced and consumed only by the IDE and hold no user data, so discarding them is safe.
	 *
	 * Also bump it when the models' absolute paths move: "3" marks the application id change to
	 * org.appdevforall.codeonthego, whose data dir differs from the one "2" caches point into.
	 */
	const val SYNC_META_VERSION = "4"

	private val logger = LoggerFactory.getLogger(ProjectSyncHelper::class.java)

	/**
	 * Per-lock-file mutex, keyed by the lock file's absolute path.
	 *
	 * Closing any channel on a file releases every lock the JVM holds on that file, so two threads
	 * must never hold overlapping channels on one sync lock file -- the second one's close would
	 * silently drop the first one's lock. `FileChannel.tryLock` cannot express that (it throws on a
	 * same-JVM overlap), so in-process contention is settled here, before a channel is opened.
	 */
	private val inProcessLocks = ConcurrentHashMap<String, Semaphore>()

	/**
	 * The in-process mutex held on behalf of each acquired channel, released when it is closed.
	 *
	 * Weakly keyed: a caller that drops a channel without releasing it can still have the channel
	 * collected, which closes the descriptor and frees the file lock. A strong map would pin it for
	 * the life of the process. The permit is not recovered that way, so callers still go through
	 * [tryUseSyncLock], which releases in a `finally`.
	 */
	private val heldLocks: MutableMap<FileChannel, Semaphore> =
		Collections.synchronizedMap(WeakHashMap())
	private val hashDispatcher =
		Dispatchers.Default.limitedParallelism(Runtime.getRuntime().availableProcessors())

	/**
	 * How long to wait for the sync lock before giving up on discarding the sync files.
	 */
	private const val DISCARD_LOCK_TIMEOUT_MS = 1_000L

	/**
	 * Path matchers for files that we need to watch.
	 */
	private val watchedFileGlobs =
		listOf(
			"glob:**/*.gradle",
			"glob:**/*.gradle.kts",
		).map { glob -> FileSystems.getDefault().getPathMatcher(glob) }

	private val watchedFileMatcher =
		PathMatcher { path ->
			watchedFileGlobs.any { matcher ->
				matcher.matches(path)
			}
		}

	/**
	 * File names that we need to watch.
	 */
	private val watchedFileNames =
		listOf(
			"gradle.properties",
			"local.properties",
			"gradle-wrapper.properties",
		)

	/**
	 * Directories that should not be traversed.
	 */
	private val excludedDirectoryNames =
		listOf(
			".git",
			".gradle",
			".kotlin",
			".cxx",
		)

	/**
	 * Get the project model cache file for the given project directory.
	 *
	 * @param projectDir The project directory.
	 * @return The project model cache file.
	 */
	fun cacheFileForProject(projectDir: File) =
		projectDir
			.resolve(SharedEnvironment.PROJECT_SYNC_CACHE_MODEL_FILE)

	/**
	 * Get the sync metadata file for the given project directory.
	 *
	 * @param projectDir The project directory.
	 * @return The sync metadata file.
	 */
	fun syncMetaFileForProject(projectDir: File) = projectDir.resolve(SharedEnvironment.PROJECT_SYNC_CACHE_META_FILE)

	/**
	 * Try to acquire the sync lock.
	 */
	fun tryAcquireSyncLock(
		projectDir: File,
		timeoutMs: Long,
	) = tryAcquireSyncLock(projectDir.toPath(), timeoutMs)

	/**
	 * Try to acquire the sync lock.
	 */
	fun tryAcquireSyncLock(
		projectDir: Path,
		timeoutMs: Long,
	): FileChannel? {
		val lockFile = projectDir.resolve(SharedEnvironment.PROJECT_SYNC_CACHE_LOCK_FILE)

		try {
			Files.createDirectories(lockFile.parent)
		} catch (err: IOException) {
			// Every other failure here answers null; a read-only volume should not be the exception.
			logger.warn("Failed to create the sync lock directory", err)
			return null
		}

		// One deadline for both waits, so a caller's budget is not spent twice over.
		val deadline = System.currentTimeMillis() + timeoutMs
		val inProcessLock = inProcessLocks.computeIfAbsent(lockKeyOf(lockFile)) { Semaphore(1) }

		try {
			if (!inProcessLock.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
				return null
			}
		} catch (err: InterruptedException) {
			Thread.currentThread().interrupt()
			return null
		}

		/*
		 * Held until the channel is handed to the caller, who gives it back through
		 * releaseSyncLock. Every other exit -- including one thrown before the channel exists --
		 * must return the permit, or the sync lock stays unavailable for the life of the process.
		 */
		var releasePermit = true

		/*
		 * Closing a channel drops every fcntl lock this process holds on the file, not just this
		 * channel's. On the one path where another holder may exist -- an overlap the mutex failed
		 * to prevent -- the descriptor is leaked instead, because taking their lock away is worse
		 * than an fd.
		 */
		var closeChannel = true
		var channel: FileChannel? = null
		try {
			channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)

			/*
			 * At least one attempt always runs. A semaphore wait that consumed the whole budget
			 * means the previous holder just handed the lock over, so giving up without trying
			 * would throw away a sync that was about to succeed.
			 */
			while (true) {
				if (channel.tryLock() != null) {
					heldLocks[channel] = inProcessLock
					releasePermit = false
					return channel
				}

				if (System.currentTimeMillis() >= deadline) {
					return null
				}

				Thread.sleep(50)
			}
		} catch (err: InterruptedException) {
			Thread.currentThread().interrupt()
			return null
		} catch (err: OverlappingFileLockException) {
			// The semaphore above should have made this unreachable; report it rather than spin.
			closeChannel = false
			logger.warn("Sync lock is already held by this process", err)
			return null
		} catch (err: IOException) {
			logger.warn("Failed to acquire the sync lock", err)
			return null
		} finally {
			if (releasePermit) {
				if (closeChannel) {
					channel?.close()
				}
				inProcessLock.release()
			}
		}
	}

	/**
	 * The key a lock file's in-process mutex is stored under.
	 *
	 * Resolved through the parent's real path, so two spellings of one directory -- a symlink, a
	 * relative path, a `..` component -- cannot each get their own mutex and open a second channel
	 * on the same file. The parent exists by the time this runs; the lock file may not.
	 *
	 * Exposed so a test can assert that two spellings agree, which is the whole point of resolving
	 * the path and is not observable from [tryAcquireSyncLock]'s return value.
	 */
	@VisibleForTesting
	fun lockKeyOf(lockFile: Path): String {
		val parent = lockFile.parent ?: return lockFile.toAbsolutePath().normalize().pathString
		val realParent =
			try {
				parent.toRealPath()
			} catch (err: IOException) {
				logger.debug("Falling back to the normalised sync lock path for {}", parent, err)
				parent.toAbsolutePath().normalize()
			}

		return realParent.resolve(lockFile.fileName).pathString
	}

	/**
	 * Release the sync lock.
	 */
	fun releaseSyncLock(channel: FileChannel?) {
		channel ?: return
		try {
			channel.close()
		} finally {
			heldLocks.remove(channel)?.release()
		}
	}

	/**
	 * Try to use the sync lock.
	 */
	inline fun tryUseSyncLock(
		projectDir: File,
		timeoutMs: Long,
		block: () -> Unit,
	): Boolean {
		var channel: FileChannel? = null
		try {
			channel = tryAcquireSyncLock(projectDir, timeoutMs)
			if (channel == null) return false

			block()
			return true
		} finally {
			releaseSyncLock(channel)
		}
	}

	/**
	 * Read the Gradle build model from the given project directory.
	 *
	 * @param cacheFile The project cache file.
	 * @return The Gradle build model result.
	 */
	suspend fun readGradleBuild(cacheFile: File): Result<GradleModels.GradleBuild> =
		withContext(Dispatchers.IO) {
			runCatching {
				cacheFile.inputStream().buffered().use { input ->
					GradleModels.GradleBuild.parseFrom(input)
				}
			}
		}

	/**
	 * The build variant each Android module was last synced with, by project path, so a sync can keep
	 * them. Empty when there is no saved model this schema version can read. A variant the build no
	 * longer has is safe to pass on: the sync falls back to the module's first variant.
	 *
	 * @param projectDir The project directory.
	 */
	suspend fun savedVariantSelections(projectDir: File): Map<String, String> =
		withContext(Dispatchers.IO) {
			if (!areSyncFilesReadable(projectDir) || !isSyncMetaVersionCurrent(syncMetaFileForProject(projectDir))) {
				return@withContext emptyMap()
			}

			readGradleBuild(cacheFileForProject(projectDir))
				.getOrNull()
				?.subProjectList
				.orEmpty()
				.filter { it.hasAndroidProject() && it.androidProject.hasConfiguredVariantName() }
				.associate { it.path to it.androidProject.configuredVariantName }
		}

	/**
	 * Write the Gradle build model. The model files will be written to the root project's
	 * directory of the provided [org.appdevforall.codeonthego.project.GradleModels.GradleBuild].
	 *
	 * @param gradleBuild The Gradle build model.
	 * @param targetFile The target file.
	 */
	suspend fun writeGradleBuild(
		gradleBuild: GradleModels.GradleBuild,
		targetFile: File,
	): Unit =
		withContext(Dispatchers.IO) {
			writeGradleBuildSync(gradleBuild, targetFile)
		}

	/**
	 * Write the Gradle build model synchronously. Use with caution.
	 *
	 * @param gradleBuild The Gradle build model.
	 * @param targetFile The target file.
	 */
	fun writeGradleBuildSync(
		gradleBuild: GradleModels.GradleBuild,
		targetFile: File,
	) = writeAtomically(targetFile) { out -> gradleBuild.writeTo(out) }

	/**
	 * Write the sync metadata synchronously.
	 *
	 * Atomic like the cache beside it: a reader that catches a truncated metadata file sees an
	 * empty [SyncMetaModels.SyncMeta], whose blank version reads as a schema mismatch.
	 *
	 * @param syncMeta The sync metadata model.
	 * @param targetFile The target file.
	 */
	fun writeSyncMetaSync(
		syncMeta: SyncMetaModels.SyncMeta,
		targetFile: File,
	) = writeAtomically(targetFile) { out -> syncMeta.writeTo(out) }

	private fun writeAtomically(
		targetFile: File,
		write: (OutputStream) -> Unit,
	) {
		// use a temporary file on the same path to allow atomic moves
		// /data/data and /sdcard are different devices (partitions)
		// atomic moves are not possible for cross-device moves
		val tempFile = Paths.get(targetFile.path + ".tmp")
		runCatching {
			FileChannel
				.open(
					tempFile,
					StandardOpenOption.CREATE,
					StandardOpenOption.WRITE,
					/*
					 * A temp file left behind by a killed sync is otherwise written in place, and
					 * a shorter model publishes with the previous one's tail still attached.
					 */
					StandardOpenOption.TRUNCATE_EXISTING,
				).use { channel ->
					val tempOut = Channels.newOutputStream(channel).buffered()
					write(tempOut)
					tempOut.flush()
					/*
					 * flush() only drains the JVM buffer. Without forcing the data to disk, a
					 * power loss after the rename can leave a truncated model that still parses.
					 */
					channel.force(true)
				}
		}.mapCatching {
			// update atomically
			Files.move(
				tempFile,
				targetFile.toPath(),
				StandardCopyOption.REPLACE_EXISTING,
				StandardCopyOption.ATOMIC_MOVE,
			)
			forceDirectory(targetFile.toPath().parent)
		}.onFailure {
			/*
			 * A cross-device move fails outright, and the temp file it leaves is what the next
			 * write would have to overwrite. Truncation covers that case; clearing it here keeps
			 * a failed write from leaving a stale model on disk at all.
			 */
			runCatching { Files.deleteIfExists(tempFile) }
		}.getOrThrow()
	}

	/*
	 * Persists the rename itself. Best effort: the move has already succeeded, and failing the
	 * write here would report a model as unpublished while it is in place.
	 */
	private fun forceDirectory(directory: Path) {
		runCatching {
			FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
		}.onFailure { logger.warn("Unable to sync directory {}", directory, it) }
	}

	/**
	 * Check whether the project sync files for the given project directory
	 * exist and are readable.
	 *
	 * @param projectDir The project directory.
	 * @return `true` if the files exist and are readable, `false` otherwise.
	 */
	fun areSyncFilesReadable(projectDir: File) =
		areSyncFilesReadable(
			syncMetaFile = syncMetaFileForProject(projectDir),
			projectCacheFile = cacheFileForProject(projectDir),
		)

	/**
	 * Check whether the project sync files for the given project directory
	 * exist and are readable.
	 *
	 * @param syncMetaFile The sync metadata file.
	 * @param projectCacheFile The project cache file.
	 * @return `true` if the files exist and are readable, `false` otherwise.
	 */
	fun areSyncFilesReadable(
		syncMetaFile: File,
		projectCacheFile: File,
	): Boolean =
		syncMetaFile.exists() &&
			syncMetaFile.canRead() &&
			projectCacheFile.exists() &&
			projectCacheFile.canRead()

	/**
	 * Check whether the sync metadata at [syncMetaFile] was written by the current
	 * [SYNC_META_VERSION].
	 *
	 * Metadata written by an older schema still parses -- a removed field reads back as its default
	 * rather than failing -- so the project cache beside it can only be trusted once the stored
	 * version has been checked. Callers that reach the cache without going through
	 * [checkSyncNeeded] must gate on this.
	 *
	 * Blocking: reads and parses the file on the calling thread. Never call it from the main
	 * thread.
	 *
	 * @param syncMetaFile The sync metadata file.
	 * @return `true` if the stored version is current, `false` if it differs or cannot be read.
	 */
	fun isSyncMetaVersionCurrent(syncMetaFile: File): Boolean =
		try {
			readSyncMeta(syncMetaFile).metaVersion == SYNC_META_VERSION
		} catch (err: CancellationException) {
			throw err
		} catch (err: Throwable) {
			/*
			 * A corrupt file normally surfaces as an InvalidProtocolBufferException, but the catch
			 * is deliberately total: this runs inside checkSyncNeeded's own failure handling, whose
			 * callers rethrow anything but FileNotFoundException, so an escape here crashes the
			 * project open instead of resyncing it. A parse that OOMs on a bogus length prefix is
			 * exactly the case a resync recovers from.
			 */
			logger.warn("Failed to read sync metadata file: {}", syncMetaFile, err)
			false
		}

	/**
	 * Check if a sync is needed for the given project directory.
	 *
	 * Not a pure query: once the metadata has been read, files it shows to be unusable -- corrupt,
	 * or written by a schema version other than [SYNC_META_VERSION] -- are deleted, because they
	 * would otherwise parse into a silently empty model. The same discard runs when the metadata
	 * turns out to be unparseable, which leaves a cache nothing can vouch for. It does not run on
	 * the early return taken when either file is already missing or unreadable. Deletion failures
	 * are logged, never thrown.
	 *
	 * Because it deletes, a re-initialisation that hits the discard can pull the cache out from
	 * under a read another coroutine already started, which surfaces as a cache read error. That
	 * needs a version mismatch or corrupt metadata concurrent with an in-flight read, so in
	 * practice it is the one-time window after a schema bump.
	 *
	 * @param projectDir The project directory.
	 * @return why a sync is needed, or `null` if it is not.
	 */
	suspend fun checkSyncNeeded(projectDir: File): SyncReason? {
		// @devs: add a log statement whenever this function returns a reason
		// describing why

		val syncMetaFile = syncMetaFileForProject(projectDir)
		val projectCacheFile = cacheFileForProject(projectDir)
		if (!areSyncFilesReadable(syncMetaFile, projectCacheFile)) {
			// one of the required files are missing, require sync
			logger.debug(
				"NEED_SYNC: sync files missing or are unreadable:" +
					" sync-meta={}," +
					" project-cache={}",
				syncMetaFile,
				projectCacheFile,
			)
			return SyncReason.SAVED_MODEL_UNUSABLE
		}

		val stored =
			try {
				loadSyncMetaFromFile(syncMetaFile)
			} catch (_: FileNotFoundException) {
				// sync meta is not available, require sync
				logger.debug("NEED_SYNC: sync meta file not found")
				discardSyncFiles(projectDir)
				return SyncReason.SAVED_MODEL_UNUSABLE
			} catch (err: CancellationException) {
				throw err
			} catch (err: Throwable) {
				logger.warn("NEED_SYNC: failed to read sync metadata file", err)
				discardSyncFiles(projectDir)
				return SyncReason.SAVED_MODEL_UNUSABLE
			}

		if (stored.metaVersion != SYNC_META_VERSION) {
			/*
			 * The cache file is written before the metadata under the same lock, so a stored
			 * version matching ours implies the cache beside it uses the current schema. On a
			 * mismatch the cache is unusable but still parses -- a removed field reads back as
			 * its default rather than failing -- so it has to be discarded, not just resynced.
			 */
			logger.debug(
				"NEED_SYNC: sync meta version mismatch: expected={}, actual={}",
				SYNC_META_VERSION,
				stored.metaVersion,
			)
			discardSyncFiles(projectDir)
			return SyncReason.SAVED_MODEL_UNUSABLE
		}

		// Built only once the cheap version gate has passed: it walks every watched file.
		val draft = createSyncMeta(projectDir, includeChecksum = false)

		val draftFilePaths = draft.watchedFilesList.map { it.relativePath }.toSet()
		val storedFilePaths = stored.watchedFilesList.map { it.relativePath }.toSet()
		if (draftFilePaths != storedFilePaths) {
			// watched files changed, sync required
			logger.debug("NEED_SYNC: watched files list changed")
			return SyncReason.SAVED_MODEL_UNUSABLE
		}

		val storedMap = stored.watchedFilesList.associateBy { it.relativePath }
		val needsHash = mutableListOf<SyncMetaModels.FileInfoOrBuilder>()

		for (draft in draft.watchedFilesList) {
			// RHS of elvis should not happen because of the check above,
			// but just to be safe
			val stored = storedMap[draft.relativePath] ?: continue

			if (draft.canonicalPath != stored.canonicalPath) {
				// file was probably a link, but the destination is now changed
				// require sync
				logger.debug(
					"NEED_SYNC: destination of '{}' changed from '{}' to '{}'",
					draft.relativePath,
					stored.canonicalPath,
					draft.canonicalPath,
				)
				return SyncReason.SAVED_MODEL_UNUSABLE
			}

			if (draft.size == stored.size && draft.mtime == stored.mtime) {
				// file unchanged
				continue
			}

			// file might have been modified, verify by comparing checksum
			needsHash.add(draft)
		}

		val hashResults = computeHashes(needsHash)
		for ((draft, computedSha) in hashResults) {
			val stored = storedMap[draft.relativePath] ?: continue
			// sha256 is an optional string, so an absent one reads back as empty, never as null.
			if (stored.sha256.isEmpty()) {
				// stored metadata didn't have sha256, so we can't compare
				// require sync
				logger.debug(
					"NEED_SYNC: watched file '{}' doesn't have stored checksum",
					stored.canonicalPath,
				)
				return SyncReason.SAVED_MODEL_UNUSABLE
			}

			if (!computedSha.equals(other = stored.sha256, ignoreCase = true)) {
				// content changed
				// require sync
				logger.debug(
					"NEED_SYNC: checksum mismatch '{}': expected={}, actual={}",
					stored.canonicalPath,
					stored.sha256,
					computedSha,
				)
				return SyncReason.SAVED_MODEL_UNUSABLE
			}
		}

		// Last, because it parses the whole project cache: only a project that would otherwise
		// reuse its saved model pays for it.
		val missingJar = findMissingLibraryJar(projectCacheFile)
		if (missingJar != null) {
			logger.debug("NEED_SYNC: library JAR named by the saved project model is missing: {}", missingJar)
			return SyncReason.MISSING_LIBRARY_JARS
		}

		return null
	}

	/**
	 * Find a library JAR the saved project model names that no longer exists but that a sync can
	 * rebuild offline, for example because Gradle pruned its transforms cache. Reusing such a model
	 * leaves those libraries out of the symbol index with nothing to say why, so the caller syncs
	 * instead.
	 *
	 * Only a sync that can succeed is worth starting: a failed one delays the open, which then
	 * falls back to this same model. So only Gradle's transform outputs count (see
	 * [rebuildableLibraryJarsOf]), which a sync rebuilds from files still on the device.
	 *
	 * An unreadable cache yields `null`: [checkSyncNeeded] already ends in a sync or a cache read
	 * error for it, and a second policy here would only hide which one applies.
	 *
	 * @param cacheFile The project cache file.
	 * @return The first missing JAR in model order, or `null` if none is missing.
	 */
	suspend fun findMissingLibraryJar(cacheFile: File): File? =
		withContext(Dispatchers.IO) {
			readGradleBuild(cacheFile)
				.getOrNull()
				?.let { build -> rebuildableLibraryJarsOf(build).firstOrNull { !it.exists() } }
		}

	/**
	 * The library JARs in every module's selected-variant dependencies (Android) or dependencies
	 * (Java) that a sync rebuilds without the network: files under Gradle's transforms cache
	 * (`caches/<version>/transforms` or `caches/transforms-N`).
	 *
	 * Not counted, because a sync can't create them or needs the network, so every open would
	 * sync or fail:
	 * - anything outside the transforms cache: a pruned `modules-2` download, a local
	 *   `files(...)` JAR, a JAR another task builds, the SDK's boot classpath, a module's own
	 *   build output;
	 * - an AAR's compile JARs while its extracted directory is still there (its manifest exists;
	 *   the JAR may be one the AAR never had), or once the `.aar` itself is gone (rebuilding them
	 *   would need the download);
	 * - an external JAR (Android or Java module) whose download is gone from `modules-2` too, or
	 *   that has no Maven coordinates to find it by (see [hasDownloadedJar]).
	 *   Gradle prunes unused transform outputs after 7 days and unused downloads after 30, so a
	 *   project left unopened for a month can lose both.
	 */
	private fun rebuildableLibraryJarsOf(build: GradleModels.GradleBuild): Sequence<File> =
		sequence {
			for (project in listOf(build.rootProject) + build.subProjectList) {
				if (project.hasAndroidProject()) {
					for (library in project.androidProject.variantDependencies.librariesMap.values) {
						when (library.type) {
							AndroidModels.LibraryType.ExternalJavaLibrary -> {
								val jar = File(library.artifactPath)
								val coordinates = if (library.hasLibraryInfo()) library.libraryInfo else null
								if (library.hasArtifactPath() && (jar.exists() || hasDownloadedJar(coordinates, jar))) yield(jar)
							}

							AndroidModels.LibraryType.ExternalAndroidLibrary -> {
								val data = library.androidLibraryData
								if (library.hasAndroidLibraryData() &&
									library.hasArtifactPath() &&
									File(library.artifactPath).exists() &&
									!File(data.manifestFilePath).exists()
								) {
									data.compileJarFilePathsList.forEach { yield(File(it)) }
								}
							}

							else -> {}
						}
					}
				} else if (project.hasJavaProject()) {
					for (dependency in project.javaProject.dependencyList) {
						val jar = File(dependency.jarFilePath)
						val external = dependency.externalLibrary
						val coordinates =
							if (dependency.hasExternalLibrary() && external.hasLibraryInfo()) external.libraryInfo else null
						if (dependency.hasJarFilePath() && (jar.exists() || hasDownloadedJar(coordinates, jar))) yield(jar)
					}
				}
			}
		}.filter { file ->
			// Case-insensitive, as the library index matches extensions.
			val extension = file.extension.lowercase()
			(extension == "jar" || extension == "aar") && isGradleTransformOutput(file)
		}

	private val TRANSFORMS_DIR = Regex("""[/\\]caches[/\\](?:transforms-\d+|[^/\\]+[/\\]transforms)[/\\]""")

	/** Whether [file] is under Gradle's transforms cache, which a sync rebuilds offline. */
	private fun isGradleTransformOutput(file: File): Boolean = TRANSFORMS_DIR.containsMatchIn(file.path)

	/**
	 * Whether the download that Gradle transformed into [transformed] is still in `modules-2`, so a
	 * sync can rebuild [transformed] offline. Looked up by the library's Maven [coordinates] under
	 * the same Gradle user home as [transformed], as the file the transform read:
	 * `caches/modules-2/files-2.1/<group>/<name>/<version>/<hash>/<input>`.
	 *
	 * The saved model records no classifier, so the input's file name comes from [transformed]'s
	 * own: a transform keeps its input's name, behind a prefix for some (see [transformInputName]).
	 * That makes a classified (`-jdk8`) or SNAPSHOT (timestamped) input count only when that exact
	 * file is there, not when the plain `<name>-<version>.jar` or a `-sources` JAR is left beside
	 * it. A sync would still need the network for a missing input, so anything else doesn't count:
	 * no coordinates, no file of that name, or a JAR outside the transforms cache. Callers look
	 * only when [transformed] is missing, so a normal open lists no download directories.
	 */
	private fun hasDownloadedJar(
		coordinates: Common.LibraryInfo?,
		transformed: File,
	): Boolean {
		val match = TRANSFORMS_DIR.find(transformed.path) ?: return false
		val info = coordinates ?: return false
		val versionDir =
			File(transformed.path.substring(0, match.range.first), "caches/modules-2/files-2.1")
				.resolve(info.group)
				.resolve(info.name)
				.resolve(info.version)
		val inputName = transformInputName(transformed.name)
		return versionDir.listFiles().orEmpty().any { hashDir -> File(hashDir, inputName).isFile }
	}

	/**
	 * Prefixes some transforms put before their input's file name; the rest keep it as is. Jetifier
	 * writes `jetified-`; `instrumented-` is defensive, since only Gradle's own build-script JARs carry
	 * it on the J7 and this check never reads those. A name that doesn't match fails safe: no file of
	 * that name, so no sync.
	 */
	private val TRANSFORM_PREFIXES = listOf("jetified-", "instrumented-")

	/** The file name a transform read, given the name of what it wrote. */
	private fun transformInputName(outputName: String): String =
		TRANSFORM_PREFIXES.firstOrNull { outputName.startsWith(it) }?.let { outputName.removePrefix(it) } ?: outputName

	/**
	 * Delete the sync metadata and project model cache files for the given project directory.
	 *
	 * Taken under the same lock the sync writes them under. Failing to acquire it means a sync is
	 * already in flight and about to replace both files, so the deletion is skipped. Acquiring it
	 * does not mean the files are still stale, so staleness is rechecked under the lock.
	 */
	private suspend fun discardSyncFiles(projectDir: File) {
		withContext(Dispatchers.IO) {
			try {
				val locked =
					tryUseSyncLock(projectDir, DISCARD_LOCK_TIMEOUT_MS) {
						val syncMetaFile = syncMetaFileForProject(projectDir)

						/*
						 * Staleness was decided outside the lock, and a sync can complete while we
						 * wait here. Re-read before deleting, or a discard takes out the fresh
						 * files that sync just wrote.
						 */
						if (isSyncMetaVersionCurrent(syncMetaFile)) {
							logger.debug("Sync files were rewritten while waiting for the lock, keeping them")
						} else {
							deleteOrWarn(syncMetaFile)
							deleteOrWarn(cacheFileForProject(projectDir))
						}
					}

				if (!locked) {
					logger.debug("Sync lock unavailable, leaving the stale sync files to the running sync")
				}
			} catch (err: CancellationException) {
				throw err
			} catch (err: Throwable) {
				/*
				 * Creating or opening the lock file fails on a read-only volume, and the re-read
				 * under the lock can fail on a corrupt file. Callers treat checkSyncNeeded as a
				 * query and rethrow anything else, so letting either escape would crash
				 * the project open instead of resyncing it.
				 */
				logger.warn("Failed to discard the stale sync files", err)
			}
		}
	}

	/**
	 * Delete [file], warning if it survives. A stale file left behind is read back on the next
	 * launch, so a silent failure here is worth a log line.
	 */
	private fun deleteOrWarn(file: File) {
		if (!file.delete() && file.exists()) {
			logger.warn("Failed to delete stale sync file: {}", file)
		}
	}

	private suspend fun computeHashes(files: List<SyncMetaModels.FileInfoOrBuilder>): Map<SyncMetaModels.FileInfoOrBuilder, String> =
		coroutineScope {
			withContext(hashDispatcher) {
				val deferred =
					files.associateWith { file ->
						async { File(file.canonicalPath).sha256() }
					}

				deferred.mapValues { (_, d) -> d.await() }
			}
		}

	/**
	 * Create sync metadata for the given project directory.
	 *
	 * @param projectDir The project directory.
	 * @param includeChecksum Whether to include checksums in the metadata.
	 * @param projectModelInfo The project model info, if any.
	 * @return The sync metadata model.
	 */
	suspend fun createSyncMeta(
		projectDir: File,
		includeChecksum: Boolean = false,
		projectModelInfo: SyncMetaModels.ProjectModelInfo? = null,
	): SyncMetaModels.SyncMeta =
		createSyncMeta(
			projectDir = projectDir.toPath(),
			includeChecksum = includeChecksum,
			projectModelInfo = projectModelInfo,
		)

	/**
	 * Create sync metadata for the given project directory.
	 *
	 * @param projectDir The project directory.
	 * @param includeChecksum Whether to include checksums in the metadata.
	 * @param projectModelInfo The project model info, if any.
	 * @return The sync metadata model.
	 */
	suspend fun createSyncMeta(
		projectDir: Path,
		includeChecksum: Boolean = false,
		projectModelInfo: SyncMetaModels.ProjectModelInfo? = null,
	): SyncMetaModels.SyncMeta {
		if (!Files.exists(projectDir)) {
			logger.warn("Project directory does not exist: {}", projectDir)
			throw FileNotFoundException("Project directory missing: $projectDir")
		}
		val projectDir = projectDir.toRealPath()
		return SyncMeta(
			metaVersion = SYNC_META_VERSION,
			rootProjectPath = projectDir.pathString,
			syncTime = System.currentTimeMillis().toString(),
			watchedFilesList = createWatchedFilesList(projectDir, includeChecksum),
			projectModelInfo = projectModelInfo,
		)
	}

	/**
	 * Create a list of watched files for the given project directory.
	 *
	 * @param projectDir The project directory.
	 * @param includeChecksum Whether to include checksums in the metadata.
	 * @return The list of watched files and their metadata.
	 */
	suspend fun createWatchedFilesList(
		projectDir: Path,
		includeChecksum: Boolean = false,
	): List<SyncMetaModels.FileInfo> =
		collectWatchedFiles(projectDir).map { (file, attrs) ->
			FileInfo(
				relativePath = projectDir.relativize(file).pathString,
				canonicalPath = file.toRealPath().pathString,
				size = attrs.size(),
				mtime = attrs.lastModifiedTime().toMillis(),
				sha256 = if (includeChecksum) withContext(Dispatchers.Default) { file.sha256() } else null,
			)
		}

	/**
	 * Collect all the watched files in the given project directory.
	 *
	 * @param projectDir The project directory.
	 * @return The list of watched files and their basic file attributes.
	 */
	fun collectWatchedFiles(projectDir: Path): List<Pair<Path, BasicFileAttributes>> {
		val results = mutableListOf<Pair<Path, BasicFileAttributes>>()
		val visited = HashSet<Any?>()

		Files.walkFileTree(
			projectDir,
			object : SimpleFileVisitor<Path>() {
				override fun preVisitDirectory(
					path: Path,
					attributes: BasicFileAttributes,
				): FileVisitResult {
					val dirName = path.fileName?.toString() ?: ""
					if (dirName in excludedDirectoryNames) return FileVisitResult.SKIP_SUBTREE

					val key = runCatching { attributes.fileKey() }.getOrDefault(null)
					val id =
						key ?: runCatching { path.toRealPath().pathString }.getOrElse {
							path.toAbsolutePath().normalize().pathString
						}
					if (!visited.add(id)) return FileVisitResult.SKIP_SUBTREE
					return FileVisitResult.CONTINUE
				}

				override fun visitFile(
					path: Path,
					attributes: BasicFileAttributes,
				): FileVisitResult {
					val fileName = path.fileName?.toString() ?: ""
					if (fileName in watchedFileNames || watchedFileMatcher.matches(path)) {
						results.add(path to attributes)
					}

					return FileVisitResult.CONTINUE
				}

				override fun visitFileFailed(
					p0: Path,
					p1: IOException,
				): FileVisitResult =
					// ignore files we can't read
					FileVisitResult.CONTINUE
			},
		)

		return results
	}

	/**
	 * Read the sync metadata from the given file.
	 *
	 * @param file The file to read from.
	 * @return The sync metadata model.
	 */
	suspend fun loadSyncMetaFromFile(file: File): SyncMetaModels.SyncMeta =
		withContext(Dispatchers.IO) {
			readSyncMeta(file)
		}

	private fun readSyncMeta(file: File): SyncMetaModels.SyncMeta =
		file.inputStream().buffered().use { fileIn ->
			SyncMetaModels.SyncMeta.parseFrom(fileIn)
		}
}
