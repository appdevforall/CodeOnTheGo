package org.appdevforall.codeonthego.lsp.kotlin.compiler.services

import org.jetbrains.kotlin.com.intellij.diagnostic.PluginException
import org.jetbrains.kotlin.com.intellij.diagnostic.PluginProblemReporter

/**
 * Wraps a compiler failure without looking for a plugin to blame, as this server has none.
 *
 * IntelliJ registers its own reporter in `CoreImpl.xml`, which the standalone Analysis API never
 * loads. Without one, `PsiUtilCore.ensureValid` fails with a NullPointerException in place of the
 * message that names the invalid element and its file.
 */
class LspPluginProblemReporter : PluginProblemReporter {
	override fun createPluginExceptionByClass(
		errorMessage: String,
		cause: Throwable?,
		pluginClass: Class<*>,
	): PluginException = PluginException(errorMessage, cause, null)
}
