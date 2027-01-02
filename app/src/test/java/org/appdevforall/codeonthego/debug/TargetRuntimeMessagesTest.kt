package org.appdevforall.codeonthego.debug

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PermissionInfo
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBinder
import java.util.concurrent.atomic.AtomicInteger

/** Who gets the debugger's port, and who may end an app (ADFA-7720). */
@RunWith(RobolectricTestRunner::class)
class TargetRuntimeMessagesTest {
	private val app = ApplicationProvider.getApplicationContext<Application>()
	private val scope = CoroutineScope(Dispatchers.Default)

	@After
	fun tearDown() {
		ShadowBinder.reset()
		scope.cancel()
	}

	@Test
	fun `the port goes to the uid that calls, as Android names it`() {
		val done = CompletableDeferred<Unit>()
		scope.launch {
			TargetRuntimeMessages.answeringPort(app, { uid -> ANSWER.takeIf { uid == LAUNCHED_UID } }) { done.await() }
		}
		await { hasReceiver() }

		val ide = checkNotNull(ask())
		assertThat(answerFrom(ide, LAUNCHED_UID)).isEqualTo(ANSWER)
		assertThat(answerFrom(ide, LAUNCHED_UID + 1)).isEqualTo(DebugSession.Answer(0, 0))

		done.complete(Unit)
		await { !hasReceiver() }
		assertThat(ask()).isNull()
	}

	@Test
	fun `the app that was told the port is pinged, one that was not told is not`() {
		val done = CompletableDeferred<Unit>()
		scope.launch {
			TargetRuntimeMessages.answeringPort(app, { uid -> ANSWER.takeIf { uid == LAUNCHED_UID } }) { done.await() }
		}
		await { hasReceiver() }
		val ide = checkNotNull(ask())
		val launched = Process()
		val stranger = Process()
		answerFrom(ide, LAUNCHED_UID, launched)
		answerFrom(ide, LAUNCHED_UID + 1, stranger)
		SystemClock.sleep(1_000)

		TargetRuntimeMessages.wakeApp()
		await { launched.pings.get() == 1 }

		// One ping is enough for commands that come together.
		repeat(20) {
			TargetRuntimeMessages.wakeApp()
			Thread.sleep(5)
		}
		assertThat(launched.pings.get()).isEqualTo(1)

		SystemClock.sleep(1_000)
		TargetRuntimeMessages.wakeApp()
		await { launched.pings.get() == 2 }
		assertThat(stranger.pings.get()).isEqualTo(0)

		SystemClock.sleep(1_000)
		TargetRuntimeMessages.forgetApp()
		TargetRuntimeMessages.wakeApp()
		Thread.sleep(200)
		assertThat(launched.pings.get()).isEqualTo(2)
		done.complete(Unit)
	}

	@Test
	fun `the exit goes to the app only, and its refusal is told apart`() {
		assertThat(exit()).isEqualTo(DebugSession.EndReply.GONE)
		val sent = shadowOf(app).broadcastIntents.last()
		assertThat(sent.`package`).isEqualTo(PACKAGE)
		assertThat(sent.flags and Intent.FLAG_RECEIVER_FOREGROUND).isNotEqualTo(0)

		val refuses =
			object : BroadcastReceiver() {
				override fun onReceive(
					context: Context,
					intent: Intent,
				) {
					resultCode = 1
				}
			}
		app.registerReceiver(refuses, IntentFilter(sent.action))
		try {
			assertThat(exit()).isEqualTo(DebugSession.EndReply.REFUSED)
		} finally {
			app.unregisterReceiver(refuses)
		}
	}

	@Test
	fun `only apps signed like CoGo can hold the permission to end an app`() {
		val permission = app.packageManager.getPermissionInfo("org.appdevforall.codeonthego.permission.DEBUG_APPS", 0)

		@Suppress("DEPRECATION")
		assertThat(permission.protectionLevel).isEqualTo(PermissionInfo.PROTECTION_SIGNATURE)
	}

	@Test
	fun `an app that claims the authority of another app's runtime is not that app`() {
		install("com.stranger", authority = "$PACKAGE.cotg-target-runtime")
		assertThat(InstalledApp(app, PACKAGE).uid()).isNull()

		install("com.example.other", authority = "com.example.other.cotg-target-runtime")
		assertThat(InstalledApp(app, "com.example.other").uid()).isEqualTo(LAUNCHED_UID)
	}

	private fun install(
		name: String,
		authority: String,
	) {
		val appInfo =
			ApplicationInfo().apply {
				packageName = name
				uid = LAUNCHED_UID
			}
		val runtime =
			ProviderInfo().apply {
				packageName = name
				this.name = "$name.Runtime"
				this.authority = authority
				applicationInfo = appInfo
			}
		shadowOf(app.packageManager).installPackage(
			PackageInfo().apply {
				packageName = name
				applicationInfo = appInfo
				providers = arrayOf(runtime)
			},
		)
	}

	private fun hasReceiver() = shadowOf(app).hasReceiverForIntent(Intent(ACTION_DEBUG_PORT))

	/** Asks as the runtime does; the answer's Binder, or null when CoGo does not wait for an app. */
	private fun ask(): IBinder? {
		val answer = CompletableDeferred<IBinder?>()
		val result =
			object : BroadcastReceiver() {
				override fun onReceive(
					context: Context,
					intent: Intent,
				) {
					answer.complete(getResultExtras(false)?.getBinder("ide"))
				}
			}
		app.sendOrderedBroadcast(Intent(ACTION_DEBUG_PORT), null, result, null, 0, null, null)
		await { answer.isCompleted }
		return runBlocking { answer.await() }
	}

	private fun answerFrom(
		ide: IBinder,
		uid: Int,
		process: IBinder? = null,
	): DebugSession.Answer {
		// An app that was built before the runtime sent its Binder sends nothing.
		val request = Parcel.obtain().apply { process?.let(::writeStrongBinder) }
		val reply = Parcel.obtain()
		ShadowBinder.setCallingUid(uid)
		ide.transact(IBinder.FIRST_CALL_TRANSACTION, request, reply, 0)
		return DebugSession.Answer(reply.readInt(), reply.readLong())
	}

	private fun exit(): DebugSession.EndReply {
		val reply = scope.async { TargetRuntimeMessages.exitApp(app, PACKAGE) }
		await { reply.isCompleted }
		return runBlocking { reply.await() }
	}

	private fun await(condition: () -> Boolean) {
		val deadline = System.nanoTime() + 5_000_000_000
		while (!condition()) {
			check(System.nanoTime() < deadline) { "timed out" }
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}

	private class Process : Binder() {
		val pings = AtomicInteger()

		override fun pingBinder(): Boolean {
			pings.incrementAndGet()
			return true
		}
	}

	private companion object {
		const val ACTION_DEBUG_PORT = "org.appdevforall.codeonthego.action.DEBUG_PORT"
		const val PACKAGE = "com.example.app"
		const val LAUNCHED_UID = 10123
		val ANSWER = DebugSession.Answer(port = 4711, code = -8_123_456_789_012_345)
	}
}
