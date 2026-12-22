package org.appdevforall.codeonthego.utils

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LateAttachWindowsTest {
	@Test
	fun `no window is open at first`() {
		assertThat(LateAttachWindows().isOpen).isFalse()
	}

	@Test
	fun `a window stays open until it is closed`() {
		val windows = LateAttachWindows()
		val close = windows.open()
		assertThat(windows.isOpen).isTrue()
		close()
		assertThat(windows.isOpen).isFalse()
	}

	@Test
	fun `a second launch's window keeps the service up after the first closes`() {
		val windows = LateAttachWindows()
		val closeFirst = windows.open()
		val closeSecond = windows.open()
		closeFirst()
		assertThat(windows.isOpen).isTrue()
		closeSecond()
		assertThat(windows.isOpen).isFalse()
	}

	@Test
	fun `closing a window twice does not close another`() {
		val windows = LateAttachWindows()
		val closeFirst = windows.open()
		windows.open()
		closeFirst()
		closeFirst()
		assertThat(windows.isOpen).isTrue()
	}
}
