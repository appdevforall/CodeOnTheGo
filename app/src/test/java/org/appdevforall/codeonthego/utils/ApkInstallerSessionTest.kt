package org.appdevforall.codeonthego.utils

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.logging.provider.IdeLogRouter
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.slf4j.event.Level
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ApkInstallerSessionTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	@Before
	@After
	fun resetInFlightSessions() {
		ApkInstaller.clearInFlightUserSessionsForTesting(
			ApplicationProvider.getApplicationContext(),
		)
	}

	private fun sessionInfo(id: Int): PackageInstaller.SessionInfo =
		mockk {
			every { sessionId } returns id
		}

	@Test
	fun `abandonMySessions abandons all 50 sessions and tolerates already-finalized ones`() {
		val active = (1..50).toMutableSet()
		val installer = mockk<PackageInstaller>()
		every { installer.mySessions } answers { active.map(::sessionInfo) }
		every { installer.abandonSession(any()) } answers {
			val id = firstArg<Int>()
			if (id == 25) {
				throw SecurityException("Session 25 already finalized")
			}
			active.remove(id)
		}

		val abandoned = ApkInstaller.abandonMySessions(installer)

		assertThat(abandoned).isEqualTo(49)
		assertThat(active).containsExactly(25)
	}

	@Test
	fun `installUsingSession does not abandon other in-flight sessions and abandonMySessions preserves pending user installs`() =
		runTest {
			val apk = tempFolder.newFile("app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
			val activeSessions = (1..49).toMutableSet()
			var nextId = 100

			val session = mockk<PackageInstaller.Session>(relaxed = true)
			every { session.openWrite(any(), any(), any()) } returns ByteArrayOutputStream()
			justRun { session.fsync(any()) }
			justRun { session.commit(any()) }
			justRun { session.close() }

			val installer = mockk<PackageInstaller>()
			every { installer.mySessions } answers { activeSessions.map(::sessionInfo) }
			every { installer.abandonSession(any()) } answers {
				activeSessions.remove(firstArg<Int>())
			}
			every { installer.createSession(any()) } answers {
				if (activeSessions.size >= 50) {
					throw IllegalStateException("Too many active sessions for UID 10600")
				}
				val id = nextId++
				activeSessions += id
				id
			}
			every { installer.openSession(any()) } returns session

			val baseContext = ApplicationProvider.getApplicationContext<Context>()
			val pm = spyk(baseContext.packageManager)
			every { pm.packageInstaller } returns installer
			val context = spyk(baseContext)
			every { context.packageManager } returns pm

			// 1. Start a Run-button / InstallFileAction install (session 100); it is now waiting for confirmation.
			val runButtonResult = ApkInstaller.installUsingSession(context, apk, Intent())
			assertThat(runButtonResult).isEqualTo(ApkInstaller.SessionLaunchResult.Started(100))
			assertThat(activeSessions).contains(100)

			// 2. Quick Build sweeps stale sessions before provisioning: all 49 stale sessions are
			//    abandoned, but the pending Run-button session (100) is preserved.
			val swept = ApkInstaller.abandonMySessions(installer)
			assertThat(swept).isEqualTo(49)
			assertThat(activeSessions).containsExactly(100)

			// 3. Quick Build starts its proxy install (session 101): session 100 is still not abandoned.
			val quickBuildIntent =
				Intent().putExtra(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, true)
			val quickBuildResult = ApkInstaller.installUsingSession(context, apk, quickBuildIntent)
			assertThat(quickBuildResult).isEqualTo(ApkInstaller.SessionLaunchResult.Started(101))
			assertThat(activeSessions).containsExactly(100, 101)

			// 4. Reverse direction: another Run-button / InstallFileAction install (session 102)
			//    does not abandon the pending Quick Build session (101).
			val secondUserInstall = ApkInstaller.installUsingSession(context, apk, Intent())
			assertThat(secondUserInstall).isEqualTo(ApkInstaller.SessionLaunchResult.Started(102))
			assertThat(activeSessions).containsExactly(100, 101, 102)

			// 5. Once session 100 finishes with a terminal broadcast, sweeping abandons the stale
			//    Quick Build session (101) while preserving the active Standard Run session (102).
			activeSessions.remove(100)
			ApkInstaller.onInstallStatusBroadcast(
				Intent()
					.putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
					.putExtra(PackageInstaller.EXTRA_SESSION_ID, 100),
				context,
			)
			ApkInstaller.abandonMySessions(context)
			assertThat(activeSessions).containsExactly(102)
		}

	@Test
	fun `abandonMySessions tracks Quick Build ownership across restarts and excludes staging or active Standard Run sessions`() =
		runTest {
			val apk = tempFolder.newFile("staging.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
			val activeSessions = mutableSetOf<Int>()
			var nextId = 200

			val installer = mockk<PackageInstaller>()
			val baseContext = ApplicationProvider.getApplicationContext<Context>()
			val pm = spyk(baseContext.packageManager)
			every { pm.packageInstaller } returns installer
			val context = spyk(baseContext)
			every { context.packageManager } returns pm

			var sweepDuringStaging = false
			val session = mockk<PackageInstaller.Session>(relaxed = true)
			every { session.openWrite(any(), any(), any()) } answers {
				if (sweepDuringStaging) {
					// Simulate Quick Build's startup sweep running WHILE Standard Run is actively
					// staging APK bytes (after createSession, before session.commit).
					ApkInstaller.abandonMySessions(context)
				}
				ByteArrayOutputStream()
			}
			justRun { session.fsync(any()) }
			justRun { session.commit(any()) }
			justRun { session.close() }

			every { installer.mySessions } answers { activeSessions.map(::sessionInfo) }
			every { installer.abandonSession(any()) } answers {
				activeSessions.remove(firstArg<Int>())
			}
			every { installer.createSession(any()) } answers {
				val id = nextId++
				activeSessions += id
				id
			}
			every { installer.openSession(any()) } returns session

			// 1. Create a Quick Build session (200) before Standard Run starts.
			val quickBuildIntent =
				Intent().putExtra(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, true)
			val firstQuickBuild = ApkInstaller.installUsingSession(context, apk, quickBuildIntent)
			assertThat(firstQuickBuild).isEqualTo(ApkInstaller.SessionLaunchResult.Started(200))
			assertThat(activeSessions).containsExactly(200)

			// 2. Start a Standard Run install (201) whose openWrite triggers a Quick Build sweep
			//    mid-staging: stale Quick Build session 200 is abandoned, while staging Standard Run
			//    session 201 is preserved.
			sweepDuringStaging = true
			val standardRunResult = ApkInstaller.installUsingSession(context, apk, Intent())
			sweepDuringStaging = false
			assertThat(standardRunResult).isEqualTo(ApkInstaller.SessionLaunchResult.Started(201))
			assertThat(activeSessions).containsExactly(201)

			// 3. Create another Quick Build session (202) and an untracked non-Quick-Build session (203),
			//    then clear in-memory state to simulate an app process restart.
			val secondQuickBuild = ApkInstaller.installUsingSession(context, apk, quickBuildIntent)
			assertThat(secondQuickBuild).isEqualTo(ApkInstaller.SessionLaunchResult.Started(202))
			activeSessions += 203
			assertThat(activeSessions).containsExactly(201, 202, 203)

			ApkInstaller.clearInMemorySessionsForTesting()

			// 4. After restart, startup sweep abandons only the persisted Quick Build session (202)
			//    and excludes both the persisted Standard Run session (201) and untracked session (203).
			val sweptAfterRestart = ApkInstaller.abandonMySessions(context)
			assertThat(sweptAfterRestart).isEqualTo(1)
			assertThat(activeSessions).containsExactly(201, 203)
		}

	@Test
	fun `installUsingSession reports TooManySessions distinctly from Failed when cap remains full`() =
		runTest {
			val apk = tempFolder.newFile("app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

			val installer = mockk<PackageInstaller>()
			every { installer.mySessions } returns emptyList()
			every { installer.createSession(any()) } throws
				IllegalStateException("Too many active sessions for UID 10600")

			val baseContext = ApplicationProvider.getApplicationContext<Context>()
			val pm = spyk(baseContext.packageManager)
			every { pm.packageInstaller } returns installer
			val context = spyk(baseContext)
			every { context.packageManager } returns pm

			val capResult = ApkInstaller.installUsingSession(context, apk, Intent())

			every { installer.createSession(any()) } throws IllegalStateException("Some other error")
			val genericResult = ApkInstaller.installUsingSession(context, apk, Intent())

			assertThat(capResult).isEqualTo(ApkInstaller.SessionLaunchResult.TooManySessions)
			assertThat(genericResult).isEqualTo(ApkInstaller.SessionLaunchResult.Failed)
		}

	@Test
	fun `abandonMySessions at 50-session cap sweeps persisted user sessions from dead process but preserves live ones`() =
		runTest {
			val apk = tempFolder.newFile("app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
			val activeSessions = mutableListOf<Int>()

			fun sessionInfo(id: Int): PackageInstaller.SessionInfo =
				mockk<PackageInstaller.SessionInfo>().apply {
					every { sessionId } returns id
				}

			val session = mockk<PackageInstaller.Session>(relaxed = true)
			every { session.openWrite(any(), any(), any()) } answers { java.io.ByteArrayOutputStream() }
			justRun { session.fsync(any()) }
			justRun { session.commit(any()) }
			justRun { session.close() }

			val installer = mockk<PackageInstaller>()
			every { installer.mySessions } answers { activeSessions.map(::sessionInfo) }
			every { installer.abandonSession(any()) } answers {
				activeSessions.remove(firstArg<Int>())
			}
			var nextId = 1
			every { installer.createSession(any()) } answers {
				val id = nextId++
				activeSessions += id
				id
			}
			every { installer.openSession(any()) } returns session

			val baseContext = ApplicationProvider.getApplicationContext<Context>()
			val pm = spyk(baseContext.packageManager)
			every { pm.packageInstaller } returns installer
			val context = spyk(baseContext)
			every { context.packageManager } returns pm

			// 1. Standard Run session (1) from a previous process, persisted before restart.
			val deadProcessSession = ApkInstaller.installUsingSession(context, apk, Intent())
			assertThat(deadProcessSession).isEqualTo(ApkInstaller.SessionLaunchResult.Started(1))
			ApkInstaller.clearInMemorySessionsForTesting()

			// 2. Fill up to 49 sessions with untracked sessions, then start a live Standard Run (50).
			for (id in 2..49) {
				activeSessions += id
			}
			nextId = 50
			val liveSession = ApkInstaller.installUsingSession(context, apk, Intent())
			assertThat(liveSession).isEqualTo(ApkInstaller.SessionLaunchResult.Started(50))
			assertThat(activeSessions).hasSize(50)

			// 3. At the 50-session cap, sweep abandons the persisted dead-process session (1) and
			//    untracked sessions (2..49), while preserving the live Standard Run session (50).
			val swept = ApkInstaller.abandonMySessions(context)
			assertThat(swept).isEqualTo(49)
			assertThat(activeSessions).containsExactly(50)
		}

	@Test
	fun `a commit that throws leaves no note, as its session reports no result`() =
		runTest {
			val apk = tempFolder.newFile("app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
			val session = mockk<PackageInstaller.Session>(relaxed = true)
			every { session.openWrite(any(), any(), any()) } returns ByteArrayOutputStream()
			every { session.commit(any()) } throws SecurityException("commit refused")

			val installer = mockk<PackageInstaller>()
			every { installer.createSession(any()) } returns 300
			every { installer.openSession(300) } returns session
			justRun { installer.abandonSession(300) }

			val baseContext = ApplicationProvider.getApplicationContext<Context>()
			val pm = spyk(baseContext.packageManager)
			every { pm.packageInstaller } returns installer
			val context = spyk(baseContext)
			every { context.packageManager } returns pm

			// What ProjectHandlerActivity passes: a note before the commit, dropped when the commit fails.
			val notes = mutableSetOf<Int>()
			var noted = false
			val result =
				ApkInstaller.installUsingSession(
					context,
					apk,
					Intent(),
					beforeCommit = {
						notes += it
						noted = true
					},
					onCommitFailed = { notes -= it },
				)

			assertThat(result).isEqualTo(ApkInstaller.SessionLaunchResult.Failed)
			assertThat(noted).isTrue()
			assertThat(notes).isEmpty()
		}

	/** A context whose PackageInstaller creates session [id], whose commit succeeds and whose abandon is recorded. */
	private fun committingContext(
		id: Int,
		abandoned: MutableList<Int>,
	): Context {
		val session = mockk<PackageInstaller.Session>(relaxed = true)
		every { session.openWrite(any(), any(), any()) } returns ByteArrayOutputStream()
		val installer = mockk<PackageInstaller>()
		every { installer.createSession(any()) } returns id
		every { installer.openSession(id) } returns session
		every { installer.abandonSession(id) } answers { abandoned += id }
		val baseContext = ApplicationProvider.getApplicationContext<Context>()
		val pm = spyk(baseContext.packageManager)
		every { pm.packageInstaller } returns installer
		return spyk(baseContext).also { every { it.packageManager } returns pm }
	}

	@Test
	fun `a cancelled install is neither reported as Failed nor logged as an error`() =
		runTest {
			val apk = tempFolder.newFile("app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
			val context = committingContext(400, mutableListOf())
			val errors = CopyOnWriteArrayList<String>()
			val sink =
				IdeLogRouter.ExternalSink { level, loggerName, message, _ ->
					if (level == Level.ERROR && loggerName == ApkInstaller::class.java.name) errors += message
				}
			var result: ApkInstaller.SessionLaunchResult? = null

			IdeLogRouter.addSink(sink)
			try {
				val install =
					launch {
						val job = coroutineContext.job
						// The caller goes away while the session is staged, as when the editor closes mid-install.
						result = ApkInstaller.installUsingSession(context, apk, Intent(), beforeCommit = { job.cancel() })
					}
				install.join()
				assertThat(install.isCancelled).isTrue()
			} finally {
				IdeLogRouter.removeSink(sink)
			}

			assertThat(result).isNull()
			assertThat(errors).isEmpty()
		}

	@Test
	fun `an Exception from beforeCommit is logged and the install goes on, while an OutOfMemoryError propagates`() =
		runTest {
			val apk = tempFolder.newFile("app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
			val abandoned = mutableListOf<Int>()

			val goesOn =
				ApkInstaller.installUsingSession(
					committingContext(500, abandoned),
					apk,
					Intent(),
					beforeCommit = { throw IllegalStateException("note refused") },
				)
			assertThat(goesOn).isEqualTo(ApkInstaller.SessionLaunchResult.Started(500))

			val forgotten = mutableListOf<Int>()
			val thrown =
				runCatching {
					ApkInstaller.installUsingSession(
						committingContext(501, abandoned),
						apk,
						Intent(),
						beforeCommit = { throw OutOfMemoryError("note") },
						onCommitFailed = { forgotten += it },
					)
				}.exceptionOrNull()
			assertThat(thrown).isInstanceOf(OutOfMemoryError::class.java)
			// Cleaned up on the way out, as for any other failure.
			assertThat(forgotten).containsExactly(501)
			assertThat(abandoned).containsExactly(501)
		}

	@Test
	fun `abandonSession retains tracking when abandonment throws and session is not finalized`() =
		runTest {
			val apk = tempFolder.newFile("app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
			val installer = mockk<PackageInstaller>()
			val session = mockk<PackageInstaller.Session>(relaxed = true)
			every { session.openWrite(any(), any(), any()) } returns ByteArrayOutputStream()

			every { installer.createSession(any()) } returns 77
			every { installer.openSession(77) } returns session
			every { installer.abandonSession(77) } throws RuntimeException("transient IPC binder failure")
			every { installer.getSessionInfo(77) } returns sessionInfo(77)
			every { installer.mySessions } returns listOf(sessionInfo(77))

			val baseContext = ApplicationProvider.getApplicationContext<Context>()
			val pm = spyk(baseContext.packageManager)
			every { pm.packageInstaller } returns installer
			val context = spyk(baseContext)
			every { context.packageManager } returns pm

			val quickBuildIntent =
				Intent().putExtra(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, true)
			val launch = ApkInstaller.installUsingSession(context, apk, quickBuildIntent)
			assertThat(launch).isEqualTo(ApkInstaller.SessionLaunchResult.Started(77))

			val abandonedContext = ApkInstaller.abandonSession(context, 77)
			assertThat(abandonedContext).isFalse()

			var sweptId: Int? = null
			every { installer.abandonSession(77) } answers {
				sweptId = 77
			}
			val swept = ApkInstaller.abandonMySessions(installer)
			assertThat(swept).isEqualTo(1)
			assertThat(sweptId).isEqualTo(77)
		}

	@Test
	fun `abandonSession removes tracking when abandonment throws but session is confirmed finalized`() =
		runTest {
			val apk = tempFolder.newFile("app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
			val installer = mockk<PackageInstaller>()
			val session = mockk<PackageInstaller.Session>(relaxed = true)
			every { session.openWrite(any(), any(), any()) } returns ByteArrayOutputStream()

			every { installer.createSession(any()) } returns 88
			every { installer.openSession(88) } returns session
			every { installer.abandonSession(88) } throws SecurityException("Session 88 already finalized")
			every { installer.getSessionInfo(88) } returns null
			every { installer.mySessions } returns listOf(sessionInfo(88))

			val baseContext = ApplicationProvider.getApplicationContext<Context>()
			val pm = spyk(baseContext.packageManager)
			every { pm.packageInstaller } returns installer
			val context = spyk(baseContext)
			every { context.packageManager } returns pm

			val quickBuildIntent =
				Intent().putExtra(ApkInstaller.EXTRA_SUPPRESS_POST_INSTALL_LAUNCH, true)
			ApkInstaller.installUsingSession(context, apk, quickBuildIntent)

			val abandoned = ApkInstaller.abandonSession(context, 88)
			assertThat(abandoned).isFalse()

			var sweepCalled = false
			every { installer.abandonSession(88) } answers { sweepCalled = true }
			val swept = ApkInstaller.abandonMySessions(installer)
			assertThat(swept).isEqualTo(0)
			assertThat(sweepCalled).isFalse()
		}
}
