package org.appdevforall.codeonthego.preferences

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * The rehearsal a Security switch asks for before its feature turns on. Some phones keep a gesture for
 * themselves, such as three fingers for a screenshot, and no app can ask Android which: only a gesture that
 * worked shows that it works here. Without that, Instant Hide could lock the user in the game.
 *
 * Make one each time the switch is built. The answer is an activity result, so it still reaches a Settings
 * screen that was recreated while the rehearsal was up. A rehearsal that never answers, its task swiped away
 * or the app killed, leaves the feature off.
 */
internal class Rehearsal(
	private val context: Context,
	private val screen: Class<out Activity>,
	onEnd: (finished: Boolean) -> Unit,
) {
	private var running = false

	private val launcher =
		activityOf(context)?.activityResultRegistry?.register(screen.name, ActivityResultContracts.StartActivityForResult()) {
			running = false
			onEnd(it.resultCode == Activity.RESULT_OK)
		}

	/** Does nothing while one runs: leaving a second one, from a quick second tap, would say the feature is off. */
	fun start() {
		if (running) return
		running = true
		launcher?.launch(Intent(context, screen))
	}
}

internal fun activityOf(context: Context): ComponentActivity? =
	generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<ComponentActivity>().firstOrNull()
