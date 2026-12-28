package org.appdevforall.codeonthego.app

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * ADFA-7339: in a JVM unit test, every way a crash reaches the app's crash handling must log it
 * and return. Passing it on looped through earlier instances' handlers until StackOverflowError,
 * or reached the loaders' exitProcess, which ended the test JVM.
 *
 * The first two tests are the same on purpose: whichever runs second has an earlier
 * [IDEApplication] in the same JVM, which is the case that looped. The loader tests cover callers
 * that bypass the installed handler, such as the plugin crash Looper guard.
 *
 * If a handler does end the JVM, Gradle reports the running test as skipped, not failed, and the
 * build fails with "finished with non-zero exit value 1".
 */
@RunWith(RobolectricTestRunner::class)
class IDEApplicationUncaughtExceptionTest {
	private var previousTestMode: String? = null

	@Before
	fun setUp() {
		previousTestMode = System.setProperty("androidide.test.mode", "true")
		ApplicationProvider.getApplicationContext<IDEApplication>()
	}

	@After
	fun tearDown() {
		val previous = previousTestMode
		if (previous == null) {
			System.clearProperty("androidide.test.mode")
		} else {
			System.setProperty("androidide.test.mode", previous)
		}
	}

	@Test
	fun givenAUnitTest_whenAThreadCrashes_thenTheHandlerReturns() = crashAndReturn()

	@Test
	fun givenAUnitTest_whenAThreadCrashesAgain_thenTheHandlerReturns() = crashAndReturn()

	@Test
	fun givenAUnitTest_whenTheDeviceProtectedLoaderHandlesACrash_thenItReturns() {
		DeviceProtectedApplicationLoader.handleUncaughtException(Thread.currentThread(), crash())
	}

	@Test
	fun givenAUnitTest_whenTheCredentialProtectedLoaderHandlesACrash_thenItReturns() {
		CredentialProtectedApplicationLoader.handleUncaughtException(Thread.currentThread(), crash())
	}

	private fun crashAndReturn() {
		val handler = Thread.getDefaultUncaughtExceptionHandler()
		assertThat(handler).isNotNull()

		handler!!.uncaughtException(Thread.currentThread(), crash())
	}

	private fun crash() = IllegalStateException("ADFA-7339 test")
}
