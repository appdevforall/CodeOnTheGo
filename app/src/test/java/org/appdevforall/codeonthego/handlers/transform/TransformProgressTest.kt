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
		progress.setExpected(old, ExpectedRun(406, 30_000))
		assertThat(progress.kind).isEqualTo(TransformRunKind.BUILD)
		assertThat(progress.expectedTotal).isNull()
		assertThat(progress.lastCount).isEqualTo(0)
	}

	@Test
	fun `the time left is the last run's duration less the time elapsed, however the count moves`() {
		// The moto g's logged build: step 619 of 821 at 0:46, then 130 s for the rest.
		progress.setExpected(progress.start(TransformRunKind.BUILD, "build :app:assembleDebug"), ExpectedRun(821, 176_000))
		progress.onCount(85, 1_000L)
		assertThat(progress.onCount(619, 47_000L)).isEqualTo(TransformProgress.Snapshot(619, 821, 46_000L, TimeLeft.Minutes(2)))
		assertThat(progress.onCount(652, 109_000L).timeLeft).isEqualTo(TimeLeft.Minutes(1))
		assertThat(progress.snapshot(144_000L).timeLeft).isEqualTo(TimeLeft.AlmostDone)
		assertThat(progress.onCount(821, 177_000L).timeLeft).isEqualTo(TimeLeft.AlmostDone)
		assertThat(progress.durationMs).isEqualTo(176_000L)
	}

	@Test
	fun `no stored run means a first run, shown only once the store has been read`() {
		val generation = progress.start(TransformRunKind.SYNC, "sync")
		assertThat(progress.onCount(5, 0L).timeLeft).isEqualTo(TimeLeft.Hidden)
		progress.setExpected(generation, null)
		assertThat(progress.snapshot(1_000L).timeLeft).isEqualTo(TimeLeft.FirstRun)
	}

	@Test
	fun `a total without a duration shows the elapsed time`() {
		progress.setExpected(progress.start(TransformRunKind.SYNC, "sync"), ExpectedRun(406, null))
		assertThat(progress.onCount(5, 0L).timeLeft).isEqualTo(TimeLeft.Hidden)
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
