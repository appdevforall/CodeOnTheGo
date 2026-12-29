package org.appdevforall.codeonthego.sqlitedebugger

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DebuggerEndpointAnnounceTest {
	@Test
	fun `the request goes only to the paired app`() {
		val app = ApplicationProvider.getApplicationContext<Application>()

		DebuggerEndpointAnnounce.send(app, "com.example")

		val intent = shadowOf(app).broadcastIntents.single()
		assertThat(intent.action).isEqualTo("org.appdevforall.sqlitedebugger.ANNOUNCE")
		assertThat(intent.`package`).isEqualTo("com.example")
	}

	@Test
	fun `each app is given the same Binder, with the token it reported`() {
		val app = ApplicationProvider.getApplicationContext<Application>()

		DebuggerEndpointAnnounce.sendClient(app, "com.example", "tok-en_1")
		DebuggerEndpointAnnounce.sendClient(app, "com.other", "tok-en_2")

		val (first, second) = shadowOf(app).broadcastIntents
		assertThat(first.action).isEqualTo("org.appdevforall.sqlitedebugger.CLIENT")
		assertThat(first.`package`).isEqualTo("com.example")
		assertThat(first.getStringExtra("token")).isEqualTo("tok-en_1")
		assertThat(first.extras!!.getBinder("client")).isNotNull()
		assertThat(second.extras!!.getBinder("client")).isSameInstanceAs(first.extras!!.getBinder("client"))
	}
}
