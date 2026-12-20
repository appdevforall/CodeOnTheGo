package org.appdevforall.codeonthego.targetcontrol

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

	@Test
	fun `a connect is refused while CoGo expects no app`() {
		val error = assertThrows(SecurityException::class.java) { binder.connect(APP, target()) }

		// The message pins the no-app branch: without it, the not-expected branch also throws.
		assertThat(error.message).contains("expects no app")
		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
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
	fun `an app that is not the expected one is rejected even from its own uid`() {
		connections.expect(APP)
		callingUid = OTHER_UID

		val error = assertThrows(SecurityException::class.java) { binder.connect("com.example.other", target()) }

		assertThat(error.message).contains("expects $APP")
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

	// CoGo can stop expecting the app during the connect's own call into it.
	private fun targetDroppedDuringConnect(version: Int = ITargetControl.INTERFACE_VERSION): ITargetControl =
		object : ITargetControl.Default() {
			override fun interfaceVersion(): Int {
				connections.expect(null)
				return version
			}
		}

	@Test
	fun `an app no longer expected by the end of its connect is not published`() {
		connections.expect(APP)

		val error = assertThrows(SecurityException::class.java) { binder.connect(APP, targetDroppedDuringConnect()) }

		assertThat(error.message).contains("no longer expected")
		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
	}

	@Test
	fun `a version mismatch from an app no longer expected is not published`() {
		connections.expect(APP)

		assertThrows(SecurityException::class.java) {
			binder.connect(APP, targetDroppedDuringConnect(ITargetControl.INTERFACE_VERSION + 1))
		}

		assertThat(connections.state.value).isEqualTo(TargetConnectionState.Disconnected)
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
