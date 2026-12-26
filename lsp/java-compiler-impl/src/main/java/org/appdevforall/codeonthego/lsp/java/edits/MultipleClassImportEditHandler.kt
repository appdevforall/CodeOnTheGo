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

package org.appdevforall.codeonthego.lsp.java.edits

import io.github.rosemoe.sora.widget.CodeEditor
import org.appdevforall.codeonthego.lsp.java.compiler.JavaCompilerService
import org.appdevforall.codeonthego.lsp.java.utils.EditHelper
import org.slf4j.LoggerFactory
import java.nio.file.Path

/**
 * Imports multiple classes at once.
 *
 * @param classes The fully qualified classnames to import.
 * @param imported The current imports of the given file.
 * @author Akash Yadav
 */
class MultipleClassImportEditHandler(
	private val classes: Set<String>,
	private val imported: Set<String>,
	file: Path,
) : AdvancedJavaEditHandler(file) {
	companion object {
		private val log = LoggerFactory.getLogger(MultipleClassImportEditHandler::class.java)
	}

	override fun performEdits(
		compiler: JavaCompilerService,
		editor: CodeEditor,
		completionItem: org.appdevforall.codeonthego.lsp.models.CompletionItem,
	) {
		val edits = mutableListOf<org.appdevforall.codeonthego.lsp.models.TextEdit>()
		for (className in classes) {
			try {
				edits.addAll(EditHelper.addImportIfNeeded(compiler, file, imported, className))
			} catch (err: Throwable) {
				log.error("Unable to compute edits to perform import for class: {}", className)
			}
		}

		// Each edit's position is computed independently against the same pre-edit AST, but
		// RewriteHelper applies them in sequence against the same live buffer -- an earlier
		// insertion shifts every line after it, invalidating a later edit's pre-computed
		// position. Applying bottom-to-top instead avoids that: inserting at a lower line never
		// shifts anything above it, so every not-yet-applied edit's position stays valid.
		val orderedEdits = edits.sortedByDescending { it.range.start }
		org.appdevforall.codeonthego.lsp.util.RewriteHelper
			.performEdits(orderedEdits, editor)
	}
}
