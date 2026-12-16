package org.appdevforall.codeonthego.app

import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test

class SamsungClipboardLeakFixTest {
	private val context = mockk<Context>()

	@Test
	fun `on a Samsung phone the clipboard manager is fetched from the given context`() {
		every { context.getSystemService("semclipboard") } returns Any()

		assertThat(SamsungClipboardLeakFix.apply(context, manufacturer = "samsung")).isTrue()
		verify(exactly = 1) { context.getSystemService("semclipboard") }
	}

	@Test
	fun `the maker name matches in any case`() {
		every { context.getSystemService("semclipboard") } returns Any()

		assertThat(SamsungClipboardLeakFix.apply(context, manufacturer = "SAMSUNG")).isTrue()
	}

	@Test
	fun `other makers' phones are left alone`() {
		assertThat(SamsungClipboardLeakFix.apply(context, manufacturer = "Google")).isFalse()
		verify(exactly = 0) { context.getSystemService(any<String>()) }
	}

	@Test
	fun `a Samsung phone without the service reports false`() {
		every { context.getSystemService("semclipboard") } returns null

		assertThat(SamsungClipboardLeakFix.apply(context, manufacturer = "samsung")).isFalse()
	}

	@Test
	fun `a failure is caught and leaves startup going`() {
		every { context.getSystemService("semclipboard") } throws SecurityException("denied")

		assertThat(SamsungClipboardLeakFix.apply(context, manufacturer = "samsung")).isFalse()
	}

	@Test
	fun `a linkage error from the constructor is caught and leaves startup going`() {
		every { context.getSystemService("semclipboard") } throws NoClassDefFoundError("Knox persona")

		assertThat(SamsungClipboardLeakFix.apply(context, manufacturer = "samsung")).isFalse()
	}
}
