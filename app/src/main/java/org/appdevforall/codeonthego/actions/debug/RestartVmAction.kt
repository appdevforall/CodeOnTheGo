package org.appdevforall.codeonthego.actions.debug

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.requireContext
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.appdevforall.codeonthego.utils.DirectDebugLauncher
import org.appdevforall.codeonthego.utils.Experiment
import org.appdevforall.codeonthego.utils.Experiments
import org.appdevforall.codeonthego.utils.IntentUtils
import kotlin.time.Duration.Companion.seconds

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

	companion object {
		val RESTART_DELAY = 1.seconds
	}

	override suspend fun execAction(data: ActionData) {
		val context = data.requireContext()

		val client = IDEDebugClientImpl.getInstance() ?: return

		// The direct launcher ends the VM itself, after arming, so the restart is one start.
		if (Experiments.isOn(Experiment.DIRECT_DEBUG)) {
			DirectDebugLauncher.launch(context, client.debugeePackage)
			return
		}

		// kill the current VM
		client.killVm()

		// wait for some time
		delay(RESTART_DELAY)

		// then launch the debugee again
		IDEDebugClientImpl.getInstance()?.let { safeClient ->
			withContext(Dispatchers.Main.immediate) {
				IntentUtils.launchApp(
					context = context,
					packageName = safeClient.debugeePackage,
					debug = true,
				)
			}
		}
	}
}
