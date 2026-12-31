package org.appdevforall.codeonthego.debug

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * The Debug app card (ADFA-7162, D8): before a debug launch, guides the user to Developer options
 * "Select debug app", the only way to stop Android's "not responding" timers for a paused app.
 */
object DebugAppCard {
	private const val PREFS = "debug_app_card"

	// Main thread only. The id lets a closing card answer only the request that opened it.
	private var pending: CompletableDeferred<Boolean>? = null

	// Not from 0: a card that Android restored in a new process still has the id of the old one.
	private var pendingId = Random.nextInt()
	private var dismissedId: Int? = null

	fun state(
		context: Context,
		packageName: String,
	): DebugAppState {
		val resolver = context.contentResolver
		return DebugAppState.of(
			developerOptions =
				DebugAppState.developerOptions(
					enabled = Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0),
					sdk = Build.VERSION.SDK_INT,
				),
			debugApp = Settings.Global.getString(resolver, Settings.Global.DEBUG_APP),
			waitForDebugger = Settings.Global.getInt(resolver, Settings.Global.WAIT_FOR_DEBUGGER, 0),
			packageName = packageName,
		)
	}

	fun shouldShow(
		context: Context,
		packageName: String,
	) = when (state(context, packageName)) {
		DebugAppState.SELECTED -> false

		// Every debug launch fails while it is on, so the card shows even after Don't ask again.
		DebugAppState.WAIT_FOR_DEBUGGER_ON -> true

		else -> !isDontAsk(context, packageName)
	}

	fun isDontAsk(
		context: Context,
		packageName: String,
	) = prefs(context).getBoolean(packageName, false)

	fun setDontAsk(
		context: Context,
		packageName: String,
		dontAsk: Boolean,
	) = prefs(context).edit { putBoolean(packageName, dontAsk) }

	/** Shows the card and waits for the user. Returns whether to go on with the debug launch. */
	suspend fun ask(
		context: Context,
		packageName: String,
	): Boolean {
		val answer =
			withContext(Dispatchers.Main.immediate) {
				pending?.complete(false)
				val deferred = CompletableDeferred<Boolean>()
				pending = deferred
				pendingId++
				val intent =
					Intent(context, DebugAppActivity::class.java)
						.putExtra(DebugAppActivity.EXTRA_PACKAGE, packageName)
						.putExtra(DebugAppActivity.EXTRA_REQUEST, pendingId)
				if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
				context.startActivity(intent)
				deferred
			}
		return answer.await()
	}

	/** Answers a waiting card with no, so that its launch ends. The card closes when it comes to the front again. */
	suspend fun dismiss() =
		withContext(Dispatchers.Main.immediate) {
			if (pending != null) dismissedId = pendingId
			pending?.complete(false)
			pending = null
		}

	/** Whether another launch has taken the place of the one that opened the card. */
	internal fun isDismissed(request: Int) = request == dismissedId

	/** Called by the card. Returns false when no launch waits, as after CoGo was killed while Settings was in front. */
	internal fun answer(
		request: Int,
		debug: Boolean,
	): Boolean {
		val waiting = pending?.takeIf { request == pendingId } ?: return false
		// Before the answer, which can run the launch on, up to the next card.
		pending = null
		waiting.complete(debug)
		return true
	}

	private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
