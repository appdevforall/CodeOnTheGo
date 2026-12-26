package org.appdevforall.codeonthego.ui

import org.adfa.constants.PLUGIN_ARCHIVE_EXTENSION
import org.adfa.constants.TEMPLATE_ARCHIVE_EXTENSION
import java.io.File

/** Extensions the editor opens read-only, as a listing of the archive's contents. */
internal val ARCHIVE_EXTENSIONS = setOf("apk", PLUGIN_ARCHIVE_EXTENSION, TEMPLATE_ARCHIVE_EXTENSION, "zip")

/** The largest file, in bytes, whose text the editor loads. */
internal const val MAX_EDITOR_FILE_BYTES = 10L * 1024 * 1024

internal val File.isArchive: Boolean
	get() = extension.lowercase() in ARCHIVE_EXTENSIONS

/** Never true for an archive: the editor shows its listing, not its bytes. */
internal fun File.isTooLargeForEditor(): Boolean = !isArchive && length() > MAX_EDITOR_FILE_BYTES
