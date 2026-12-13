package org.appdevforall.codeonthego.quickbuild

import androidx.annotation.StringRes
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.cotg.quickbuild.domain.session.QuickBuildStatus
import org.appdevforall.cotg.quickbuild.domain.session.SessionFailure

/**
 * What the editor's one-line bottom status bar should do for a Quick Build status change.
 *
 * The bar is the same surface a standard Gradle build narrates task-by-task, so Quick Build uses it
 * the same way: compiling, landed, BUILD FAILED. Resource ids rather than strings so the mapping
 * stays a pure JVM function (testable without a Context) while the surface stays translatable -
 * unlike [quickBuildOutputLines], whose Build Output copy is deliberately untranslated log text.
 */
sealed interface QuickBuildStatusBarUpdate {
	/**
	 * Replace the bar's text.
	 *
	 * @property text the string resource to show.
	 * @property args positional format arguments for [text], in order.
	 * @property onlyIfOwned apply only if Quick Build's text is still on the bar, so a passive
	 *   refresh cannot clobber a line another writer took over.
	 * @property tapLabel set for a [text] that asks for a tap: a tap on the line then does what a
	 *   tap on the Quick Build button does, and this is what TalkBack says the tap does. Null for
	 *   a line that is plain text. The tap lasts only while this text is on the bar; the next
	 *   write to the bar, by anyone, drops it.
	 */
	data class Show(
		@param:StringRes @get:StringRes val text: Int,
		val args: List<Any> = emptyList(),
		val onlyIfOwned: Boolean = false,
		@param:StringRes @get:StringRes val tapLabel: Int? = null,
	) : QuickBuildStatusBarUpdate

	/** Clear the bar - but only if the last write was Quick Build's (the caller tracks that). */
	data object Clear : QuickBuildStatusBarUpdate
}

/**
 * The status the bar was last told about, held for the activity's lifetime rather than the
 * collector's.
 *
 * [quickBuildStatusBarUpdate] reads a null previous as "this bar is new" and writes the sticky
 * states - a failed start, an invalidation, a stopped compiler - without checking who owns the
 * line. That is what an activity recreation needs. But the status collector re-runs on every
 * onStart and the status is a replaying StateFlow, so a tracker scoped to the collector makes
 * every return to the editor look like a new bar: Quick Build fails to start, a standard run
 * then writes its own result line, and backgrounding CoGo and returning re-stomps that line with
 * "could not start". Holding the tracker on the activity keeps a first emission meaning a new
 * bar, which is the distinction the sticky states are gated on.
 */
class QuickBuildStatusTracker {
	/** The last recorded status, or null while the bar is new and nothing has been shown. */
	var previous: QuickBuildStatus? = null
		private set

	/** Records [status] as what the bar has now been told. */
	fun record(status: QuickBuildStatus) {
		previous = status
	}
}

/**
 * Maps a status change to a status-bar update, or null to leave the bar untouched.
 *
 * Unlike [quickBuildOutputLines] this does not suppress the first emission wholesale: the bar shows
 * state, not history, so an in-progress or failed session must still read correctly after an
 * activity recreation. Only the resting states stay silent on first emission, so a "Project
 * initialized" message is not stomped by a session that has nothing to say.
 *
 * @param previous the status before this change; null on the first emission after subscribing.
 * @param current the status now.
 * @return the update to apply, or null for no change.
 */
fun quickBuildStatusBarUpdate(
	previous: QuickBuildStatus?,
	current: QuickBuildStatus,
): QuickBuildStatusBarUpdate? =
	when (val transition = quickBuildTransition(previous, current)) {
		QuickBuildTransition.None -> {
			null
		}

		QuickBuildTransition.SessionStopped -> {
			QuickBuildStatusBarUpdate.Clear
		}

		QuickBuildTransition.StartFailed -> {
			// The flash fades and Build Output may be collapsed, so the bar keeps the one line
			// that explains the error-toned bolt and names the gesture that retries. Mirrors
			// the parked-rebaseline text; a save also clears this (via SessionStopped -> Clear).
			QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_start_failed)
		}

		QuickBuildTransition.StartRefused -> {
			// Not a failure: Quick Build is deliberately off here, and a retry cannot help. The text
			// says "tap for details", so the line itself takes the tap: it runs the button's tap,
			// which re-runs the cheap check and shows the full refusal again.
			QuickBuildStatusBarUpdate.Show(
				R.string.quick_build_status_off_sqlite_debugger,
				tapLabel = R.string.quick_build_status_off_sqlite_debugger_action,
			)
		}

		is QuickBuildTransition.ProvisioningStarted -> {
			when (transition.kind) {
				is ProvisioningKind.Rebaseline -> {
					// The bar has no room for the reason; Build Output names it.
					QuickBuildStatusBarUpdate.Show(R.string.quick_build_rebuilding)
				}

				ProvisioningKind.Restart -> {
					QuickBuildStatusBarUpdate.Show(R.string.quick_build_restarting)
				}

				ProvisioningKind.Initial -> {
					QuickBuildStatusBarUpdate.Show(R.string.quick_build_provisioning)
				}
			}
		}

		is QuickBuildTransition.Compiling -> {
			QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_compiling)
		}

		is QuickBuildTransition.Settled -> {
			upToDateUpdate(previous, transition.status)
		}

		is QuickBuildTransition.FailureReported -> {
			if (transition.isRepeat) {
				null
			} else if (transition.failure is SessionFailure.DeployError) {
				// The build succeeded and only the delivery failed, which is what the Build
				// Output pane says; BUILD FAILED here sends the reader looking for a compile
				// error that does not exist.
				//
				// When the app simply is not open, the whole fix is one tap - so say that
				// here rather than spend the bar pointing at Build Output for a sentence
				// short enough to fit on the bar.
				if (transition.failure.appNotRunning) {
					QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_app_not_running)
				} else {
					QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_deploy_failed)
				}
			} else {
				QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_failed)
			}
		}

		is QuickBuildTransition.FullBuildNeeded -> {
			// Parked after a failed rebaseline the icon already colors as an error - the bar
			// must not narrate ordinary upcoming work next to it. A save with a fix retries by
			// itself, so that is the gesture to name.
			if (transition.awaitingRetry) {
				QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_rebuild_failed)
			} else {
				QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_needs_full_build)
			}
		}

		is QuickBuildTransition.DaemonStopped -> {
			// After a failed respawn nothing is restarting it, so the "restarting" line asserts
			// work that is not happening - and it contradicts the snackbar that just said the
			// restart failed and asked for a tap.
			if (transition.restartFailed) {
				QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_compiler_down)
			} else {
				QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_reconnecting)
			}
		}
	}

/**
 * The update for reaching [QuickBuildStatus.UpToDate], which is both "a build just landed" and
 * the session's resting state.
 *
 * @param previous the status before this change.
 * @param current the up-to-date status now.
 * @return the update, or null when arriving here is not news (settling, or first emission).
 */
private fun upToDateUpdate(
	previous: QuickBuildStatus?,
	current: QuickBuildStatus.UpToDate,
): QuickBuildStatusBarUpdate? =
	when {
		// First emission: this collector has not seen the build land, only the state it left
		// behind. The StateFlow replays its value to every re-collect, so announcing from here
		// re-announces a build that landed minutes ago - on every return to the editor, over
		// whatever the bar is showing now, not only on a recreation.
		previous == null -> {
			null
		}

		// A duration means a build landed - the moment BUILD FAILED must be overwritten.
		current.buildDurationMillis != null -> {
			val text =
				if (current.restarted) {
					R.string.quick_build_status_restarted
				} else {
					R.string.quick_build_status_reloaded
				}
			// Generations are internal bookkeeping - the bar shows only the duration, in the
			// same seconds format the Build Output pane uses, since it is the same loop.
			// !! is safe: this branch is guarded by buildDurationMillis != null above.
			QuickBuildStatusBarUpdate.Show(
				text,
				listOf(seconds(current.buildDurationMillis!!)),
			)
		}

		// Settling after a landed build: keep the reloaded line visible.
		previous is QuickBuildStatus.UpToDate -> {
			null
		}

		// Out of any transient state (a cancelled build, a respawned daemon, a cleared
		// failure) with nothing deployed: Quick Build's own transient text must not linger,
		// but this is a passive refresh, not a build landing - if a standard build's task or
		// result line has taken the bar meanwhile (the external-build baseline refresh lands
		// exactly here), that line stays until the next build starts.
		else -> {
			QuickBuildStatusBarUpdate.Show(R.string.quick_build_status_ready, onlyIfOwned = true)
		}
	}
