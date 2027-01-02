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

package org.appdevforall.codeonthego.lsp.java.actions

import android.content.Context
import android.graphics.drawable.Drawable
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.EditorActionItem
import org.appdevforall.codeonthego.actions.hasRequiredData
import org.appdevforall.codeonthego.actions.markInvisible
import org.appdevforall.codeonthego.actions.requireFile
import org.appdevforall.codeonthego.lsp.api.ILanguageClient
import org.appdevforall.codeonthego.lsp.api.ILanguageServerRegistry
import org.appdevforall.codeonthego.lsp.java.JavaCompilerProvider
import org.appdevforall.codeonthego.lsp.java.JavaLanguageServer
import org.appdevforall.codeonthego.lsp.java.R
import org.appdevforall.codeonthego.lsp.java.compiler.JavaCompilerService
import org.appdevforall.codeonthego.lsp.java.rewrite.Rewrite
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.utils.ILogger
import org.appdevforall.codeonthego.utils.flashError
import java.io.File

/**
 * Base class for java code actions
 *
 * @author Akash Yadav
 */
abstract class BaseJavaCodeAction : EditorActionItem {
	override var visible: Boolean = true
	override var enabled: Boolean = true
	override var icon: Drawable? = null
	override var requiresUIThread: Boolean = false
	override var location: ActionItem.Location = ActionItem.Location.EDITOR_CODE_ACTIONS

	protected abstract val titleTextRes: Int

	override fun prepare(data: ActionData) {
		super.prepare(data)
		if (
			!data.hasRequiredData(Context::class.java, JavaLanguageServer::class.java, File::class.java)
		) {
			markInvisible()
			return
		}

		if (titleTextRes != -1) {
			label = data[Context::class.java]!!.getString(titleTextRes)
		}

		val file = data.requireFile()
		val isJava = isJavaFileName(file.name)
		val module = IProjectManager.getInstance().findModuleForFile(file, false)

		visible = isJava
		enabled = isJava && module != null && module.artifactScopeOf(file) != null
	}

	fun performCodeAction(
		data: ActionData,
		result: Rewrite,
	) {
		// Called from postExec, on the main thread.
		val compiler =
			data.compilerIfReady() ?: run {
				onPerformCodeActionFailed(data)
				return
			}

		val actions =
			try {
				result.asCodeActions(compiler, label)
			} catch (e: Exception) {
				flashError(e.cause?.message ?: e.message)
				ILogger.ROOT.error(e.cause?.message ?: e.message, e)
				return
			}

		if (actions == null) {
			onPerformCodeActionFailed(data)
			return
		}

		data.getLanguageClient()?.performCodeAction(actions)
	}

	protected open fun onPerformCodeActionFailed(data: ActionData) {
		flashError(R.string.msg_codeaction_failed)
	}

	protected fun ActionData.requireLanguageServer(): JavaLanguageServer =
		ILanguageServerRegistry.default.getServer(JavaLanguageServer.SERVER_ID)
			as JavaLanguageServer

	protected fun ActionData.getLanguageClient(): ILanguageClient? = requireLanguageServer().client

	protected fun ActionData.requireCompiler(): JavaCompilerService {
		val module = IProjectManager.getInstance().findModuleForFile(requireFile(), false)
		requireNotNull(module) {
			"Cannot get compiler instance. Unable to find module for file: ${requireFile().name}"
		}
		return JavaCompilerProvider.get(module, requireFile())
	}

	/** [requireCompiler] for the main thread: null instead of waiting for a project reset. */
	protected fun ActionData.compilerIfReady(): JavaCompilerService? {
		val module = IProjectManager.getInstance().findModuleForFile(requireFile(), false) ?: return null
		return JavaCompilerProvider.getIfReady(module, requireFile().toPath())
	}
}

/**
 * Returns whether [name] names a regular Java source file, excluding `module-info.java` and
 * `package-info.java`, which declare no importable type.
 *
 * Decided by name alone, with no file-system access -- [BaseJavaCodeAction.prepare] runs on the UI
 * thread.
 */
internal fun isJavaFileName(name: String): Boolean = name.endsWith(".java") && name != "module-info.java" && name != "package-info.java"
