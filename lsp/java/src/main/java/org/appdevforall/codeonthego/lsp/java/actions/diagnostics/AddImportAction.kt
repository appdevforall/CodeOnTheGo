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
package org.appdevforall.codeonthego.lsp.java.actions.diagnostics

import android.content.Context
import android.view.View
import android.widget.ListView
import com.google.common.collect.Iterables.toArray
import jdkx.tools.Diagnostic
import jdkx.tools.JavaFileObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.hasRequiredData
import org.appdevforall.codeonthego.actions.markInvisible
import org.appdevforall.codeonthego.actions.newDialogBuilder
import org.appdevforall.codeonthego.actions.requireContext
import org.appdevforall.codeonthego.actions.requireFile
import org.appdevforall.codeonthego.actions.requirePath
import org.appdevforall.codeonthego.idetooltips.TooltipManager
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.indexing.service.IndexingState
import org.appdevforall.codeonthego.javac.services.util.JavaDiagnosticUtils
import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.java.JavaCompilerProvider
import org.appdevforall.codeonthego.lsp.java.actions.BaseJavaCodeAction
import org.appdevforall.codeonthego.lsp.java.models.DiagnosticCode
import org.appdevforall.codeonthego.lsp.java.rewrite.AddImport
import org.appdevforall.codeonthego.lsp.models.CodeActionItem
import org.appdevforall.codeonthego.lsp.models.DiagnosticItem
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.util.StringSearch
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.applyLongPressRecursively
import org.appdevforall.codeonthego.utils.flashError
import org.slf4j.LoggerFactory

/** @author Akash Yadav */
class AddImportAction : BaseJavaCodeAction() {
	override val id: String = "ide.editor.lsp.java.diagnostics.addImport"
	override var label: String = ""
	private val diagnosticCode = DiagnosticCode.NOT_IMPORTED.id

	override val titleTextRes: Int = R.string.action_import_classes
	override var tooltipTag: String = TooltipTag.EDITOR_CODE_ACTIONS_FIX_IMPORTS

	companion object {
		private val log = LoggerFactory.getLogger(AddImportAction::class.java)
	}

	override fun prepare(data: ActionData) {
		super.prepare(data)

		if (!visible || !data.hasRequiredData(DiagnosticItem::class.java)) {
			markInvisible()
			return
		}

		val diagnostic = data.get(DiagnosticItem::class.java)!!
		if (diagnosticCode != diagnostic.code || diagnostic.extra !is Diagnostic<*>) {
			markInvisible()
			return
		}

		/*
		 * Optimistic visibility: decide from the diagnostic alone. Resolving actual candidates queries
		 * the index, which is SQLite-backed I/O that must not run here -- this runs synchronously on
		 * the UI thread when the code-action menu is filled. execAction resolves candidates in the
		 * background instead.
		 */
		@Suppress("UNCHECKED_CAST")
		val jcDiagnostic =
			JavaDiagnosticUtils.asJCDiagnostic(diagnostic.extra as Diagnostic<out JavaFileObject>)
		if (jcDiagnostic == null) {
			markInvisible()
			return
		}

		// BaseJavaCodeAction disables it outside any module, where execAction has nothing to offer.
		if (!enabled) {
			markInvisible()
		}
	}

	override suspend fun execAction(data: ActionData): Any {
		@Suppress("UNCHECKED_CAST")
		val diagnostic =
			JavaDiagnosticUtils.asUnwrapper(
				data.get(DiagnosticItem::class.java)!!.extra as Diagnostic<out JavaFileObject>,
			)!!
		val simpleName = diagnostic.d.args[1].toString()
		val nioPath = data.requirePath()

		return withContext(Dispatchers.IO) {
			val module = IProjectManager.getInstance().findModuleForFile(data.requireFile(), false)
			if (module == null) {
				return@withContext ImportCandidates.None(simpleName)
			}

			val compiler = JavaCompilerProvider.get(module, data.requireFile())
			val importingPackage = StringSearch.packageName(nioPath)
			val candidates = compiler.findImportableQualifiedNames(simpleName, importingPackage)

			if (candidates.isEmpty()) {
				return@withContext ImportCandidates.None(simpleName)
			}

			ImportCandidates.Found(
				titles = candidates,
				rewrites = candidates.map { AddImport(nioPath, it) },
			)
		}
	}

	override fun postExec(
		data: ActionData,
		result: Any,
	) {
		if (result is ImportCandidates.None) {
			val context = data.requireContext()
			val state =
				ProjectManagerImpl
					.getInstance()
					.indexingServiceManager.state.value
			flashError(
				noImportableClassMessage(
					simpleName = result.simpleName,
					state = state,
					template = context.getString(R.string.msg_no_importable_class),
					indexingTemplate = context.getString(R.string.msg_no_importable_class_indexing),
				),
			)
			return
		}

		if (result !is ImportCandidates.Found) {
			return
		}

		val module = IProjectManager.getInstance().findModuleForFile(data.requireFile(), false)
		if (module == null) {
			markInvisible()
			return
		}

		val client = data.getLanguageClient() ?: return
		// postExec runs on the main thread, so it must not wait for a project reset. One is pending only
		// if the project re-synced since execAction looked the candidates up.
		val compiler = JavaCompilerProvider.getIfReady(module, data.requirePath())
		if (compiler == null) {
			log.warn("Java compilers not ready; cannot add the import")
			return
		}
		val actions = mutableListOf<CodeActionItem>()

		for (index in result.rewrites.indices) {
			val name = result.titles[index]
			val rewrite = result.rewrites[index]
			rewrite.asCodeActions(compiler, name)?.let { actions.add(it) }
		}

		when (actions.size) {
			0 -> {
				log.warn("No rewrites found. Cannot perform action")
			}

			1 -> {
				client.performCodeAction(actions[0])
			}

			else -> {
				showImportChooser(data, result.titles, actions, client)
			}
		}
	}

	/**
	 * Shows the import chooser and makes every part of it long-pressable for help.
	 *
	 * [applyLongPressRecursively] skips [ListView] subtrees, so the item list needs its own
	 * listener -- the dialog chrome and the rows are wired separately (ADFA-4510).
	 */
	private fun showImportChooser(
		data: ActionData,
		titles: List<String>,
		actions: List<CodeActionItem>,
		client: ILanguageClient,
	) {
		val context = data.requireContext()
		val builder = newDialogBuilder(data)
		builder.setTitle(label)
		builder.setItems(toArray(titles, String::class.java)) { d, w ->
			d.dismiss()
			client.performCodeAction(actions[w])
		}

		val dialog = builder.create()

		dialog.listView?.setOnItemLongClickListener { _, view, _, _ ->
			showDialogTooltip(context, view)
			true
		}

		dialog.setOnShowListener {
			val root = dialog.window?.decorView ?: return@setOnShowListener
			root.applyLongPressRecursively {
				showDialogTooltip(context, root)
				true
			}
		}

		dialog.show()
	}

	private fun showDialogTooltip(
		context: Context,
		anchor: View,
	) {
		TooltipManager.showIdeCategoryTooltip(
			context,
			anchor,
			TooltipTag.EDITOR_CODE_ACTIONS_FIX_IMPORTS_DIALOG,
		)
	}
}

/**
 * The outcome of resolving import candidates for an unresolved symbol.
 */
internal sealed interface ImportCandidates {
	/** A candidate class per title, each mapped to the rewrite that imports it. */
	data class Found(
		val titles: List<String>,
		val rewrites: List<AddImport>,
	) : ImportCandidates

	/** No importable class named [simpleName] was found. */
	data class None(
		val simpleName: String,
	) : ImportCandidates
}

/**
 * The message [AddImportAction.postExec] flashes when no importable class is named [simpleName]:
 * [template] normally, or [indexingTemplate] while [state] says library indexing is still in
 * progress, since a class matching [simpleName] can still turn up once indexing finishes.
 */
internal fun noImportableClassMessage(
	simpleName: String,
	state: IndexingState,
	template: String,
	indexingTemplate: String,
): String {
	val chosen = if (state is IndexingState.Indexing) indexingTemplate else template
	return String.format(chosen, simpleName)
}
