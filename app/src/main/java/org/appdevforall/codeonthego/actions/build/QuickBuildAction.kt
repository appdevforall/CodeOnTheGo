package org.appdevforall.codeonthego.actions.build

import android.content.Context
import android.graphics.ColorFilter
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import androidx.annotation.AttrRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.EditorActivityAction
import org.appdevforall.codeonthego.actions.getContext
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.analytics.IAnalyticsManager
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.projects.isPluginProject
import org.appdevforall.codeonthego.quickbuild.GradleQuickBuildProvisioner
import org.appdevforall.codeonthego.quickbuild.QuickBuildGraphWarmUp
import org.appdevforall.codeonthego.quickbuild.QuickBuildProjectSupport
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashInfoLong
import org.appdevforall.codeonthego.utils.resolveAttr
import org.appdevforall.cotg.quickbuild.domain.session.QuickBuildTone
import org.appdevforall.cotg.quickbuild.domain.session.toTone
import org.appdevforall.cotg.quickbuild.service.session.QuickBuildSessionManager
import org.koin.core.context.GlobalContext
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Quick Build toolbar action (ADFA-4128, plan 2.6): the first tap starts the session, later taps
 * force a build of whatever is pending. All lifecycle logic lives in [QuickBuildSessionManager].
 *
 * Two buttons in one - a running build turns it into the stop button and a tap cancels (behaviours 1
 * and 5) - with icon, label, content description and tap behaviour all derived from one
 * [QuickBuildTone]. Shape tracks the tone as well as color, so status stays readable without color.
 *
 * Long-press opens a split-button dropdown, wired in `EditorHandlerActivity.prepareOptionsMenu`
 * since only that call site owns the toolbar's long-press behavior. Registered only when experiments
 * are enabled, so no runtime gate is needed here.
 */
class QuickBuildAction(
	context: Context,
	override val order: Int,
) : EditorActivityAction() {
	override val id: String = ID

	init {
		label = context.getString(R.string.quick_build_action_label)
		icon = ContextCompat.getDrawable(context, R.drawable.ic_quick_build)
	}

	override suspend fun execAction(data: ActionData): Any {
		val sessionManager = currentSessionManager() ?: return false

		// Behaviour 5: while the button shows the stop icon, a tap stops. Keyed off exactly the
		// tone that drew that icon, so the two cannot drift apart.
		if (currentTone() == QuickBuildTone.BUILDING) {
			onStopTapped?.invoke()
			sessionManager.onCancelRequested()
			return true
		}

		// No activity, no tap: the rest of this needs one to flush the editor buffers and to
		// ask about a clobber, and a tap that skipped both would build stale content into a slot
		// the user never agreed to give up. No caller reaches this today - getActivity() is
		// non-null on every toolbar path - so refusing is cheaper than defending the branch.
		val activity = data.getActivity() ?: return false
		if (DebugLauncher.isLaunching) {
			// It would replace the app that is starting.
			activity.flashError(R.string.debug_err_launch_running)
			return true
		}
		if (launchTap(activity, sessionManager) == null) {
			// A plugin's tap is still saving, and it builds the same thing; say so, or the press
			// reads as a broken button.
			activity.flashInfoLong(activity.getString(R.string.quick_build_tap_in_flight))
		}
		return true
	}

	override fun prepare(data: ActionData) {
		super.prepare(data)
		val context = data.getContext() ?: return
		val tone = currentTone()
		icon = ContextCompat.getDrawable(context, iconResFor(tone))
		// A Quick Build cannot start while the user's own Gradle build holds the one slot, so
		// the button is disabled before the tap rather than after it - staging used to run first
		// and the refusal read as a failure. The label says only that a build is running: the
		// long-press dropdown row is one line and "Standard build in progress" was cut off at 2x
		// font scale. The full reason stays on the content description and the blocked-tap flash.
		val blocked = blockedByStandardBuild(tone, standardBuildInProgress())
		enabled = !blocked && unsupportedProjectReason(context) == null
		// The label moves with the icon: it is what the long-press dropdown and the
		// overflow menu read, so leaving it on "Quick Build" while the icon says stop would
		// offer the user two different actions for one button.
		label =
			context.getString(
				if (blocked) R.string.status_building else labelResFor(tone),
			)
	}

	override fun createColorFilter(data: ActionData): ColorFilter? {
		val context = data.getContext() ?: return super.createColorFilter(data)
		return PorterDuffColorFilter(
			context.resolveAttr(colorAttrFor(currentTone())),
			PorterDuff.Mode.SRC_ATOP,
		)
	}

	override fun retrieveTooltipTag(isReadOnlyContext: Boolean): String = TooltipTag.EDITOR_TOOLBAR_QUICK_BUILD

	companion object {
		private val log = LoggerFactory.getLogger("QB-Action")

		const val ID = "ide.editor.build.quickBuild"

		/** Low-cardinality feature name for [IAnalyticsManager.trackFeatureUsed]. */
		const val FEATURE_NAME = "quick_build"

		/** How a tap that got past the stop check ended, for a caller that started it (ADFA-6493). */
		internal enum class TapOutcome {
			/** The tap was handed to the session; an event sent to it from here on is reduced after the tap. */
			STARTED,

			/** Saving the open files failed, so nothing was built. */
			SAVE_FAILED,

			/** The activity went away during the save. */
			ACTIVITY_GONE,

			/** The user declined to replace the app installed under the project's application ID. */
			DECLINED,
		}

		/** Told of a stop tapped here, for a plugin-started run to report as cancelled (ADFA-6493). */
		@Volatile
		internal var onStopTapped: (() -> Unit)? = null

		/**
		 * Set while a tap is saving or asking about the installed app. The toolbar and a plugin
		 * tap from different threads, and two taps at once would each save, each ask, and each
		 * build.
		 */
		private val tapInFlight = AtomicBoolean(false)

		/**
		 * Runs a Quick Build tap: save the open files, confirm replacing an installed app unless the
		 * SQLite debugger will refuse the build, then hand the tap to [sessionManager]. The toolbar
		 * button, the status line's "tap for details" and the plugin API all start Quick Build here,
		 * so they cannot drift apart.
		 *
		 * @param refusedForSqliteDebugger read off the main thread after the save: true when the
		 *   provisioner will refuse the build because the project turns the SQLite debugger on.
		 * @param beforeSession asked on the main thread just before the tap reaches the session;
		 *   false drops it, for a caller that cancelled while the tap was saving or asking.
		 * @param onOutcome told once how the tap ended, unless the activity is destroyed or
		 *   [beforeSession] drops the tap; the returned job then completes without it.
		 * @return the tap's job, or null when another tap is still in flight and this one is dropped.
		 */
		internal fun launchTap(
			activity: EditorHandlerActivity,
			sessionManager: QuickBuildSessionManager,
			refusedForSqliteDebugger: () -> Boolean = { GradleQuickBuildProvisioner.refusesForSqliteDebugger() },
			beforeSession: () -> Boolean = { true },
			onOutcome: (TapOutcome) -> Unit = {},
		): Job? {
			if (!tapInFlight.compareAndSet(false, true)) {
				log.info("Quick Build: a tap is already in flight; dropping this one")
				return null
			}
			return startTap(activity, sessionManager, refusedForSqliteDebugger, beforeSession, onOutcome)
				.also { it.invokeOnCompletion { tapInFlight.set(false) } }
		}

		private fun startTap(
			activity: EditorHandlerActivity,
			sessionManager: QuickBuildSessionManager,
			refusedForSqliteDebugger: () -> Boolean,
			beforeSession: () -> Boolean,
			onOutcome: (TapOutcome) -> Unit,
		): Job =
			// The tap runs on the ACTIVITY's scope, not the action's: execAction runs on the
			// actions registry's process-lifetime dispatcher, so an awaited save that outlived
			// the activity would then post a dialog onto a dead window
			// (WindowManager$BadTokenException) or provision against whatever project opened next.
			activity.lifecycleScope.launch(Dispatchers.Main.immediate) {
				// Flush unsaved editor buffers BEFORE triggering the build. The Quick Build
				// watcher is filesystem-based, so an unflushed buffer means the build silently
				// uses stale on-disk content while the editor shows the user's edit. Awaited,
				// not fire-and-forget: the tap must build what the user sees.
				val wroteSomething: Boolean
				try {
					wroteSomething =
						sampleDirtyThenSaveAll(
							areFilesModified = activity::areFilesModified,
							saveAll = { activity.saveAllResult() },
						)
				} catch (e: CancellationException) {
					// The activity is going away; the tap goes with it. Rethrown rather than
					// swallowed so the coroutine really unwinds instead of building on.
					throw e
				} catch (e: Throwable) {
					// Do NOT fall through to a build: building stale content is the exact bug
					// saving first exists to prevent. Tell the user why nothing happened - a
					// silent `return false` reads as "the button is broken".
					log.error("Quick Build: could not save open files; not building stale state", e)
					activity.flashError(R.string.save_failed)
					onOutcome(TapOutcome.SAVE_FAILED)
					return@launch
				}
				// Read after the save, which can write a gradle.properties the user just edited, and
				// before the activity check, since it leaves the main thread.
				val refused =
					withContext(Dispatchers.IO) {
						try {
							refusedForSqliteDebugger()
						} catch (e: CancellationException) {
							throw e
						} catch (e: Exception) {
							// Unknown, so ask about the installed app as a tap always did; the provisioner
							// still makes its own check.
							log.warn("Quick Build: could not read the SQLite debugger opt-in; asking about the installed app", e)
							false
						}
					}
				if (activity.isDestroyed || activity.isFinishing) {
					log.info("Quick Build: the activity went away during the save; dropping the tap")
					onOutcome(TapOutcome.ACTIVITY_GONE)
					return@launch
				}
				// Confirm-on-switch gate (ADFA-4128): Quick Build installs the proxy app under the
				// project's real applicationId. If the Standard Run build currently occupies that
				// id, a tap replaces it, so the activity confirms the clobber first and the build
				// proceeds only on accept.
				if (!replaceConfirmedUnlessRefused(refused) { activity.awaitQuickBuildClobberConfirmed() }) {
					onOutcome(TapOutcome.DECLINED)
					return@launch
				}
				if (!beforeSession()) {
					log.info("Quick Build: the tap was cancelled before it started")
					return@launch
				}
				// Counted here and nowhere earlier, so the event means a Quick Build ran: a stop
				// tap, a failed save-all and a declined clobber all end without one. Best-effort:
				// analytics must never block or fail the build action (REVIEW.md section 11).
				runCatching { GlobalContext.get().get<IAnalyticsManager>().trackFeatureUsed(FEATURE_NAME) }
					.onFailure { log.warn("Quick Build analytics unavailable", it) }
				sessionManager.onQuickBuildTapped(wroteSomething)
				onOutcome(TapOutcome.STARTED)
			}

		/**
		 * Whether a tap may go on to the session, as far as replacing the installed app goes. Not
		 * asked when the SQLite debugger will refuse the build: the provisioner refuses before
		 * anything is staged or installed, so the question would be about a replacement that cannot
		 * happen, and its Cancel would hide the refusal that explains why Quick Build is off. The
		 * session then shows that refusal, as the banner and as the status line's "tap for details".
		 *
		 * Skipping the question relies on the provisioner reading the same model and files moments
		 * later. A change in between (a sync, or an edit to gradle.properties) could install over
		 * the app without asking.
		 *
		 * @param refused whether the SQLite debugger will refuse the build.
		 * @param confirm asks the user, on the main thread; true to replace the installed app.
		 */
		internal suspend fun replaceConfirmedUnlessRefused(
			refused: Boolean,
			confirm: suspend () -> Boolean,
		): Boolean = refused || confirm()

		/**
		 * The one bit the tap carries across the save/watch boundary: whether the save-all
		 * will write anything. SaveResult does not say, but saveAllResult only writes
		 * modified buffers, so a dirty buffer now means at least one file gets written.
		 *
		 * The ORDER is the contract: [areFilesModified] is sampled BEFORE the awaited
		 * [saveAll] flushes the buffers - afterwards nothing is modified any more, so a
		 * swapped order reads false on every dirty tap and the session switches into a
		 * STALE proxy app before the tap's build starts. A stale-true reading the other
		 * way is harmless - the session's armed switch falls back after a short deadline
		 * when no watcher batch follows.
		 *
		 * @return whether the save-all wrote at least one file, sampled pre-flush.
		 */
		internal suspend fun sampleDirtyThenSaveAll(
			areFilesModified: () -> Boolean,
			saveAll: suspend () -> Unit,
		): Boolean {
			val wroteSomething = areFilesModified()
			saveAll()
			return wroteSomething
		}

		/**
		 * Whether the bolt is greyed out because the user's own Gradle build owns the one slot.
		 *
		 * @param tone what the button is presenting. [QuickBuildTone.BUILDING] means the button
		 *   IS the stop button for a Quick Build already running, and a stop affordance that
		 *   cannot be tapped would strand the user in a build they asked to cancel.
		 * @param standardBuildInProgress whether a build the USER started is running. Quick
		 *   Build's own proxy app build also holds the slot, but greying the button for it would
		 *   name a standard build that is not running - that tap keeps its "another build is
		 *   running" flash instead.
		 */
		internal fun blockedByStandardBuild(
			tone: QuickBuildTone,
			standardBuildInProgress: Boolean,
		): Boolean = standardBuildInProgress && tone != QuickBuildTone.BUILDING

		/**
		 * The live reading of [blockedByStandardBuild], so the toolbar's spoken label and the
		 * button's own state cannot disagree about why it is greyed.
		 */
		fun isBlockedByStandardBuild(): Boolean = blockedByStandardBuild(currentTone(), standardBuildInProgress())

		/**
		 * Why the bolt is greyed out for the open project, or null when Quick Build can run it:
		 * a plugin project builds no runnable app, and a release variant is not debuggable.
		 *
		 * @param tone what the button is presenting; the stop button of a running Quick Build
		 *   stays tappable whatever is selected now.
		 * @param isPluginProject whether the open project builds a plugin package.
		 * @param variantName the Build Variants selection, or null while the project model has none.
		 */
		@StringRes
		internal fun unsupportedProjectMessage(
			tone: QuickBuildTone,
			isPluginProject: Boolean,
			variantName: String?,
		): Int? =
			if (tone == QuickBuildTone.BUILDING) {
				null
			} else {
				QuickBuildProjectSupport.unsupportedProjectTypeMessage(isPluginProject)
					?: variantName?.let(QuickBuildProjectSupport::nonDebuggableVariantMessage)
			}

		/**
		 * The live reading of [unsupportedProjectMessage] as text, so the toolbar's spoken label
		 * gives the same reason the button is greyed for.
		 */
		fun unsupportedProjectReason(context: Context): String? {
			val variantName = GradleQuickBuildProvisioner.selectedVariantName()
			val message =
				unsupportedProjectMessage(
					currentTone(),
					IProjectManager.getInstance().isPluginProject(),
					variantName,
				) ?: return null
			return context.getString(message, variantName)
		}

		/**
		 * Why the bolt is greyed out right now, for the toolbar to show when it is tapped anyway;
		 * null when the bolt is enabled.
		 */
		fun disabledReason(context: Context): String? =
			if (isBlockedByStandardBuild()) {
				context.getString(R.string.quick_build_standard_build_in_progress)
			} else {
				unsupportedProjectReason(context)
			}

		/**
		 * Whether a build the USER started is running - [BuildService.isUserVisibleBuildInProgress],
		 * not the raw flag, which an internal Quick Build build also sets.
		 */
		private fun standardBuildInProgress(): Boolean =
			Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)?.isUserVisibleBuildInProgress == true

		/**
		 * The built manager or null, never a resolve: prepare() and the toolbar's tone lookup run
		 * on the main thread, about 150 ms after onStart, and must not be the call that builds
		 * the graph if the editor's off-main warm-up has not finished yet. Null reads as READY,
		 * and the status collector refreshes the menu as soon as the warm-up lands.
		 */
		private fun currentSessionManager(): QuickBuildSessionManager? = QuickBuildGraphWarmUp.INSTANCE.sessionManagerOrNull

		/**
		 * The one fact this button presents, read pull-style. Public so the toolbar's
		 * content-description lookup can key off the same value the icon does - a stop icon
		 * announced as "Quick Build" is a bug a screen-reader user cannot see around.
		 */
		fun currentTone(): QuickBuildTone = currentSessionManager()?.status?.value?.toTone() ?: QuickBuildTone.READY

		@DrawableRes
		fun iconResFor(tone: QuickBuildTone): Int =
			when (tone) {
				QuickBuildTone.READY -> R.drawable.ic_quick_build

				// Behaviour 1: the Run button's own stop icon, so both buttons say "a build is running" the same way.
				QuickBuildTone.BUILDING -> R.drawable.ic_stop_daemons

				// The hollow bolt: still plainly the Quick Build button, but not the filled
				// "ready and fast" one. A full build during ordinary editing is normal work,
				// so it must not borrow the error glyph.
				QuickBuildTone.SLOW -> R.drawable.ic_quick_build_outline

				// The standard build's sync glyph - a daemon respawn is the same idea the
				// user already knows from project sync, and it is work, not a fault.
				QuickBuildTone.RECONNECTING -> R.drawable.ic_sync

				QuickBuildTone.ERROR -> R.drawable.ic_quick_build_error
			}

		/**
		 * The toolbar label for a tone, also used by the long-press dropdown and the overflow menu.
		 *
		 * @param tone the tone the button is presenting.
		 * @return the string resource to show.
		 */
		@StringRes
		fun labelResFor(tone: QuickBuildTone): Int =
			when (tone) {
				// Same wording the standard build's stop affordance uses, so the two buttons
				// do not name the same operation differently.
				QuickBuildTone.BUILDING -> R.string.title_cancel_build

				QuickBuildTone.READY,
				QuickBuildTone.SLOW,
				QuickBuildTone.RECONNECTING,
				QuickBuildTone.ERROR,
				-> R.string.quick_build_action_label
			}

		/**
		 * The tint for a tone.
		 *
		 * @param tone the tone the button is presenting.
		 * @return the theme color attribute to tint the icon with.
		 */
		@AttrRes
		fun colorAttrFor(tone: QuickBuildTone): Int =
			when (tone) {
				QuickBuildTone.READY -> R.attr.colorSuccess

				// Neutral, matching the framework default (ActionItem.createColorFilter) -
				// the stop SHAPE carries "in progress", so this tone must not rely on color.
				QuickBuildTone.BUILDING -> R.attr.colorOnSurface

				// Neutral like the standard build's icons, which never tint at all. Green
				// would claim "all good" and red would claim a fault; both are wrong for
				// "this one will take a while" and "reconnecting".
				QuickBuildTone.SLOW,
				QuickBuildTone.RECONNECTING,
				-> R.attr.colorOnSurface

				QuickBuildTone.ERROR -> R.attr.colorError
			}
	}
}
