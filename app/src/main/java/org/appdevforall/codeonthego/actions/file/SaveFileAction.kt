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

package org.appdevforall.codeonthego.actions.file

import android.content.Context
import androidx.core.content.ContextCompat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.EditorRelatedAction
import org.appdevforall.codeonthego.activities.editor.SaveAllFailedException
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.models.SaveResult
import org.appdevforall.codeonthego.quickbuild.GenerateSourcesDeferral
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashSuccess
import org.slf4j.LoggerFactory

/** @author Akash Yadav */
class SaveFileAction(
	context: Context,
	override val order: Int,
) : EditorRelatedAction() {
	override var requiresUIThread: Boolean = false

	override fun retrieveTooltipTag(isReadOnlyContext: Boolean): String = TooltipTag.EDITOR_TOOLBAR_QUICK_SAVE

	override val id: String = ID

	companion object {
		private val log = LoggerFactory.getLogger(SaveFileAction::class.java)
		const val ID = "ide.editor.files.saveAll"
	}

	init {
		label = context.getString(R.string.save)
		icon = ContextCompat.getDrawable(context, R.drawable.ic_save)
	}

	override fun prepare(data: ActionData) {
		super.prepare(data)
		val context =
			data.getActivity() ?: run {
				visible = false
				enabled = false
				return
			}

		visible = context.editorViewModel.getOpenedFiles().isNotEmpty()
		enabled = context.areFilesModified() && !context.areFilesSaving()
	}

	override suspend fun execAction(data: ActionData): ResultWrapper {
		val context = data.getActivity() ?: return ResultWrapper()

		if (context.areFilesSaving()) {
			return ResultWrapper(isAlreadySaving = true)
		}

		return try {
			// Cannot use context.saveAll() because this.execAction is called on non-UI thread
			// and saveAll call will result in UI actions
			ResultWrapper(result = context.saveAllResult())
		} catch (error: Throwable) {
			log.error("Failed to save file", error)
			ResultWrapper(failure = error as? SaveAllFailedException)
		}
	}

	override fun postExec(
		data: ActionData,
		result: Any,
	) {
		if (result is ResultWrapper && result.result != null) {
			val context = data.requireActivity()

			if (result.isAlreadySaving) {
				context.flashError(R.string.msg_files_being_saved)
				return
			}

			// show save notification before calling 'notifySyncNeeded' so that the file save notification
			// does not overlap the sync notification
			context.flashSuccess(R.string.all_saved)

			// Which flags warrant which follow-up is decided by saveFollowUpFor; this only performs
			// the follow-ups. The regenerate goes through the deferral: immediate with no Quick
			// Build session, parked and coalesced until the session pipeline settles with one
			// (see GenerateSourcesDeferral).
			val followUp = saveFollowUpFor(result.result)
			// First, because the resource build below takes the Gradle slot, and then no sync prompt shows.
			if (followUp.markSyncNeeded) {
				context.editorViewModel.isSyncNeeded = true
			}

			if (followUp.regenerateSources) {
				GenerateSourcesDeferral.notifyResourceSaved()
			}

			context.invalidateOptionsMenu()
		} else {
			log.error("Failed to save file")
			flashError(R.string.save_failed)

			// The resource files that were saved are clean now, so no later save asks for their R fields.
			// Only the Save button does it: before a Run, the success of this build would look like the
			// result of the Run that was stopped. A full disk has no room for a build.
			val failure = (result as? ResultWrapper)?.failure
			if (failure != null && !failure.storageFull && failure.saved.resourceXmlSaved) {
				GenerateSourcesDeferral.notifyResourceSaved()
			}
		}
	}

	inner class ResultWrapper(
		val isAlreadySaving: Boolean = false,
		val result: SaveResult? = null,
		val failure: SaveAllFailedException? = null,
	)
}
