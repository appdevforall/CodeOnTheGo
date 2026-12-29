package org.appdevforall.codeonthego.api

import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * Provides a weak reference to the current EditorHandlerActivity
 * to allow decoupled services to trigger UI actions.
 */
object ActionContextProvider {
	// IDEApiFacade.runApp() (a suspend fun with no explicit Dispatchers.Main) reads getActivity() with
	// no guarantee its caller is already on the main thread that writes this -- @Volatile establishes
	// the same happens-before guarantee this PR's sibling PendingDeepLinkOpen.value already relies on
	// for the identical cross-thread read/write pattern.
	@Volatile
	private var activityRef: WeakReference<EditorHandlerActivity>? = null

	/**
	 * Every [EditorHandlerActivity] between the start of its `onCreate` and its `onDestroy`, whatever
	 * [activityRef] holds. [getLiveActivity] can miss a live instance (see there); this cannot, so a
	 * caller about to clear the task down to MainActivity can check that no editor would be destroyed.
	 */
	private val editorInstances: MutableSet<EditorHandlerActivity> =
		Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

	fun editorCreated(activity: EditorHandlerActivity) {
		editorInstances.add(activity)
	}

	fun editorDestroyed(activity: EditorHandlerActivity) {
		editorInstances.remove(activity)
	}

	/**
	 * Whether an editor instance exists that is not finishing, live or not; see [editorInstances].
	 * A finishing editor is left out: it has nothing left to protect, and a request sent to it could
	 * be lost, since Android may start a new instance in its place.
	 */
	fun hasEditorInstance(): Boolean = synchronized(editorInstances) { editorInstances.any { !it.isFinishing } }

	fun setActivity(activity: EditorHandlerActivity) {
		this.activityRef = WeakReference(activity)
	}

	fun clearActivity() {
		this.activityRef?.clear()
		this.activityRef = null
	}

	fun clearActivity(activity: EditorHandlerActivity) {
		if (this.activityRef?.get() === activity) {
			clearActivity()
		}
	}

	/**
	 * The current registered [EditorHandlerActivity], or `null` if there is none. Deliberately NOT
	 * filtered on `isFinishing`/`isDestroyed` (unlike [getLiveActivity]): pre-existing consumers
	 * depend on getting the instance even during a finishing window -- e.g. a floating
	 * `EditorPanelDockableContent`, documented to outlive the activity, and `IDEApiFacade.runApp`,
	 * which should still launch the built app rather than report "no active IDE window".
	 */
	fun getActivity(): EditorHandlerActivity? = activityRef?.get()

	/**
	 * Like [getActivity], but `null` also for an instance that is already tearing down -- one that
	 * called `finish()` but hasn't run `onDestroy()` (and cleared itself via [clearActivity]) yet.
	 * Android delivers `singleTask` intents to a finishing instance's [android.app.Activity.onNewIntent]
	 * inconsistently (a genuinely new instance can be created instead), so callers that route based
	 * on "is there a live editor to hand this off to" -- the deep-link routing in
	 * [org.appdevforall.codeonthego.activities.DeepLinkActivity] -- need this distinction, not just non-null.
	 *
	 * [setActivity] is called from both `onCreate` and `onResume`: `onCreate` closes the blind window
	 * between `onCreate` and `onResume` where a caller like
	 * [org.appdevforall.codeonthego.activities.DeepLinkActivity] would otherwise see `null` for a live
	 * instance and start a second, redundant open flow via `MainActivity`; `onResume` lets an instance
	 * reclaim this registration whenever it becomes foreground-active again, in case a different,
	 * stale-duplicate instance briefly registered over it and was destroyed without anything else
	 * restoring it. The `isFinishing`/`isDestroyed` filter here still excludes an instance that
	 * registered but is already tearing down.
	 */
	fun getLiveActivity(): EditorHandlerActivity? = activityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
}
