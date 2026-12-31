package org.appdevforall.codeonthego.actions.build

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.handleMissingOverlayPermission
import org.appdevforall.codeonthego.actions.showDebuggerNotReadyMessage
import org.appdevforall.codeonthego.debug.DebugAppCard
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lsp.api.ILanguageServerRegistry
import org.appdevforall.codeonthego.lsp.java.JavaLanguageServer
import org.appdevforall.codeonthego.lsp.java.debug.JdwpOptions
import org.appdevforall.codeonthego.project.AndroidModels
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.api.AndroidModule
import org.appdevforall.codeonthego.projects.isPluginProject
import org.appdevforall.codeonthego.quickbuild.QuickBuildProjectSupport
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.PermissionsHelper
import org.appdevforall.codeonthego.utils.flashError

/**
 * Run the application to
 *
 * @author Akash Yadav
 */
class DebugAction(
	context: Context,
	override val order: Int,
) : AbstractRunAction(
		context = context,
		labelRes = R.string.action_start_debugger,
		iconRes = R.drawable.ic_db_startdebugger,
	) {
	override val id = ID

	override fun retrieveTooltipTag(isReadOnlyContext: Boolean) = TooltipTag.EDITOR_TOOLBAR_DEBUG

	companion object {
		const val ID = "ide.editor.build.debug"
	}

	override fun prepare(data: ActionData) {
		super.prepare(data)

		if (IProjectManager.getInstance().isPluginProject()) {
			visible = false
			return
		}

		enabled = JdwpOptions.JDWP_ENABLED && !data.getActivity().isBuildInProgress()
	}

	// Only debuggable variants get the target runtime, so a release build could never be reached.
	public override fun resolveBuildVariant(
		data: ActionData,
		module: AndroidModule,
		selectedVariant: AndroidModels.AndroidVariant,
	): AndroidModels.AndroidVariant? {
		if (!QuickBuildProjectSupport.isReleaseVariant(selectedVariant.name)) return selectedVariant
		val activity = data.requireActivity()
		activity.flashError(activity.getString(R.string.debug_err_release_variant, selectedVariant.name))
		return null
	}

	override suspend fun preExec(data: ActionData): Boolean {
		val activity = data.requireActivity()

		// Building now would reinstall over the app that launch is starting.
		if (DebugLauncher.isLaunching) {
			withContext(Dispatchers.Main.immediate) { activity.flashError(R.string.debug_err_launch_running) }
			return false
		}

		val javaLsp =
			ILanguageServerRegistry.default
				.getServer(JavaLanguageServer.SERVER_ID)
		if (javaLsp?.debugAdapter?.isReady != true) {
			withContext(Dispatchers.Main.immediate) {
				showDebuggerNotReadyMessage(activity)
			}
			return false
		}

		val overlayState =
			withContext(Dispatchers.Main.immediate) {
				PermissionsHelper.getOverlayPermissionState(activity)
			}

		if (overlayState != PermissionsHelper.OverlayPermissionState.GRANTED) {
			handleMissingOverlayPermission(activity, overlayState, onError = {
				log.error("Failed to launch overlay settings", it)
			})
			return false
		}

		// A waiting card's Debug now would launch the app that this build is about to replace.
		DebugAppCard.dismiss()
		return true
	}
}
