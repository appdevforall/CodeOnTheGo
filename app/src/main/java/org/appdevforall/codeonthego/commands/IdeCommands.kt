package org.appdevforall.codeonthego.commands

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.di.APPLICATION_SCOPE
import org.appdevforall.codeonthego.shortcuts.KeymapStore
import org.koin.core.Koin
import org.koin.core.qualifier.named

/** The commands the IDE itself contributes, as opposed to actions wrapped as commands. */
object IdeCommands {
	/**
	 * Registers every built-in command in [registry], titled from [context]'s resources, taking the
	 * services commands depend on from [koin].
	 */
	fun registerAll(
		context: Context,
		registry: CommandRegistry,
		koin: Koin,
	) {
		registry.register(ShowSidebarCommand(context.getString(R.string.command_show_sidebar)))
		registry.register(ShowBottomPanelCommand(context.getString(R.string.command_show_bottom_panel)))
		registry.register(FindFilesCommand(context.getString(R.string.command_find_files)))
		registry.register(DismissCommand(context.getString(R.string.command_dismiss)))
		registry.register(
			OpenKeymapFileCommand(
				context.getString(R.string.command_open_keymap_file),
				koin.get<KeymapStore>()::userFile,
				koin.get<CoroutineScope>(named(APPLICATION_SCOPE)),
			),
		)
	}
}
