package org.appdevforall.codeonthego.actions.debug

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.lsp.IDEDebugClientImpl
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Which app Restart starts (ADFA-7720). */
@RunWith(RobolectricTestRunner::class)
class RestartVmActionTest {
	private val context = ApplicationProvider.getApplicationContext<Application>()

	@After
	fun tearDown() = unmockkAll()

	@Test
	fun `Restart takes the app that is debugged, not one whose launch was cancelled`() {
		mockkObject(DebugLauncher, IDEDebugClientImpl.Companion)
		every { IDEDebugClientImpl.getInstance() } returns mockk { every { debugeePackage } returns "com.example.cancelled" }
		every { DebugLauncher.currentPackage } returns "com.example.debugged"
		coEvery { DebugLauncher.launch(any(), any()) } returns true

		runBlocking { RestartVmAction(context).execAction(ActionData.create(context)) }

		coVerify(exactly = 1) { DebugLauncher.launch(any(), "com.example.debugged") }
	}
}
