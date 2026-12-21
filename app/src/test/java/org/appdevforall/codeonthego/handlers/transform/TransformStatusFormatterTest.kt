package org.appdevforall.codeonthego.handlers.transform

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.util.Locale

class TransformStatusFormatterTest {
	private object English : TransformStatusStrings {
		override fun done(count: String) = "Preparing libraries: step $count done"

		override fun ofTotal(
			count: String,
			total: String,
		) = "Preparing libraries: step $count of about $total"

		override fun elapsed(time: String) = "$time elapsed"

		override fun firstRun(time: String) = "$time elapsed (first run)"

		override fun minutesLeft(minutes: Int) = "about $minutes min left"

		override fun almostDone() = "almost done"

		override fun line(
			progress: String,
			detail: String,
		) = "$progress, $detail"
	}

	private val formatter = TransformStatusFormatter(English, Locale.US)

	@Test
	fun `without a total - the count and the elapsed time`() {
		assertThat(formatter.format(412, null, 135_000L, TimeLeft.Hidden)).isEqualTo("Preparing libraries: step 412 done, 2:15 elapsed")
		assertThat(formatter.format(5, null, 3_725_000L, TimeLeft.Hidden)).isEqualTo("Preparing libraries: step 5 done, 1:02:05 elapsed")
	}

	@Test
	fun `a first run says there is no estimate yet`() {
		assertThat(formatter.format(85, null, 3_000L, TimeLeft.FirstRun))
			.isEqualTo("Preparing libraries: step 85 done, 0:03 elapsed (first run)")
	}

	@Test
	fun `with a total - the elapsed time until there is a time left`() {
		assertThat(formatter.format(412, 1_277, 25_000L, TimeLeft.Hidden))
			.isEqualTo("Preparing libraries: step 412 of about 1,277, 0:25 elapsed")
		assertThat(formatter.format(412, 1_277, 60_000L, TimeLeft.Minutes(5)))
			.isEqualTo("Preparing libraries: step 412 of about 1,277, about 5 min left")
		assertThat(formatter.format(1_277, 1_277, 400_000L, TimeLeft.AlmostDone))
			.isEqualTo("Preparing libraries: step 1,277 of about 1,277, almost done")
	}

	@Test
	fun `a count above the total drops the total and the time left`() {
		assertThat(formatter.format(1_300, 1_277, 541_000L, TimeLeft.AlmostDone))
			.isEqualTo("Preparing libraries: step 1,300 done, 9:01 elapsed")
	}

	@Test
	fun `numbers follow the locale passed in`() {
		assertThat(TransformStatusFormatter(English, Locale.GERMANY).format(1_200, 1_277, 0L, TimeLeft.Hidden))
			.isEqualTo("Preparing libraries: step 1.200 of about 1.277, 0:00 elapsed")
	}
}
