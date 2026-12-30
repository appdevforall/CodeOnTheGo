package org.appdevforall.codeonthego.activities.editor

import org.appdevforall.codeonthego.models.SaveResult
import java.io.IOException

/**
 * A save-all that could not write every file. Its message is that of the first failure, [cause].
 *
 * @property saved what it did write.
 * @property storageFull whether a disk was full.
 */
class SaveAllFailedException(
	val saved: SaveResult,
	val storageFull: Boolean,
	cause: Exception,
) : IOException(cause.message, cause)
