package org.appdevforall.codeonthego.activities.editor

import org.appdevforall.codeonthego.models.SaveResult

/**
 * Folds one saved file into [result]'s flags.
 *
 * `resourceXmlSaved` is what the post-save `generateSources()` call sites gate on - see the
 * rationale on [SaveResult.resourceXmlSaved]. `AndroidManifest.xml` sets it by name: it lives
 * outside every resource directory, and the generated `Manifest` class and the merged manifest
 * only refresh on that run. [isAndroidResource] is consulted only for a modified XML file whose
 * flag is still unset, so callers can pass the project-manager lookup without paying for it on
 * every save.
 */
internal fun accumulateSaveFlags(
	result: SaveResult,
	fileName: String,
	modified: Boolean,
	isAndroidResource: () -> Boolean,
) {
	if (!result.gradleSaved) {
		result.gradleSaved = modified && isGradleScript(fileName)
	}

	val isXml = fileName.endsWith(".xml")
	if (!result.xmlSaved) {
		result.xmlSaved = modified && isXml
	}

	if (!result.resourceXmlSaved) {
		result.resourceXmlSaved =
			modified && isXml && (fileName == MANIFEST_FILE_NAME || isAndroidResource())
	}
}

/** Whether saving a file with this name asks for a sync. */
internal fun isGradleScript(fileName: String) = fileName.endsWith(".gradle") || fileName.endsWith(".gradle.kts")

private const val MANIFEST_FILE_NAME = "AndroidManifest.xml"
