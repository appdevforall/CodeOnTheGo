package org.appdevforall.cotg.quickbuild.service.session

import android.content.ComponentCallbacks2
import org.appdevforall.cotg.quickbuild.data.DaemonConfig
import org.appdevforall.cotg.quickbuild.data.DaemonReply
import org.appdevforall.cotg.quickbuild.data.ProxyAppInfo
import org.appdevforall.cotg.quickbuild.data.QuickBuildDaemon
import org.appdevforall.cotg.quickbuild.data.QuickBuildPaths
import org.appdevforall.cotg.quickbuild.data.QuickBuildProjectLayout
import org.appdevforall.cotg.quickbuild.data.QuickBuildScratch
import org.slf4j.LoggerFactory

/**
 * Owns the compile daemon's lifecycle: the epoch rule, respawn supersession, low-memory shrink.
 *
 * The epoch counts intentional daemon transitions - every start or shutdown the session manager
 * initiates outside the respawn path. [start] and [shutdown] deliberately do not bump it: the
 * teardown must bump synchronously before it suspends, and [respawn]'s cleanup rule counts
 * exactly one transition, which an auto-bump would break. Call only on the session dispatcher.
 */
internal class QuickBuildDaemonController(
	/** The daemon itself; this class owns when it starts and stops, not what it does. */
	private val daemon: QuickBuildDaemon,
	/** App-private scratch trees; the daemon's output dir lives here. */
	private val scratch: QuickBuildScratch,
	/** Locations of the bundled aapt2, d8, android.jar, and Compose compiler plugin. */
	private val paths: QuickBuildPaths,
	/** Wall clock for the pending-teardown deadline; injected so a test need not sleep. */
	private val now: () -> Long = System::currentTimeMillis,
) {
	/**
	 * Count of intentional daemon transitions, used to detect that a respawn was
	 * superseded while its start was in flight. Only touched on the session dispatcher.
	 *
	 * Exactly one transition since a respawn captured the epoch means the superseding shutdown
	 * itself, so a daemon the stale start brought up is a zombie the respawn must stop; more
	 * than one means a successor flow already started a fresh daemon to leave alone.
	 *
	 * That reading holds only if every restart flow bumps TWICE - once for its shutdown and
	 * once for its start - while a lone shutdown bumps once. Nothing here enforces it: the
	 * session manager's transition paths carry the obligation, and a flow that bumps a
	 * different number of times silently breaks the zombie-versus-successor distinction.
	 *
	 * Volatile because the daemon's death listener reads it from the process reaper thread
	 * to tell a death this session caused from one it did not.
	 */
	@Volatile
	private var daemonEpoch = 0L

	/** Who told the session a daemon had died. See [noteDeath]. */
	enum class DeathReporter {
		/** The daemon's own process-exit watcher; fires exactly once per physical death. */
		WATCHER,

		/** The build in flight, which fails with `daemonDied`; at most one build runs at a time. */
		BUILD,
	}

	/**
	 * Who reported the current daemon's death, or null while no death is outstanding.
	 *
	 * Cleared once a start has returned, whatever it returned, and on a shutdown: after
	 * either, whatever daemon is up next has no death reported yet. Only touched on the
	 * session dispatcher.
	 */
	private var lastDeathReporter: DeathReporter? = null

	/** Set only on the session dispatcher; a build in flight defers the teardown here. */
	private var pendingLowMemoryTeardown = false

	/**
	 * When the pending teardown was asked for, so it can expire.
	 *
	 * Not consuming the request while the daemon is briefly down is what stops a respawn from
	 * swallowing it - but with nothing to expire it, a request made against a daemon that never
	 * comes back is held for the rest of the session and torn down on some unrelated later build.
	 */
	private var pendingLowMemoryTeardownAt = 0L

	/**
	 * Records an intentional daemon lifecycle transition.
	 *
	 * Non-suspending on purpose: the session teardown must bump before its shutdown
	 * suspends, so a concurrent respawn can never observe the pre-teardown epoch after
	 * the teardown began.
	 */
	fun markIntentionalTransition() {
		daemonEpoch++
	}

	/**
	 * The current epoch, captured at effect time and passed back into [respawn].
	 *
	 * Safe to call off the session dispatcher: the read is volatile, and the value is only
	 * ever compared with a later read.
	 *
	 * @return an opaque counter, meaningful only when compared with a later read
	 */
	fun epochSnapshot(): Long = daemonEpoch

	/**
	 * Starts the daemon against [layout] + [proxyApp]'s config. Never bumps the epoch.
	 *
	 * @param layout supplies the project root and compile classpath
	 * @param proxyApp supplies the baseline facts the config needs, currently whether
	 *   Compose is enabled
	 * @return the daemon's reply; callers must treat anything but Ok as "no daemon"
	 */
	suspend fun start(
		layout: QuickBuildProjectLayout,
		proxyApp: ProxyAppInfo,
	): DaemonReply<Unit> {
		val started = daemon.start(configFor(layout, proxyApp))
		lastDeathReporter = null
		return started
	}

	/** Stops the daemon. Never bumps the epoch - see [markIntentionalTransition]. */
	suspend fun shutdown() {
		// Forgotten before the stop, not after: nothing about a daemon being stopped on
		// purpose is a death the next daemon's reporters could be re-reporting.
		lastDeathReporter = null
		daemon.shutdown()
	}

	/**
	 * Records a death report and says whether it is news.
	 *
	 * One physical death has two reporters that cannot see each other - the exit watcher and
	 * the build in flight, which fails with `daemonDied` - and each reports a given death at
	 * most once. So a second report from the OTHER reporter is the same death seen twice,
	 * while a second report from the SAME reporter is a new death: the respawned child dying
	 * during its own start, which must go through. A report that lands while a respawn's
	 * start is still in flight is judged against the death that respawn is for, which is
	 * what makes the build's late report of it a duplicate rather than a new death.
	 *
	 * @param reporter which of the two saw it
	 * @return false when the other reporter already reported this death
	 */
	fun noteDeath(reporter: DeathReporter): Boolean {
		val previous = lastDeathReporter
		if (previous != null && previous != reporter) {
			log.debug("Quick Build: {} re-reported a death {} already reported; ignored", reporter, previous)
			return false
		}
		lastDeathReporter = reporter
		return true
	}

	/** What became of a [respawn]. The manager dispatches on it; this class does not. */
	sealed interface RespawnOutcome {
		/** The daemon is up again; the manager re-seeds via the orchestrator. */
		data object Respawned : RespawnOutcome

		/**
		 * An intentional transition superseded the respawn, before or during its start.
		 * The successor flow owns the daemon lifecycle, and any zombie daemon the stale
		 * start brought up was already stopped.
		 */
		data object Superseded : RespawnOutcome

		/**
		 * The daemon could not be brought back. The session stays degraded rather than
		 * auto-retrying, which would just spin on a hard-broken daemon.
		 *
		 * @property message the daemon's own failure text, or a generic note
		 */
		data class Failed(
			val message: String,
		) : RespawnOutcome
	}

	/**
	 * Restarts a dead daemon unless an intentional transition superseded the attempt.
	 *
	 * @param layout the live session's layout, unchanged by the daemon's death
	 * @param proxyApp the live session's current baseline
	 * @param startEpoch the [epochSnapshot] taken when the respawn effect fired
	 * @return respawned, superseded, or failed; a superseded result has already stopped any
	 *   zombie daemon this attempt brought up
	 */
	suspend fun respawn(
		layout: QuickBuildProjectLayout,
		proxyApp: ProxyAppInfo,
		startEpoch: Long,
	): RespawnOutcome {
		if (startEpoch != daemonEpoch) {
			// An intentional daemon transition already superseded this respawn before it
			// even started; the successor flow owns the daemon lifecycle.
			log.info("Quick-build daemon respawn superseded before start; discarding")
			return RespawnOutcome.Superseded
		}
		// The proxy app build is the one the dead daemon ran on, so its generated R and resource
		// ids still match what is deployed; a WarmCompile or code-only save needs them.
		val started = daemon.start(configFor(layout, proxyApp).copy(sameBaseline = true))
		// Whatever came of it, the death this respawn was for is fully reported; the next
		// report from either side is a new death. Not cleared before the start: a build's
		// late report of the same death during the start has to be dropped.
		lastDeathReporter = null
		if (startEpoch != daemonEpoch) {
			// An intentional shutdown landed while this respawn's start was in flight, so
			// the superseding flow owns the daemon lifecycle now. See daemonEpoch for the
			// exactly-one-transition cleanup rule.
			if (started is DaemonReply.Ok && daemonEpoch == startEpoch + 1) {
				log.info("Quick-build daemon respawn outlived an intentional shutdown; stopping its daemon")
				daemon.shutdown()
			} else {
				log.info("Quick-build daemon respawn outlived a daemon restart; discarding")
			}
			return RespawnOutcome.Superseded
		}
		return when (started) {
			is DaemonReply.Ok -> {
				RespawnOutcome.Respawned
			}

			is DaemonReply.Failed -> {
				RespawnOutcome.Failed(started.message)
			}

			is DaemonReply.BuildFailed -> {
				// The daemon refused the same config it ran on before its death; its first
				// diagnostic is the only reason anyone has.
				RespawnOutcome.Failed(
					started.diagnostics.firstOrNull()?.message ?: "Daemon rejected configuration",
				)
			}
		}
	}

	/**
	 * Tears the daemon down, but only when the system is genuinely short of memory:
	 * [ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL] and the cached-process levels
	 * above it.
	 *
	 * `RUNNING_MODERATE` and `RUNNING_LOW` are transient, and `UI_HIDDEN` only means CoGo
	 * went to the background, which is the middle of the loop - so all three are excluded.
	 *
	 * @param level the raw `ComponentCallbacks2` level the host forwarded
	 * @param buildInFlight true to defer the teardown rather than interrupt a build;
	 *   [shrinkIfPending] then carries it out once the build lands
	 */
	suspend fun onTrimMemory(
		level: Int,
		buildInFlight: Boolean,
	) {
		if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
			log.debug("Quick Build: onTrimMemory({}) below the shrink threshold; no-op", level)
			return
		}
		if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
			// Not memory pressure: the user just switched away, typically to their own
			// proxy app mid-loop. Keep the daemon warm.
			log.debug("Quick Build: onTrimMemory(UI_HIDDEN); keeping the daemon warm")
			return
		}
		pendingLowMemoryTeardown = true
		pendingLowMemoryTeardownAt = now()
		shrinkIfPending(buildInFlight)
	}

	/**
	 * Carries out a deferred low-memory teardown once no build is in flight.
	 *
	 * A build in flight leaves the pending flag set for the manager's state collector to
	 * retry. Idempotent: with no pending request this is a silent no-op, and any request is
	 * dropped once [PENDING_TEARDOWN_DEADLINE_MILLIS] has passed, whether or not the daemon
	 * came back in the meantime.
	 *
	 * @param buildInFlight true to leave the request pending for a later call
	 */
	suspend fun shrinkIfPending(buildInFlight: Boolean) {
		if (buildInFlight) return
		if (!pendingLowMemoryTeardown) return
		// Ahead of the isRunning branch, because the common shape is a trim raised BY a
		// build: it defers, then lands here minutes later with the daemon healthy. Checked
		// inside that branch the deadline never runs for it, and the request tears down a
		// daemon the user is using over memory pressure that is long gone.
		if (now() - pendingLowMemoryTeardownAt >= PENDING_TEARDOWN_DEADLINE_MILLIS) {
			log.debug("Quick Build: dropping a low-memory teardown that outlived its deadline")
			pendingLowMemoryTeardown = false
			return
		}
		// Consumed only past the isRunning guard: clearing first would discard the request
		// while the daemon is briefly down, not the silent no-op the KDoc promises.
		if (!daemon.isRunning) return
		pendingLowMemoryTeardown = false
		log.info("Quick Build: tearing down the compile daemon for low memory; the next build re-warms it")
		markIntentionalTransition()
		shutdown()
	}

	/**
	 * Builds the daemon config for one project layout and proxy app baseline.
	 *
	 * @param layout supplies the project root and the compile classpath
	 * @param proxyApp supplies whether the Compose compiler plugin must be loaded, and the API
	 *   level the seed payload was dexed at
	 * @return the config; its output dir is deliberately app-private scratch, never a path
	 *   under the FUSE-backed project root
	 */
	private fun configFor(
		layout: QuickBuildProjectLayout,
		proxyApp: ProxyAppInfo,
	): DaemonConfig =
		DaemonConfig(
			projectRoot = layout.projectRoot,
			classpath = layout.compileClasspath(),
			// App-private scratch: the daemon's output tree writes many small files and
			// is the biggest cost on FUSE. The daemon's scratchFsType reply reports
			// whichever filesystem this dir lands on.
			outDir = scratch.outDirFor(layout.projectRoot),
			aapt2 = paths.aapt2,
			d8Jar = paths.d8Jar,
			androidJar = paths.androidJar,
			compilerPlugins =
				if (proxyApp.composeEnabled) listOf(paths.composeCompilerPlugin) else emptyList(),
			// Not the protocol default: the daemon's increments patch a baseline the proxy app
			// build already dexed, so they have to be dexed at that build's API level.
			minApi = proxyApp.minApi,
		)

	private companion object {
		/**
		 * How long a deferred low-memory teardown survives a daemon that is not running.
		 *
		 * Long enough to outlast a respawn, short enough that the request cannot resurface on
		 * a build minutes later, when the pressure that asked for it is gone.
		 */
		const val PENDING_TEARDOWN_DEADLINE_MILLIS = 60_000L

		private val log = LoggerFactory.getLogger("QB-DaemonController")
	}
}
