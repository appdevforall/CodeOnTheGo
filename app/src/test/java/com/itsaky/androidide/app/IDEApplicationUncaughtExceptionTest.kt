package com.itsaky.androidide.app

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * ADFA-7339: in a JVM unit test, the crash handler [IDEApplication] installs must log a crash and
 * return. Passing it on looped through earlier instances' handlers until StackOverflowError, or
 * reached the loaders' exitProcess, which ended the test JVM.
 *
 * The two tests are the same on purpose: whichever runs second has an earlier [IDEApplication]
 * in the same JVM, which is the case that looped.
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

	private fun crashAndReturn() {
		val handler = Thread.getDefaultUncaughtExceptionHandler()
		assertThat(handler).isNotNull()

		handler!!.uncaughtException(Thread.currentThread(), IllegalStateException("ADFA-7339 test"))
	}
}
