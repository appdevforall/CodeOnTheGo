package org.appdevforall.codeonthego.handlers.transform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.utils.Environment
import java.io.File

/** Reads and writes a project's stored transform counts off the main thread, one at a time (ADFA-7442). */
class TransformCountRepository(
	private val fileFor: (File) -> File = { dir -> Environment.getProjectCacheDir(dir).resolve(TransformCountStore.FILE_NAME) },
	private val io: CoroutineDispatcher = Dispatchers.IO,
) {
	private val lock = Mutex()

	suspend fun expected(
		projectDir: File,
		key: String,
	): ExpectedRun? = withContext(io) { lock.withLock { TransformCountStore(fileFor(projectDir)).expected(key) } }

	suspend fun record(
		projectDir: File,
		key: String,
		count: Int,
		durationMs: Int,
	): Boolean = withContext(io) { lock.withLock { TransformCountStore(fileFor(projectDir)).record(key, count, durationMs) } }
}
