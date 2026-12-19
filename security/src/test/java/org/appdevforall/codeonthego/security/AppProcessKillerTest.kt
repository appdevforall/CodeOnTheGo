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
	private val killed = mutableListOf<Int>()

	private fun proc(
		name: String,
		uid: Int,
	) {
		File(tmp.root, name).mkdir()
		uids[name] = uid
	}

	private fun killOthers(onKill: (Int) -> Unit = {}) =
		AppProcessKiller.killOthers(
			procDir = tmp.root,
			myUid = myUid,
			myPid = myPid,
			uidOf = { uids[it.name] },
			kill = {
				killed += it
				onKill(it)
			},
		)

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
		killOthers { pid -> if (pid == 100) proc("101", myUid) }
		assertThat(killed).containsExactly(100, 101).inOrder()
	}

	@Test
	fun `a killed process still listed is not killed twice`() {
		proc("100", myUid)
		killOthers()
		assertThat(killed).containsExactly(100)
	}

	@Test
	fun `a process gone before its owner is read is skipped`() {
		File(tmp.root, "100").mkdir()
		assertThat(killOthers()).isEqualTo(0)
	}

	@Test
	fun `a failed kill does not stop the rest`() {
		proc("100", myUid)
		proc("200", myUid)
		val count =
			AppProcessKiller.killOthers(tmp.root, myUid, myPid, { uids[it.name] }) { pid ->
				killed += pid
				if (pid == 100) throw SecurityException("not allowed")
			}
		assertThat(count).isEqualTo(1)
		assertThat(killed).containsExactly(100, 200)
	}
}
