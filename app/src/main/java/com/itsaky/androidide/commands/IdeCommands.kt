package com.itsaky.androidide.commands

import android.content.Context
import com.itsaky.androidide.R

/** The commands the IDE itself contributes, as opposed to actions wrapped as commands. */
object IdeCommands {
	/** Registers every built-in command in [registry], titled from [context]'s resources. */
	fun registerAll(
		context: Context,
		registry: CommandRegistry,
	) {
		registry.register(ShowSidebarCommand(context.getString(R.string.command_show_sidebar)))
		registry.register(ShowBottomPanelCommand(context.getString(R.string.command_show_bottom_panel)))
	}
}
