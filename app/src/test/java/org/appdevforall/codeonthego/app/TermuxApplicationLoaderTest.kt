package org.appdevforall.codeonthego.app

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import io.sentry.Sentry
import io.sentry.protocol.SentryId
import org.appdevforall.codeonthego.assets.GradleJarLinks
import org.junit.After
import org.junit.Test
import java.io.FileNotFoundException

class TermuxApplicationLoaderTest {
	@After
	fun tearDown() = unmockkAll()

	@Test
	fun `a failed Gradle jar repair is reported and does not stop the app from starting`() {
		mockkObject(GradleJarLinks)
		mockkStatic(Sentry::class)
		every { Sentry.captureException(any()) } returns SentryId.EMPTY_ID
		listOf(FileNotFoundException("library jar"), IllegalArgumentException("malformed list")).forEach { failure ->
			every { GradleJarLinks.ensure(any(), any(), any()) } throws failure

			TermuxApplicationLoader.repairGradleJarLinks()

			verify(exactly = 1) { Sentry.captureException(failure) }
		}
	}
}
