package org.appdevforall.codeonthego.actions.build

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.BaseBuildAction
import org.appdevforall.codeonthego.actions.markInvisible
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.requestBuildCancellation
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * @author Akash Yadav
 */
abstract class AbstractCancellableRunAction(
	context: Context,
	@param:StringRes private val labelRes: Int,
	@param:DrawableRes private val iconRes: Int,
) : BaseBuildAction() {
	// Execute on UI thread as this action might try to show dialogs to the user
	final override var requiresUIThread: Boolean = true

	init {
		label = context.getString(labelRes)
		icon = ContextCompat.getDrawable(context, iconRes)
		enabled = false
	}

	override fun prepare(data: ActionData) {
		super.prepare(data)
		val context =
			data.getActivity() ?: run {
				markInvisible()
				return
			}

		if (data
				.getActivity()
				.isBuildInProgress() &&
			id == QuickRunAction.ID
		) {
			label = context.getString(R.string.title_cancel_build)
			icon = ContextCompat.getDrawable(context, R.drawable.ic_stop_daemons)
		} else {
			label = context.getString(labelRes)
			icon = ContextCompat.getDrawable(context, iconRes)
		}

		visible = true
		enabled = true
	}

	/**
	 * Called before the action is executed.
	 *
	 * @param data The action data.
	 * @return Whether to continue executing the action.
	 */
	protected open suspend fun preExec(data: ActionData): Boolean = true

	final override suspend fun execAction(data: ActionData): Any {
		if (!preExec(data)) return false

		if (data.getActivity().isBuildInProgress()) {
			return cancelBuild()
		}

		// An internal build can own the slot without driving the editor's build UI, so this button
		// correctly still reads "Run" rather than offering to cancel.
		if (refuseWhileSlotBusy(data)) return false

		return doExec(data)
	}

	protected abstract fun doExec(data: ActionData): Any

	protected fun cancelBuild(): Boolean {
		val builder = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
		if (builder?.isToolingServerStarted() != true) {
			flashError(org.appdevforall.codeonthego.projects.R.string.msg_tooling_server_unavailable)
			return false
		}

		requestBuildCancellation(builder)
		return true
	}

	companion object {
		@JvmStatic
		protected val log: Logger =
			LoggerFactory.getLogger(AbstractCancellableRunAction::class.java)

		/**
		 * Whether the USER has a build running - what the stop affordance, the progress bar
		 * and the disabled-during-build actions key off. Reads
		 * [BuildService.isUserVisibleBuildInProgress], not the raw flag, so Quick Build's own
		 * proxy app build (same Gradle path, nobody asked for it) does not make this button claim
		 * to cancel a build the user never started.
		 */
		fun EditorHandlerActivity?.isBuildInProgress(): Boolean {
			val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
			return this?.editorViewModel?.let { it.isInitializing || it.isBuildInProgress } == true ||
				buildService?.isUserVisibleBuildInProgress == true
		}
	}
}
