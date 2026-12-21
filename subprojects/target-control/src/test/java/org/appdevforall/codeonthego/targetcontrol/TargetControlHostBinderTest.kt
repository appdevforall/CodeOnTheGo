package org.appdevforall.codeonthego.targetcontrol

import android.os.Binder
import android.os.IBinder
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.targetruntime.ITargetControl
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * The trust boundary of [TargetControlHostService.HostBinder] against a real [TargetConnections].
 * The calling uid and PackageManager are injected, since both are stubs on the JVM.
 */
class TargetControlHostBinderTest {
	private companion object {
		const val APP = "com.example.app"
		const val APP_UID = 10123
		const val OTHER_UID = 10999
	}

	private val connections = TargetConnections()
	private var callingUid = APP_UID
	private val owners = mapOf(APP_UID to arrayOf(APP), OTHER_UID to arrayOf("com.example.other"))
	private val binder =
		TargetControlHostService.HostBinder(
			connections,
			packagesForUid = { uid -> owners[uid] },
			callingUid = { callingUid },
		)

	private fun target(version: Int = ITargetControl.INTERFACE_VERSION): ITargetControl =
		object : ITargetControl.Default() {
			override fun interfaceVersion(): Int = version
		}

	// A binder whose death the test controls. dieOnLink simulates a death right after linkToDeath,
	// before the host publishes the connection.
	private class FakeBinder(
		private val dieOnLink: Boolean = false,
	) : Binder() {
		var alive = true
		val recipients = mutableListOf<IBinder.DeathRecipient>()
		var unlinked = 0

		override fun isBinderAlive(): Boolean = alive

		override fun linkToDeath(
			recipient: IBinder.DeathRecipient,
			flags: Int,
		) {
			recipients += recipient
			if (dieOnLink) die()
		}

		override fun unlinkToDeath(
			recipient: IBinder.DeathRecipient,
			flags: Int,
		): Boolean {
			unlinked++
			return recipients.remove(recipient)
		}

		fun die() {
			alive = false
			recipients.toList().forEach { it.binderDied() }
		}
	}

	private fun targetOn(binder: IBinder): ITargetControl =
		object : ITargetControl.Default() {
			override fun interfaceVersion(): Int = ITargetControl.INTERFACE_VERSION

			override fun asBinder(): IBinder = binder
		}

	@Test
	fun `an app that connects while CoGo expects none is published once CoGo expects it`() {
		val control = target()

		binder.connect(APP, control)
		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)

		connections.expect(APP)

		val state = connections.state.value as TargetConnectionState.Connected
		assertThat(state.control).isSameInstanceAs(control)
	}

	@Test
	fun `a foreign uid claiming the expected package is rejected`() {
		connections.expect(APP)
		callingUid = OTHER_UID

		val error = assertThrows(SecurityException::class.java) { binder.connect(APP, target()) }

		assertThat(error.message).contains("does not own $APP")
		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
	}

	@Test
	fun `an app that is not the expected one is registered but not published`() {
		connections.expect(APP)
		callingUid = OTHER_UID

		binder.connect("com.example.other", target())

		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
	}

	@Test
	fun `a connect without a control interface is rejected`() {
		connections.expect(APP)

		assertThrows(SecurityException::class.java) { binder.connect(APP, null) }
		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
	}

	@Test
	fun `a runtime of another interface version is refused and the versions recorded`() {
		connections.expect(APP)
		val appVersion = ITargetControl.INTERFACE_VERSION + 1

		assertThrows(SecurityException::class.java) { binder.connect(APP, target(appVersion)) }

		assertThat(connections.state.value)
			.isEqualTo(TargetConnectionState.VersionMismatch(APP, appVersion, ITargetControl.INTERFACE_VERSION))
	}

	@Test
	fun `the expected app from its own uid connects`() {
		connections.expect(APP)
		val control = target()

		binder.connect(APP, control)

		val state = connections.state.value as TargetConnectionState.Connected
		assertThat(state.packageName).isEqualTo(APP)
		assertThat(state.uid).isEqualTo(APP_UID)
		assertThat(state.control).isSameInstanceAs(control)
		assertThat(state.foreground).isFalse()
	}

	@Test
	fun `an app no longer expected is unpublished and published again when expected again`() {
		connections.expect(APP)
		val control = target()
		binder.connect(APP, control)

		connections.expect(null)
		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)

		connections.expect(APP)
		assertThat((connections.state.value as TargetConnectionState.Connected).control).isSameInstanceAs(control)
	}

	@Test
	fun `an app that dies during its connect is not published`() {
		connections.expect(APP)
		val appBinder = FakeBinder(dieOnLink = true)

		binder.connect(APP, targetOn(appBinder))

		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
		assertThat(appBinder.recipients).isEmpty()
	}

	@Test
	fun `the app's death unpublishes it`() {
		connections.expect(APP)
		val appBinder = FakeBinder()
		binder.connect(APP, targetOn(appBinder))

		appBinder.die()

		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
	}

	@Test
	fun `a restarted app replaces the old registration, whose death changes nothing`() {
		connections.expect(APP)
		val oldBinder = FakeBinder()
		binder.connect(APP, targetOn(oldBinder))
		val newControl = targetOn(FakeBinder())
		binder.connect(APP, newControl)

		assertThat(oldBinder.recipients).isEmpty()
		oldBinder.die()

		assertThat((connections.state.value as TargetConnectionState.Connected).control).isSameInstanceAs(newControl)
	}

	@Test
	fun `a foreground report counts only from the connected uid`() {
		connections.expect(APP)
		binder.connect(APP, target())

		callingUid = OTHER_UID
		binder.onForegroundChanged(true)
		assertThat((connections.state.value as TargetConnectionState.Connected).foreground).isFalse()

		callingUid = APP_UID
		binder.onForegroundChanged(true)
		assertThat((connections.state.value as TargetConnectionState.Connected).foreground).isTrue()
	}

	@Test
	fun `expecting another app drops the connection`() {
		connections.expect(APP)
		binder.connect(APP, target())

		connections.expect("com.example.other")

		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
	}
}
