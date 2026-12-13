package org.appdevforall.codeonthego.utils

/**
 * Whether this is a JVM unit test run (as opposed to an instrumented test on a device).
 */
fun isUnitTestMode(): Boolean = System.getProperty("androidide.test.mode") == "true"

fun isTestMode(): Boolean {
	// Check system property (for unit tests)
	if (isUnitTestMode()) {
		return true
	}

	return VMUtils.isInstrumentedTest
}
