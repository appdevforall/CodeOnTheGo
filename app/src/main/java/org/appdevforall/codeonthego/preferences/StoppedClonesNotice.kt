package org.appdevforall.codeonthego.preferences

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.viewmodel.RunningClones

/**
 * Tells the user which clones turning Instant Wipe on stopped, and why, once each has deleted what it
 * wrote (ADFA-6510). The clone screen says it too, for a user who goes back to it.
 */
internal object StoppedClonesNotice {
	fun show(
		context: Context,
		clones: List<RunningClones.Clone>,
	) {
		if (clones.isEmpty()) return
		val activity =
			generateSequence(context) { (it as? ContextWrapper)?.baseContext }
				.filterIsInstance<ComponentActivity>()
				.firstOrNull() ?: return
		activity.lifecycleScope.launch {
			clones.forEach { it.ended.await() }
			val root = projectsRoot().name
			val message = clones.joinToString("\n\n") { activity.getString(R.string.instant_wipe_clone_stopped, it.url, it.dir.path, root) }
			MaterialAlertDialogBuilder(activity)
				.setTitle(R.string.instant_wipe_clone_stopped_title)
				.setMessage(message)
				.setPositiveButton(android.R.string.ok, null)
				.show()
		}
	}
}
