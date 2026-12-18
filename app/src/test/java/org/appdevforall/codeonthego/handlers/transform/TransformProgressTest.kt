package org.appdevforall.codeonthego.handlers.transform

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TransformProgressTest {
	private val progress = TransformProgress()

	@Test
	fun `a new run forgets the last one, and a late total for the old run is dropped`() {
		val old = progress.start(TransformRunKind.SYNC, "sync")
		progress.onCount(300, 0L)
		progress.start(TransformRunKind.BUILD, "build :app:assembleDebug")
		progress.setExpectedTotal(old, 406)
		assertThat(progress.kind).isEqualTo(TransformRunKind.BUILD)
		assertThat(progress.expectedTotal).isNull()
		assertThat(progress.lastCount).isEqualTo(0)
	}

	@Test
	fun `a count reports the total, the elapsed time and the time left`() {
		progress.setExpectedTotal(progress.start(TransformRunKind.BUILD, "build :app:assembleDebug"), 600)
		for (second in 1..60) progress.onCount(second, second * 1_000L)
		assertThat(progress.onCount(61, 61_000L)).isEqualTo(TransformProgress.Snapshot(61, 600, 60_000L, TimeLeft.Minutes(9)))
	}

	@Test
	fun `the notice check fires once per run at 20 transforms`() {
		progress.start(TransformRunKind.SYNC, "sync")
		progress.onCount(19, 0L)
		assertThat(progress.takeNoticeCheck()).isFalse()
		progress.onCount(20, 1L)
		assertThat(progress.takeNoticeCheck()).isTrue()
		progress.onCount(40, 2L)
		assertThat(progress.takeNoticeCheck()).isFalse()
		progress.start(TransformRunKind.BUILD, "build :app:assembleDebug")
		progress.onCount(25, 3L)
		assertThat(progress.takeNoticeCheck()).isTrue()
	}

	@Test
	fun `the notice shows once per update and never on a fresh install`() {
		assertThat(TransformProgress.shouldShowNotice(0L, 2_000L, 1_000L)).isTrue()
		assertThat(TransformProgress.shouldShowNotice(2_000L, 2_000L, 1_000L)).isFalse()
		assertThat(TransformProgress.shouldShowNotice(0L, 1_000L, 1_000L)).isFalse()
	}
}
