package org.appdevforall.codeonthego.viewmodel

import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.ProgressMonitor

/**
 * A JGit monitor that stops the operation once a wipe has started. JGit runs in the app's own process,
 * which a wipe does not kill, and would otherwise write the repository back behind the shred.
 */
internal class StopOnWipe(
	private val wipeStarted: () -> Boolean,
) : ProgressMonitor by NullProgressMonitor.INSTANCE {
	override fun isCancelled(): Boolean = wipeStarted()
}
