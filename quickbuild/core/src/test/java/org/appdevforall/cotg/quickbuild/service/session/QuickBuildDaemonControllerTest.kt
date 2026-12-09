package org.appdevforall.cotg.quickbuild.service.session

import android.content.ComponentCallbacks2
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.appdevforall.cotg.quickbuild.data.DaemonReply
import org.appdevforall.cotg.quickbuild.data.ProxyAppInfo
import org.appdevforall.cotg.quickbuild.data.QuickBuildProjectLayout
import org.appdevforall.cotg.quickbuild.data.QuickBuildScratch
import org.appdevforall.cotg.quickbuild.domain.reload.BuildDiagnostic
import org.appdevforall.cotg.quickbuild.protocol.ConfigureRequest
import org.appdevforall.cotg.quickbuild.service.FakeDaemon
import org.appdevforall.cotg.quickbuild.service.FakePaths
import org.appdevforall.cotg.quickbuild.service.session.QuickBuildDaemonController.DeathReporter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Seam tests for the daemon-epoch protocol, directly against
 * [QuickBuildDaemonController] (the manager's 100 tests drive the same paths
 * end-to-end; these pin the controller's own contract).
 */
class QuickBuildDaemonControllerTest {
	@TempDir lateinit var projectRoot: File

	private val daemon = FakeDaemon()

	private fun controller(now: () -> Long = System::currentTimeMillis) =
		QuickBuildDaemonController(
			daemon = daemon,
			scratch = QuickBuildScratch(FakePaths(projectRoot).projectScratchRoot),
			paths = FakePaths(projectRoot),
			now = now,
		)

	private fun proxyApp(minApi: Int = ConfigureRequest.DEFAULT_MIN_API) =
		ProxyAppInfo(
			proxyAppPackage = "com.example.quickbuild",
			entryActivity = "com.example.MainActivity",
			apk = File(projectRoot, "proxy-app.apk"),
			classpath = emptyList(),
			proxyClassesDir = null,
			transformedManifest = null,
			minApi = minApi,
		)

	private fun layout() = QuickBuildProjectLayout(projectRoot)

	@Test
	fun `respawn superseded before start never starts a daemon`() =
		runTest {
			val controller = controller()
			val epoch = controller.epochSnapshot()
			controller.markIntentionalTransition()
			val outcome = controller.respawn(layout(), proxyApp(), epoch)
			assertThat(outcome).isEqualTo(QuickBuildDaemonController.RespawnOutcome.Superseded)
			assertThat(daemon.startConfigs).isEmpty()
		}

	@Test
	fun `respawn superseded by exactly one transition mid-start stops its own zombie daemon`() =
		runTest {
			val controller = controller()
			val epoch = controller.epochSnapshot()
			val gate = CompletableDeferred<Unit>()
			daemon.startGate = gate
			var outcome: QuickBuildDaemonController.RespawnOutcome? = null
			val job = launch { outcome = controller.respawn(layout(), proxyApp(), epoch) }
			runCurrent() // parked inside daemon.start
			assertThat(daemon.startConfigs).hasSize(1)

			// EXACTLY one intentional transition: the superseding shutdown itself. The
			// daemon the stale start brought up is a zombie only the respawn knows about.
			controller.markIntentionalTransition()
			gate.complete(Unit)
			advanceUntilIdle()
			job.join()

			assertThat(outcome).isEqualTo(QuickBuildDaemonController.RespawnOutcome.Superseded)
			assertThat(daemon.shutdownCount).isEqualTo(1)
		}

	@Test
	fun `respawn superseded by two transitions discards without stopping the successor's daemon`() =
		runTest {
			val controller = controller()
			val epoch = controller.epochSnapshot()
			val gate = CompletableDeferred<Unit>()
			daemon.startGate = gate
			var outcome: QuickBuildDaemonController.RespawnOutcome? = null
			val job = launch { outcome = controller.respawn(layout(), proxyApp(), epoch) }
			runCurrent()

			// Two transitions = a successor flow already started a fresh daemon; the
			// stale respawn must not touch it.
			controller.markIntentionalTransition()
			controller.markIntentionalTransition()
			gate.complete(Unit)
			advanceUntilIdle()
			job.join()

			assertThat(outcome).isEqualTo(QuickBuildDaemonController.RespawnOutcome.Superseded)
			assertThat(daemon.shutdownCount).isEqualTo(0)
		}

	@Test
	fun `a respawn superseded mid-start whose start also failed has no zombie to stop`() =
		runTest {
			val controller = controller()
			val epoch = controller.epochSnapshot()
			val gate = CompletableDeferred<Unit>()
			daemon.startGate = gate
			daemon.startReply = DaemonReply.Failed("spawn refused")
			var outcome: QuickBuildDaemonController.RespawnOutcome? = null
			val job = launch { outcome = controller.respawn(layout(), proxyApp(), epoch) }
			runCurrent() // parked inside daemon.start

			// Exactly one transition, as in the zombie case above - but this start brought no
			// daemon up, so a shutdown here would stop whatever the superseding flow owns.
			controller.markIntentionalTransition()
			gate.complete(Unit)
			advanceUntilIdle()
			job.join()

			// Superseded, not Failed: the successor flow owns the daemon lifecycle, so this
			// respawn's own failure is not the session's news.
			assertThat(outcome).isEqualTo(QuickBuildDaemonController.RespawnOutcome.Superseded)
			assertThat(daemon.shutdownCount).isEqualTo(0)
		}

	@Test
	fun `respawn reports the daemon's failure message`() =
		runTest {
			val controller = controller()
			daemon.startReply = DaemonReply.Failed("spawn refused")
			val outcome = controller.respawn(layout(), proxyApp(), controller.epochSnapshot())
			assertThat(outcome)
				.isEqualTo(QuickBuildDaemonController.RespawnOutcome.Failed("spawn refused"))
		}

	@Test
	fun `respawn names the daemon's first diagnostic when it rejects its configuration`() =
		runTest {
			val controller = controller()
			// A rejected configure is the daemon's BuildFailed; the manager renders the
			// outcome's text as the reason the session went degraded, so the why travels.
			daemon.startReply =
				DaemonReply.BuildFailed(
					listOf(BuildDiagnostic(BuildDiagnostic.Severity.ERROR, "unsupported minApi 19")),
				)
			val outcome = controller.respawn(layout(), proxyApp(), controller.epochSnapshot())
			assertThat(outcome)
				.isEqualTo(QuickBuildDaemonController.RespawnOutcome.Failed("unsupported minApi 19"))
		}

	@Test
	fun `respawn names a generic rejection when the daemon gave no diagnostic`() =
		runTest {
			val controller = controller()
			daemon.startReply = DaemonReply.BuildFailed(emptyList())
			val outcome = controller.respawn(layout(), proxyApp(), controller.epochSnapshot())
			assertThat(outcome)
				.isEqualTo(QuickBuildDaemonController.RespawnOutcome.Failed("Daemon rejected configuration"))
		}

	@Test
	fun `a death re-reported by the other reporter is not news`() =
		runTest {
			val controller = controller()
			assertThat(controller.noteDeath(DeathReporter.WATCHER)).isTrue()
			assertThat(controller.noteDeath(DeathReporter.BUILD)).isFalse()
		}

	@Test
	fun `a second report from the same reporter is a new death`() =
		runTest {
			val controller = controller()
			assertThat(controller.noteDeath(DeathReporter.WATCHER)).isTrue()
			// Each reporter reports a given death once, so this is the respawned child dying.
			assertThat(controller.noteDeath(DeathReporter.WATCHER)).isTrue()
		}

	@Test
	fun `any start outcome makes the next report from either side a new death`() =
		runTest {
			val controller = controller()
			controller.noteDeath(DeathReporter.WATCHER)
			daemon.startReply = DaemonReply.Failed("daemon JVM would not start")
			controller.start(layout(), proxyApp())
			// The save that recovers from a failed start builds against the dead daemon, and
			// that death arrives from the build side alone; dropped, the session parks.
			assertThat(controller.noteDeath(DeathReporter.BUILD)).isTrue()
		}

	@Test
	fun `a report landing while the respawn is still starting is the same death`() =
		runTest {
			val controller = controller()
			controller.noteDeath(DeathReporter.WATCHER)
			val gate = CompletableDeferred<Unit>()
			daemon.startGate = gate
			launch { controller.respawn(layout(), proxyApp(), controller.epochSnapshot()) }
			runCurrent()

			// The build in flight fails with daemonDied mid-respawn: the death being respawned for.
			assertThat(controller.noteDeath(DeathReporter.BUILD)).isFalse()

			gate.complete(Unit)
			advanceUntilIdle()
			assertThat(controller.noteDeath(DeathReporter.BUILD)).isTrue()
		}

	@Test
	fun `a shutdown forgets the death before it`() =
		runTest {
			val controller = controller()
			controller.noteDeath(DeathReporter.WATCHER)
			controller.shutdown()
			assertThat(controller.noteDeath(DeathReporter.BUILD)).isTrue()
		}

	@Test
	fun `onTrimMemory at UI_HIDDEN keeps the daemon warm`() =
		runTest {
			val controller = controller()
			daemon.isRunning = true
			controller.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, buildInFlight = false)
			assertThat(daemon.shutdownCount).isEqualTo(0)
			assertThat(controller.epochSnapshot()).isEqualTo(0L)
		}

	@Test
	fun `onTrimMemory at RUNNING_LOW is a no-op`() =
		runTest {
			val controller = controller()
			daemon.isRunning = true
			controller.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, buildInFlight = false)
			// Not even deferred: a later idle retry must find nothing pending.
			controller.shrinkIfPending(buildInFlight = false)
			assertThat(daemon.shutdownCount).isEqualTo(0)
			assertThat(controller.epochSnapshot()).isEqualTo(0L)
		}

	@Test
	fun `onTrimMemory at RUNNING_CRITICAL with no build in flight shuts down and bumps the epoch once`() =
		runTest {
			val controller = controller()
			daemon.isRunning = true
			controller.onTrimMemory(
				ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
				buildInFlight = false,
			)
			assertThat(daemon.shutdownCount).isEqualTo(1)
			assertThat(controller.epochSnapshot()).isEqualTo(1L)
		}

	@Test
	fun `a shrink deferred while building applies on the next non-building state`() =
		runTest {
			val controller = controller()
			daemon.isRunning = true
			controller.onTrimMemory(
				ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
				buildInFlight = true,
			)
			assertThat(daemon.shutdownCount).isEqualTo(0)

			// The manager's state collector retries when the build's transition lands.
			controller.shrinkIfPending(buildInFlight = false)
			assertThat(daemon.shutdownCount).isEqualTo(1)
			assertThat(controller.epochSnapshot()).isEqualTo(1L)

			// Consumed: a second retry must not shut down (or bump) again.
			controller.shrinkIfPending(buildInFlight = false)
			assertThat(daemon.shutdownCount).isEqualTo(1)
			assertThat(controller.epochSnapshot()).isEqualTo(1L)
		}

	/**
	 * The common shape: a Gradle build peaks memory, so the trim it raises defers, and the
	 * retry only lands when that build finishes minutes later - with the daemon healthy, which
	 * is the branch the deadline used not to be consulted in.
	 */
	@Test
	fun `a shrink deferred behind a build is dropped once the deadline has passed`() =
		runTest {
			var clock = 0L
			val controller = controller(now = { clock })
			daemon.isRunning = true
			controller.onTrimMemory(
				ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
				buildInFlight = true,
			)

			// Ten minutes: a multi-minute Gradle build is what the trim was raised by, and
			// the deadline is private to the controller.
			clock = 600_000L
			controller.shrinkIfPending(buildInFlight = false)
			assertThat(daemon.shutdownCount).isEqualTo(0)
			assertThat(controller.epochSnapshot()).isEqualTo(0L)

			// Dropped, not merely skipped: a later retry must not resurrect it either.
			controller.shrinkIfPending(buildInFlight = false)
			assertThat(daemon.shutdownCount).isEqualTo(0)
		}

	@Test
	fun `a shrink retried while the daemon is briefly down keeps the request pending`() =
		runTest {
			val controller = controller()
			daemon.isRunning = true
			controller.onTrimMemory(
				ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
				buildInFlight = true,
			)

			// The retry lands while the daemon happens to be down (say, mid-restart). The
			// KDoc promises a silent no-op here - the request must survive, not be
			// consumed on the way to the guard.
			daemon.isRunning = false
			controller.shrinkIfPending(buildInFlight = false)
			assertThat(daemon.shutdownCount).isEqualTo(0)

			daemon.isRunning = true
			controller.shrinkIfPending(buildInFlight = false)
			assertThat(daemon.shutdownCount).isEqualTo(1)
		}

	@Test
	fun `the daemon config takes its min API from the baseline the proxy app build dexed`() =
		runTest {
			// A project whose effective dex level is not the protocol default. The daemon
			// must dex increments the way the seed payload was dexed, so the value has to
			// travel from setup.json into the config rather than default at each end.
			val controller = controller()

			controller.respawn(layout(), proxyApp(minApi = 26), controller.epochSnapshot())

			assertThat(daemon.startConfigs.single().minApi).isEqualTo(26)
		}

	@Test
	fun `only a respawn tells the daemon its baseline is unchanged`() =
		runTest {
			// A respawn restarts the daemon against the baseline the dead one ran on, so the
			// session's generated R and resource ids stay valid. A start follows a proxy app
			// build, whose ids may differ, so the daemon must drop them.
			val controller = controller()

			controller.start(layout(), proxyApp())
			controller.respawn(layout(), proxyApp(), controller.epochSnapshot())

			assertThat(daemon.startConfigs.map { it.sameBaseline }).containsExactly(false, true).inOrder()
		}
}
