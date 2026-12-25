package org.appdevforall.codeonthego.utils

import android.content.Context
import android.content.res.Resources
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.appdevforall.codeonthego.R

/**
 * Returns the question asked before deleting [projectNames]: how many projects, then each name
 * on its own line.
 */
fun deleteProjectsMessage(
	resources: Resources,
	projectNames: List<String>,
): String {
	require(projectNames.isNotEmpty()) { "There are no projects to delete" }
	val question = resources.getQuantityString(R.plurals.msg_delete_projects, projectNames.size, projectNames.size)
	val names = projectNames.joinToString("\n") { resources.getString(R.string.msg_delete_projects_item, it) }
	return "$question\n\n$names"
}

/**
 * Builds the dialog that asks before deleting [projectNames], naming each one. [onDelete] runs
 * only when the user taps Delete.
 */
fun deleteProjectsDialog(
	context: Context,
	projectNames: List<String>,
	onDelete: () -> Unit,
): MaterialAlertDialogBuilder =
	MaterialAlertDialogBuilder(context)
		.setTitle(R.string.delete_project)
		.setMessage(deleteProjectsMessage(context.resources, projectNames))
		.setNegativeButton(R.string.cancel) { dialog, _ -> dialog.dismiss() }
		.setPositiveButton(R.string.delete) { _, _ -> onDelete() }
