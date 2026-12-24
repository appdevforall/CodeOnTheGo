package org.appdevforall.codeonthego.actions.debug

import android.content.Context
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.requireContext
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl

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
		val client = IDEDebugClientImpl.getInstance() ?: return
		// The session disposes the VM, then arms and ends the app itself, so the restart is one start.
		DebugLauncher.launch(context, client.debugeePackage)
	}
}
