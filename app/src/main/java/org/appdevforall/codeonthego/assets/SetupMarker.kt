package org.appdevforall.codeonthego.assets

import org.appdevforall.codeonthego.utils.Environment
import java.io.File
import java.nio.file.Files

/**
 * A file that exists from when setup starts writing the tools until it succeeds, so that a launch
 * after Android closed the app halfway can tell (ADFA-7796). The JDK and the SDK folder are both in
 * place before setup ends, so finding them proves nothing.
 *
 * It marks unfinished setups, not finished ones: installs older than the marker have none and must
 * not go through setup again.
 */
internal object SetupMarker {
	private const val FILE_NAME = ".setup-unfinished"

	// The fallback is for a cold start that gets here before Environment.init(), as in SetupState.kt.
	private val file: File
		get() = File(Environment.ROOT ?: File(Environment.DEFAULT_ROOT), FILE_NAME)

	fun exists(): Boolean = file.exists()

	/** Throws if the file cannot be created: without it, a kill would go unnoticed. */
	fun create() {
		file.createNewFile()
	}

	/** Throws if the file cannot be deleted. */
	fun delete() {
		Files.deleteIfExists(file.toPath())
	}
}
