/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.actions.etc

import android.content.Context
import android.view.MenuItem
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.EditorActivityAction
import org.appdevforall.codeonthego.actions.markInvisible
import org.appdevforall.codeonthego.actions.openApplicationModuleChooser
import org.appdevforall.codeonthego.idetooltips.TooltipTag.EDITOR_TOOLBAR_LAUNCH_APP
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.repositories.DebuggerEndpointRepository
import org.appdevforall.codeonthego.utils.IntentUtils
import org.appdevforall.codeonthego.utils.flashError
import org.koin.core.context.GlobalContext
import org.slf4j.LoggerFactory
import java.io.File

/**
 * An action to launch the already installed application on the device.
 *
 * @author Akash Yadav
 */
class LaunchAppAction(
	context: Context,
	override val order: Int,
) : EditorActivityAction() {
	override val id: String = "ide.editor.launchInstalledApp"
	override var requiresUIThread: Boolean = true

	override fun retrieveTooltipTag(isReadOnlyContext: Boolean) = EDITOR_TOOLBAR_LAUNCH_APP

	init {
		label = context.getString(R.string.title_launch_app)
		icon = ContextCompat.getDrawable(context, R.drawable.ic_open_external)
	}

	companion object {
		private val log = LoggerFactory.getLogger(LaunchAppAction::class.java)
	}

	override fun prepare(data: ActionData) {
		super.prepare(data)
		data.getActivity() ?: run {
			markInvisible()
			return
		}

		visible = true

		val projectManager = IProjectManager.getInstance()
		enabled = projectManager.getAndroidAppModules().isNotEmpty()
	}

	override suspend fun execAction(data: ActionData) {
		openApplicationModuleChooser(data) { app ->
			val variant = app.getSelectedVariant()

			log.debug("Selected variant: {}", variant?.name)

			if (variant == null) {
				flashError(R.string.err_selected_variant_not_found)
				return@openApplicationModuleChooser
			}

			val applicationId = variant.mainArtifact.applicationId
			if (applicationId == null) {
				log.error("Unable to launch application. variant.mainArtifact.applicationId is null")
				flashError(R.string.err_cannot_determine_package)
				return@openApplicationModuleChooser
			}

			log.info("Launching application: {}", applicationId)

			val projectDirPath = IProjectManager.getInstance().projectDirPath

			val activity = data.requireActivity()
			activity.activityScope.launch {
				// Awaited so the app's first report cannot arrive before its row exists.
				if (projectDirPath.isNotBlank()) {
					GlobalContext
						.get()
						.get<DebuggerEndpointRepository>()
						.recordLaunched(applicationId, File(projectDirPath))
				}
				IntentUtils.launchApp(
					context = activity,
					packageName = applicationId,
					logError = false,
				)
			}
		}
	}

	override fun getShowAsActionFlags(data: ActionData): Int {
		// prefer showing this in the overflow menu
		return MenuItem.SHOW_AS_ACTION_IF_ROOM
	}
}
