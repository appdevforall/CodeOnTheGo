package org.appdevforall.codeonthego.lsp.debug

import org.appdevforall.codeonthego.lsp.debug.model.Location

/** Why and where an application being debugged is paused. */
sealed interface DebugStop {
	/** The user paused it: there is no one thread or line to show. */
	data object ByUser : DebugStop

	/** A breakpoint or a finished step paused it. */
	data class At(
		val threadId: String,
		val location: Location,
	) : DebugStop
}
