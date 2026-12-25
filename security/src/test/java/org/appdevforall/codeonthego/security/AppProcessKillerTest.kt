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
package org.appdevforall.codeonthego.security

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.security.AppProcessKiller.Kill
import org.appdevforall.codeonthego.security.AppProcessKiller.Stat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppProcessKillerTest {
	@get:Rule
	val tmp = TemporaryFolder()

	private val myUid = 10_123
	private val otherUid = 10_999
	private val myPid = 500

	private val uids = mutableMapOf<String, Int>()
	private val stats = mutableMapOf<String, Stat?>()
	private val killed = mutableListOf<Int>()
	private var nowMs = 0L
	private var sleeps = 0

	private fun proc(
		name: String,
		uid: Int,
		stat: Stat? = Stat('S', 1_000),
	) {
		File(tmp.root, name).mkdir()
		uids[name] = uid
		stats[name] = stat
	}

	private fun exit(pid: Int) {
		stats["$pid"] = Stat('Z', stats["$pid"]?.startTime ?: 0)
	}

	private fun killOthers(
		spared: (File) -> Boolean = { false },
		unnamed: (File) -> Boolean = { false },
		onSleep: () -> Unit = {},
		keepGoing: () -> Boolean = { true },
		onKill: (Int) -> Kill = { pid ->
			exit(pid)
			Kill.SENT
		},
	) = AppProcessKiller.killOthers(
		procDir = tmp.root,
		myUid = myUid,
		myPid = myPid,
		uidOf = { uids[it.name] },
		statOf = { stats[it.name] },
		kill = {
			killed += it
			onKill(it)
		},
		nowMs = { nowMs },
		sleepMs = {
			nowMs += it
			sleeps++
			onSleep()
		},
		spared = spared,
		unnamed = unnamed,
		keepGoing = keepGoing,
	)

	@Test
	fun `the disguise's process and the wiper's are spared, and a spare check that fails spares nothing`() {
		proc("100", myUid)
		proc("200", myUid)
		proc("300", myUid)

		killOthers(spared = { dir ->
			when (dir.name) {
				"100" -> true
				"200" -> error("cmdline unreadable")
				else -> false
			}
		})

		assertThat(killed).containsExactly(200, 300)
	}

	@Test
	fun `a disguise that takes its name between the two reads of it is spared`() {
		proc("100", myUid)
		// The first read finds the birth name, every later one the disguise's.
		var reads = 0

		killOthers(spared = { reads++ > 0 }, unnamed = { reads++ == 0 })

		assertThat(killed).isEmpty()
	}

	@Test
	fun `the processes spared are the disguise's and the wiper's, by name`() {
		val pkg = "org.appdevforall.codeonthego"

		assertThat(DisguiseProcess.runsApart("$pkg:disguise", pkg)).isTrue()
		assertThat(DisguiseProcess.runsApart("$pkg:wiper", pkg)).isTrue()
		assertThat(DisguiseProcess.runsApart(pkg, pkg)).isFalse()
		assertThat(DisguiseProcess.runsApart("$pkg:gradle", pkg)).isFalse()
		assertThat(DisguiseProcess.runsApart(null, pkg)).isFalse()
	}

	@Test
	fun `a process still being born is not killed until it has its name, which then decides`() {
		// The game started for a wipe, and an IDE process, each for two scans under zygote's name.
		proc("100", myUid)
		proc("200", myUid)
		val unnamed = mutableSetOf("100", "200")
		val spared = mutableSetOf<String>()

		killOthers(
			spared = { it.name in spared },
			unnamed = { it.name in unnamed },
			onSleep = {
				if (sleeps == 2) {
					unnamed.clear()
					spared += "100"
				}
			},
		)

		assertThat(killed).containsExactly(200)
		assertThat(nowMs).isLessThan(2_000L)
	}

	@Test
	fun `a process born late in the wait for a stuck one gets two seconds of its own to take its name`() {
		// The IDE, stuck in a write, does not exit; the game is forked 1.99 s in and named 40 ms later.
		proc("100", myUid)
		val unnamed = mutableSetOf<String>()
		val spared = mutableSetOf<String>()

		killOthers(
			spared = { it.name in spared },
			unnamed = { it.name in unnamed },
			onSleep = {
				when (nowMs) {
					1_990L -> {
						proc("200", myUid)
						unnamed += "200"
					}

					2_030L -> {
						unnamed.clear()
						spared += "200"
					}
				}
			},
			onKill = { Kill.SENT },
		)

		assertThat(killed).containsExactly(100)
	}

	@Test
	fun `a pid used again is a new process, with two seconds of its own to take its name`() {
		// The IDE does not exit, and 300, born at 1.9 s, keeps the call going: pid 200, named at once, is used
		// again at 2.1 s by the game, named 40 ms later.
		proc("100", myUid)
		proc("200", myUid)
		val unnamed = mutableSetOf("200")
		val spared = mutableSetOf<String>()

		killOthers(
			spared = { it.name in spared },
			unnamed = { it.name in unnamed },
			onSleep = {
				when (nowMs) {
					10L -> {
						unnamed -= "200"
						spared += "200"
					}

					1_900L -> {
						proc("300", myUid)
						unnamed += "300"
					}

					2_100L -> {
						stats["200"] = Stat('S', 2_000)
						spared -= "200"
						unnamed += "200"
					}

					2_140L -> {
						unnamed -= "200"
						spared += "200"
					}
				}
			},
			onKill = { pid ->
				if (pid != 100) exit(pid)
				Kill.SENT
			},
		)

		assertThat(killed).containsExactly(100, 300).inOrder()
	}

	@Test
	fun `a process still unnamed after two seconds is killed, and so is one whose name cannot be told`() {
		proc("100", myUid)
		proc("200", myUid)

		killOthers(unnamed = { if (it.name == "200") error("cmdline unreadable") else true })

		assertThat(killed).containsExactly(200, 100).inOrder()
		assertThat(nowMs).isAtLeast(2_000L)
	}

	@Test
	fun `the names a process bears before its own are zygote's and the pool's`() {
		val pkg = "org.appdevforall.codeonthego"

		for (name in listOf("zygote", "zygote64", "<pre-initialized>", "usap32", "usap64")) {
			assertThat(AppProcessKiller.isBirthName(name)).isTrue()
		}
		for (name in listOf(pkg, "$pkg:disguise", "$pkg:wiper", "/data/data/$pkg/files/usr/bin/bash", "", null)) {
			assertThat(AppProcessKiller.isBirthName(name)).isFalse()
		}
	}

	@Test
	fun `kills the other processes of the app's uid, and no other`() {
		proc("$myPid", myUid)
		proc("100", myUid)
		proc("200", otherUid)
		proc("300", myUid)
		proc("self", myUid)

		assertThat(killOthers()).isEqualTo(2)
		assertThat(killed).containsExactly(100, 300)
	}

	@Test
	fun `a child started during the kill is killed in the next round`() {
		proc("100", myUid)
		killOthers(onKill = { pid ->
			if (pid == 100) proc("101", myUid)
			exit(pid)
			Kill.SENT
		})
		assertThat(killed).containsExactly(100, 101).inOrder()
	}

	@Test
	fun `the real kill knows it is not on Android here, and so kills nothing`() {
		// Run for real on a computer it would kill every process of the user's: all have this uid.
		assertThat(AppProcessKiller.onAndroid).isFalse()
	}

	@Test
	fun `stops before the next scan once told to, sparing a process started since`() {
		// The exit gesture starts the IDE while the disguise's kill of the old one still runs (F2126).
		var hidden = true
		proc("100", myUid)
		killOthers(keepGoing = { hidden }, onKill = { pid ->
			hidden = false
			proc("101", myUid)
			exit(pid)
			Kill.SENT
		})
		assertThat(killed).containsExactly(100)
	}

	@Test
	fun `kills nothing when told to stop before it starts`() {
		proc("100", myUid)
		assertThat(killOthers(keepGoing = { false })).isEqualTo(0)
		assertThat(killed).isEmpty()
	}

	@Test
	fun `a killed process still listed is not killed twice`() {
		proc("100", myUid)
		killOthers(onKill = { Kill.SENT })
		assertThat(killed).containsExactly(100)
	}

	@Test
	fun `a process gone before its owner is read is skipped`() {
		File(tmp.root, "100").mkdir()
		assertThat(killOthers()).isEqualTo(0)
	}

	@Test
	fun `a process that has already exited is not killed`() {
		proc("100", myUid, Stat('Z', 1_000))
		proc("200", myUid, Stat('X', 1_000))
		assertThat(killOthers()).isEqualTo(0)
		assertThat(killed).isEmpty()
	}

	@Test
	fun `waits for a killed process to exit before returning`() {
		proc("100", myUid)
		killOthers(
			onKill = { Kill.SENT },
			onSleep = { if (sleeps == 3) exit(100) },
		)
		assertThat(sleeps).isEqualTo(3)
		assertThat(stats["100"]!!.exited).isTrue()
	}

	@Test
	fun `a killed process whose folder is gone has exited`() {
		proc("100", myUid, stat = null)
		killOthers(
			onKill = { Kill.SENT },
			onSleep = { if (sleeps == 2) File(tmp.root, "100").delete() },
		)
		assertThat(killed).containsExactly(100)
		assertThat(sleeps).isEqualTo(2)
	}

	@Test
	fun `stops waiting after two seconds for a process that does not exit`() {
		proc("100", myUid)
		assertThat(killOthers(onKill = { Kill.SENT })).isEqualTo(1)
		assertThat(nowMs).isAtLeast(2_000L)
		assertThat(nowMs).isLessThan(2_100L)
	}

	@Test
	fun `a process gone before the kill is neither counted nor waited for`() {
		proc("100", myUid)
		assertThat(killOthers(onKill = { Kill.GONE })).isEqualTo(0)
		assertThat(sleeps).isEqualTo(0)
	}

	@Test
	fun `a failed kill is tried again in the next round`() {
		proc("100", myUid)
		var tries = 0
		val count =
			killOthers(onKill = { pid ->
				if (++tries == 1) {
					Kill.FAILED
				} else {
					exit(pid)
					Kill.SENT
				}
			})
		assertThat(count).isEqualTo(1)
		assertThat(killed).containsExactly(100, 100)
	}

	@Test
	fun `a kill that keeps failing is given up after ten rounds`() {
		proc("100", myUid)
		assertThat(killOthers(onKill = { Kill.FAILED })).isEqualTo(0)
		assertThat(killed).hasSize(10)
	}

	@Test
	fun `a failed kill does not stop the rest`() {
		proc("100", myUid)
		proc("200", myUid)
		val count =
			killOthers(onKill = { pid ->
				if (pid == 100) throw SecurityException("not allowed")
				exit(pid)
				Kill.SENT
			})
		assertThat(count).isEqualTo(1)
		assertThat(killed.filter { it == 200 }).hasSize(1)
	}

	@Test
	fun `a new process that reuses a killed pid is killed too`() {
		proc("100", myUid, Stat('S', 1_000))
		val count =
			killOthers(onKill = { pid ->
				// The first process exits and is reaped, and a new one is given its pid.
				if (killed.size == 1) stats["$pid"] = Stat('S', 2_000) else exit(pid)
				Kill.SENT
			})
		assertThat(count).isEqualTo(2)
		assertThat(killed).containsExactly(100, 100)
	}

	@Test
	fun `reads the state and start time from a stat line whose name holds spaces and parentheses`() {
		val stat =
			AppProcessKiller.parseStat(
				"1234 (a b) c)) R 1 1234 1234 0 -1 4194560 100 0 0 0 5 3 0 0 20 0 1 0 987654 1000000 50 18446744073709551615",
			)
		assertThat(stat).isEqualTo(Stat('R', 987_654))
	}
}
