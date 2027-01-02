package org.appdevforall.codeonthego.ui

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class HeightBehindSheetTest {
	@Test
	fun `a sheet that starts halfway down the view covers its lower half`() {
		assertThat(heightBehindSheetPx(viewTop = 200, viewHeight = 1000, scale = 1f, sheetTop = 700)).isEqualTo(500)
	}

	@Test
	fun `the result counts in the view's own pixels, not in the scaled ones on the screen`() {
		// Drawn at half size, the view takes up 500 px from 200 to 700, and the sheet covers 200 of them.
		assertThat(heightBehindSheetPx(viewTop = 200, viewHeight = 1000, scale = 0.5f, sheetTop = 500)).isEqualTo(400)
	}

	@Test
	fun `a sheet below the view covers nothing, and one above it covers all of it`() {
		assertThat(heightBehindSheetPx(viewTop = 200, viewHeight = 1000, scale = 1f, sheetTop = 1300)).isEqualTo(0)
		assertThat(heightBehindSheetPx(viewTop = 200, viewHeight = 1000, scale = 1f, sheetTop = 100)).isEqualTo(1000)
	}
}
