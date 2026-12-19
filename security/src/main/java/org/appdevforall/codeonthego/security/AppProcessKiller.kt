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

import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Kills every other process that runs as this app's uid (ADFA-6510): the Gradle tooling server and its
 * daemons, the Termux shells, and whatever they started. Instant Wipe calls it before it deletes
 * anything, so none of them can write a file back into a target the wipe has passed. This process is
 * left alone.
 *
 * kill(2) lets a process signal any process of its own uid. /proc is mounted hidepid on every Android
 * the app runs on, so it lists only the processes the app may read: those of its uid that have not made
 * themselves non-dumpable. A child that has cannot be found here, and is not killed.
 */
object AppProcessKiller {
	private const val MAX_ROUNDS = 10

	/** @return how many processes SIGKILL reached. */
	fun killOthers(): Int =
		killOthers(
			procDir = File("/proc"),
			myUid = Process.myUid(),
			myPid = Process.myPid(),
			uidOf = { dir -> runCatching { Os.stat(dir.path).st_uid }.getOrNull() },
			// Os.kill, not Process.killProcess: that logs "Sending signal. PID: <pid> SIG: 9" for each kill,
			// and a real wipe logs nothing. Os.kill also throws when the process is gone, so it is not counted.
			kill = { pid -> Os.kill(pid, OsConstants.SIGKILL) },
		)

	/**
	 * Kills each process in [procDir] owned by [myUid], except [myPid]. A shell can start a child between
	 * the scan and the kill, so it scans again, up to [MAX_ROUNDS] times, until a scan finds no process it
	 * has not tried. A killed process stays in [procDir] until it is reaped, so it is not tried twice.
	 */
	internal fun killOthers(
		procDir: File,
		myUid: Int,
		myPid: Int,
		uidOf: (File) -> Int?,
		kill: (Int) -> Unit,
	): Int {
		val tried = mutableSetOf<Int>()
		var sent = 0
		repeat(MAX_ROUNDS) {
			val found =
				procDir.listFiles().orEmpty().mapNotNull { dir ->
					dir.name.toIntOrNull()?.takeIf { pid -> pid != myPid && pid !in tried && uidOf(dir) == myUid }
				}
			if (found.isEmpty()) return sent
			for (pid in found) {
				tried += pid
				if (runCatching { kill(pid) }.isSuccess) sent++
			}
		}
		return sent
	}
}
