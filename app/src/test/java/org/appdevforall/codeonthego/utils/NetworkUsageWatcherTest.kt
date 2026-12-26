/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.utils

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins the accounting decisions ADFA-5489 was scoped around: the platform counters are cumulative,
 * so what is plotted is the delta between samples, and a counter reset must not plot as negative
 * traffic.
 *
 * These drive [NetworkUsageWatcher.sampleOnce] directly rather than starting the sampling loop, so
 * there is no waiting and no dependence on thread timing.
 */
@RunWith(RobolectricTestRunner::class)
class NetworkUsageWatcherTest {
	/** Every watcher built here, so the sampling thread each one starts is released. */
	private val created = mutableListOf<NetworkUsageWatcher>()

	@After
	fun tearDown() {
		created.forEach { it.close() }
		created.clear()
	}

	/**
	 * A watcher fed a scripted sequence of cumulative readings, advancing one step per sample.
	 */
	private inner class Fixture(
		rx: List<Long>,
		tx: List<Long> = rx,
		// The device's off-loopback counters, rx and tx alike. Null reads as unsupported, which
		// leaves the UID deltas uncapped.
		device: List<Long>? = null,
	) {
		private var index = -1
		private val rxReadings = rx
		private val txReadings = tx
		private val deviceReadings = device

		private fun readDevice(): Long = deviceReadings?.let { it[index.coerceIn(0, it.lastIndex)] } ?: UNSUPPORTED

		val watcher =
			NetworkUsageWatcher(
				uid = TEST_UID,
				readRxBytes = { rxReadings[index.coerceIn(0, rxReadings.lastIndex)] },
				readTxBytes = { txReadings[index.coerceIn(0, txReadings.lastIndex)] },
				readDeviceRxBytes = ::readDevice,
				readDeviceTxBytes = ::readDevice,
			).also { created += it }

		/** Takes [count] samples, walking the scripted readings. */
		fun sample(count: Int) {
			repeat(count) {
				index++
				watcher.sampleOnce()
			}
		}
	}

	/** The last [count] recorded samples, ignoring the leading zeros of an unfilled buffer. */
	private fun LongArray.recent(count: Int): List<Long> = takeLast(count)

	@Test
	fun `history is all zeros before the first sample`() {
		val fixture = Fixture(listOf(5_000L))

		val usage = fixture.watcher.getUsage()

		assertThat(usage.received).hasLength(NetworkUsageWatcher.MAX_USAGE_ENTRIES)
		assertThat(usage.received.sum()).isEqualTo(0L)
		assertThat(usage.transmitted.sum()).isEqualTo(0L)
	}

	@Test
	fun `plots deltas between samples, not the cumulative counters`() {
		// Cumulative since boot: 1000, then +500, then +2500.
		val fixture = Fixture(listOf(1_000L, 1_500L, 4_000L))

		fixture.sample(3)
		val usage = fixture.watcher.getUsage()

		// The first sample only establishes a baseline, so it contributes 0 rather than a
		// 1000-byte spike for traffic that happened before the chart existed.
		assertThat(usage.received.recent(3)).containsExactly(0L, 500L, 2_500L).inOrder()
		assertThat(usage.transmitted.recent(3)).containsExactly(0L, 500L, 2_500L).inOrder()
	}

	@Test
	fun `loopback IPC within the UID is not plotted as network traffic`() {
		// ADFA-5760: the Gradle daemon streams a build to the Tooling API client over 127.0.0.1.
		// The UID counters climb; nothing leaves the device, so the off-loopback total stays put.
		val fixture = Fixture(rx = listOf(0L, 40_000L, 90_000L), device = listOf(5_000L, 5_000L, 5_000L))

		fixture.sample(3)
		val usage = fixture.watcher.getUsage()

		assertThat(usage.received.recent(3)).containsExactly(0L, 0L, 0L).inOrder()
		assertThat(usage.transmitted.recent(3)).containsExactly(0L, 0L, 0L).inOrder()
	}

	@Test
	fun `real traffic is still plotted, capped at what crossed a real interface`() {
		// A download alongside build IPC: the UID moved 3000 bytes, 1200 of them off-device.
		val fixture = Fixture(rx = listOf(0L, 3_000L, 3_500L), device = listOf(0L, 1_200L, 9_000L))

		fixture.sample(3)

		// Last interval: other apps' traffic lifts the cap above the UID's own 500 bytes.
		assertThat(
			fixture.watcher
				.getUsage()
				.received
				.recent(3),
		).containsExactly(0L, 1_200L, 500L).inOrder()
	}

	@Test
	fun `a counter reset records zero rather than negative traffic`() {
		// A reboot or re-based accounting makes the counter go backwards.
		val fixture = Fixture(listOf(10_000L, 10_400L, 200L, 700L))

		fixture.sample(4)
		val usage = fixture.watcher.getUsage()

		assertThat(usage.received.recent(4)).containsExactly(0L, 400L, 0L, 500L).inOrder()
		assertThat(usage.received.none { it < 0L }).isTrue()
	}

	@Test
	fun `received and transmitted are accounted separately`() {
		val fixture =
			Fixture(
				rx = listOf(0L, 1_000L),
				tx = listOf(0L, 7L),
			)

		fixture.sample(2)
		val usage = fixture.watcher.getUsage()

		assertThat(usage.received.recent(2)).containsExactly(0L, 1_000L).inOrder()
		assertThat(usage.transmitted.recent(2)).containsExactly(0L, 7L).inOrder()
	}

	@Test
	fun `the ring buffer keeps only the most recent samples`() {
		val capacity = NetworkUsageWatcher.MAX_USAGE_ENTRIES
		// Cumulative readings rising by 10 bytes each sample, for one more sample than fits.
		val readings = List(capacity + 2) { it * 10L }
		val fixture = Fixture(readings)

		fixture.sample(readings.size)
		val usage = fixture.watcher.getUsage()

		assertThat(usage.received).hasLength(capacity)
		// The baseline zero has been pushed out; every retained sample is a full 10-byte delta.
		assertThat(usage.received.toList()).containsNoneIn(listOf(-10L))
		assertThat(usage.received.last()).isEqualTo(10L)
		assertThat(usage.received.sum()).isEqualTo(10L * capacity)
	}

	@Test
	fun `an unsupported counter is detected and nothing is recorded`() {
		// TrafficStats.UNSUPPORTED is -1.
		val fixture = Fixture(listOf(-1L))

		fixture.sample(2)
		val usage = fixture.watcher.getUsage()

		assertThat(fixture.watcher.isSupported).isFalse()
		// In particular, -1 is not plotted as traffic.
		assertThat(usage.received.sum()).isEqualTo(0L)
		assertThat(usage.transmitted.sum()).isEqualTo(0L)
	}

	@Test
	fun `getUsage returns a copy, not the live buffer`() {
		val fixture = Fixture(listOf(0L, 100L, 300L))

		fixture.sample(2)
		val first = fixture.watcher.getUsage()
		val asHandedOut = first.received.copyOf()
		fixture.sample(1)

		// The array handed out earlier must not have been mutated by the later sample.
		assertThat(first.received).isEqualTo(asHandedOut)
		assertThat(fixture.watcher.getUsage().received).isNotEqualTo(asHandedOut)
	}

	@Test
	fun `stopping drops the cumulative baseline so a resume does not spike`() {
		// 1 MB transferred, then the watcher is stopped while a download keeps running.
		val fixture = Fixture(listOf(1_000_000L, 1_000_000L, 250_000_000L, 250_500_000L))
		fixture.sample(2)

		fixture.watcher.stopWatching()

		// Resume: the counter has moved by 249 MB while nothing was watching.
		fixture.sample(2)
		val usage = fixture.watcher.getUsage()

		// Kept, the baseline turns the whole gap into one interval's traffic -- the legend reads
		// hundreds of MB/s and the axis is stretched for the next minute.
		assertThat(usage.received.recent(2)).containsExactly(0L, 500_000L).inOrder()
	}

	@Test
	fun `an unsupported counter stops the watcher rather than sampling zeroes forever`() {
		val fixture = Fixture(listOf(-1L))

		fixture.sample(1)

		// Nothing more to read, so nothing more to do: the loop was repainting the charts once a
		// second with data known to be permanently unavailable.
		assertThat(fixture.watcher.isSupported).isFalse()
	}

	private companion object {
		const val TEST_UID = 10_123
		const val UNSUPPORTED =
			android.net.TrafficStats.UNSUPPORTED
				.toLong()
	}
}
