package org.appdevforall.codeonthego.actions.debug

import android.content.Context
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.idetooltips.TooltipTag

/**
 * @author Akash Yadav
 */
class StepOutAction(
    context: Context
) : AbstractStepAction(R.drawable.ic_step_out) {
    override val id = "ide.debug.step-out"
    override var label = context.getString(R.string.debugger_step_out)
    override val order = 3
    override var tooltipTag = TooltipTag.DEBUGGER_ACTION_STEP_OUT

    override suspend fun execAction(data: ActionData) {
        debugClient?.stepOut()
    }
}
