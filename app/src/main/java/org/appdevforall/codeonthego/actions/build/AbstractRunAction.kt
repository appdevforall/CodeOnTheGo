package org.appdevforall.codeonthego.actions.build

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.isPluginProject
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.TargetRuntimeArgs
import org.appdevforall.codeonthego.utils.flashError

/**
 * @author Akash Yadav
 */
abstract class AbstractRunAction(
	context: Context,
	@StringRes labelRes: Int,
	@DrawableRes iconRes: Int,
) : AbstractModuleAssemblerAction(context, labelRes, iconRes) {
	// Run and Debug install the same APK, so switching between them needs no rebuild (ADFA-7162).
	// A plugin runs inside CoGo and is never debugged this way, so it gets no runtime.
	override val gradleArgs: List<String>
		get() =
			if (IProjectManager.getInstance().isPluginProject()) {
				emptyList()
			} else {
				TargetRuntimeArgs.forRunAndDebug(IDEApplication.instance)
			}

	// Building now would reinstall over the app that a debug launch is starting. While a build runs, the
	// tap cancels it.
	override suspend fun preExec(data: ActionData): Boolean {
		if (!DebugLauncher.isLaunching || data.getActivity().isBuildInProgress()) return super.preExec(data)
		val activity = data.requireActivity()
		withContext(Dispatchers.Main.immediate) { activity.flashError(R.string.debug_err_launch_running) }
		return false
	}
}
