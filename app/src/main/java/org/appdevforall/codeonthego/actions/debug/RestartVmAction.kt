package org.appdevforall.codeonthego.actions.debug

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.requireContext
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.utils.getTextWithIcon

/**
 * @author Akash Yadav
 */
class RestartVmAction(
	context: Context,
) : AbstractDebuggerAction(R.drawable.ic_restart) {
	override val id = "ide.debug.restart-vm"
	override var label = context.getString(R.string.debugger_restart)
	override val order = 5
	override var tooltipTag = TooltipTag.DEBUGGER_ACTION_RESTART

	override suspend fun execAction(data: ActionData) {
		val context = data.requireContext()
		val client = IDEDebugClientImpl.getInstance()
		if (client == null) {
			// Android can destroy the editor, which owns the client, while the overlay stays up.
			withContext(Dispatchers.Main) {
				val appName = context.getString(R.string.app_name)
				val message = context.getTextWithIcon(R.string.debug_err_editor_closed, R.drawable.ic_db_startdebugger, appName)
				Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
			}
			return
		}
		// Not the editor's package first: that is already the next one when its launch was cancelled.
		DebugLauncher.launch(context, DebugLauncher.currentPackage ?: client.debugeePackage)
	}
}
