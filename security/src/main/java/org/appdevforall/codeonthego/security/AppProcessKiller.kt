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

import android.content.Context
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Kills every other process that runs as this app's uid: the IDE, the Gradle tooling server and its
 * daemons, the Termux shells, and whatever they started. The disguise calls it from its own process
 * ([DisguiseProcess]), so nothing of the IDE runs behind it (ADFA-40), and a wipe calls it before it
 * deletes anything and until it ends ([Wiper]), so nothing writes behind it (ADFA-6510). This process
 * is left alone.
 *
 * kill(2) lets a process signal any process of its own uid. /proc is mounted hidepid on every Android
 * the app runs on, so it lists only the processes the app may read: those of its uid that have not made
 * themselves non-dumpable. A child that has cannot be found here, and is not killed.
 *
 * The disguise's process and the wiper's are spared, besides this one ([DisguiseProcess.runsApart]): the
 * game stays on screen while the wiper runs, and a wiper loaded but not asked ends itself with the IDE.
 * A process zygote has just forked runs as the app's uid under a placeholder name ([BIRTH_NAMES]) for
 * some milliseconds before it takes its own, so it is not killed until it has its name, which then
 * decides: killed as such, the game started for a wipe died as it was born (seen on a Pixel 8a).
 */
object AppProcessKiller {
	private const val MAX_KILL_ROUNDS = 10

	// A SIGKILLed process can still finish the system call it is in, such as a write on slow storage.
	// Waiting for it to exit closes that window; the cap keeps a process stuck in the kernel from
	// holding up its caller.
	private const val EXIT_WAIT_MS = 2_000L
	private const val POLL_MS = 10L

	/** The names a new process bears before its own: zygote's, or the zygote pool's ("usap"). */
	private val BIRTH_NAMES = setOf("zygote", "zygote64", "<pre-initialized>", "usap32", "usap64")

	/** Whether [name], read from a process's cmdline, is a placeholder it bears before its own. */
	internal fun isBirthName(name: String?): Boolean = name in BIRTH_NAMES

	/** What one kill(2) did. */
	internal enum class Kill { SENT, GONE, FAILED }

	/** The fields of /proc/<pid>/stat this needs: the state letter and the start time in clock ticks. */
	internal data class Stat(
		val state: Char,
		val startTime: Long,
	) {
		/** Z (zombie) and X (dead) have exited: they cannot write, and a signal does nothing to them. */
		val exited: Boolean get() = state == 'Z' || state == 'X'
	}

	/**
	 * Whether this runs on Android's own runtime. On a computer, in a test, every process of the user's
	 * has the same uid, and [killOthers] would kill them all.
	 */
	internal val onAndroid: Boolean get() = System.getProperty("java.vm.name") == "Dalvik"

	/**
	 * Does nothing but on Android ([onAndroid]).
	 *
	 * @param keepGoing asked before each scan; false stops at once. The exit gesture can start the IDE
	 *   while a kill still runs, and that new process must live.
	 * @return how many processes SIGKILL reached.
	 */
	fun killOthers(
		context: Context,
		keepGoing: () -> Boolean = { true },
	): Int {
		if (!onAndroid) return 0
		return killOthers(
			procDir = File("/proc"),
			myUid = Process.myUid(),
			myPid = Process.myPid(),
			uidOf = { dir -> runCatching { Os.stat(dir.path).st_uid }.getOrNull() },
			// An app's process is named in its cmdline. One that cannot be read is not spared.
			spared = { dir -> DisguiseProcess.runsApart(nameOf(dir), context.packageName) },
			unnamed = { dir -> isBirthName(nameOf(dir)) },
			statOf = { dir -> runCatching { parseStat(File(dir, "stat").readText()) }.getOrNull() },
			// Os.kill, not Process.killProcess: that logs "Sending signal. PID: <pid> SIG: 9" for each kill,
			// which would tell whoever reads logcat that the disguise had engaged.
			kill = { pid ->
				try {
					Os.kill(pid, OsConstants.SIGKILL)
					Kill.SENT
				} catch (e: ErrnoException) {
					if (e.errno == OsConstants.ESRCH) Kill.GONE else Kill.FAILED
				}
			},
			nowMs = { System.nanoTime() / 1_000_000 },
			sleepMs = { Thread.sleep(it) },
			keepGoing = keepGoing,
		)
	}

	/** The process name in [dir]'s cmdline, or null if it cannot be read. */
	private fun nameOf(dir: File): String? = runCatching { File(dir, "cmdline").readText().substringBefore('\u0000') }.getOrNull()

	/**
	 * Kills each running process in [procDir] owned by [myUid], except [myPid] and the [spared], then waits
	 * up to [EXIT_WAIT_MS] for every process it killed to exit. One still [unnamed] is not killed until it
	 * has its name, or until [EXIT_WAIT_MS] has passed with none since it was first seen: a process born
	 * late in the wait for a stuck one gets the same time as one born at the start.
	 *
	 * Each scan also catches what the last one missed: a child a shell started between the scan and the
	 * kill, a process whose kill failed (tried again, up to [MAX_KILL_ROUNDS] rounds), and a new process
	 * that took the pid of one already killed (a different start time). A killed process stays in
	 * [procDir] until it is reaped, so it is not killed twice.
	 */
	internal fun killOthers(
		procDir: File,
		myUid: Int,
		myPid: Int,
		uidOf: (File) -> Int?,
		statOf: (File) -> Stat?,
		kill: (Int) -> Kill,
		nowMs: () -> Long,
		sleepMs: (Long) -> Unit,
		spared: (File) -> Boolean = { false },
		unnamed: (File) -> Boolean = { false },
		keepGoing: () -> Boolean = { true },
	): Int {
		// pid -> start time when it was killed; null when its stat could not be read.
		val killed = mutableMapOf<Int, Long?>()
		// (pid, start time) -> when it was first seen still unnamed: a pid used again is another process.
		val unnamedSince = mutableMapOf<Pair<Int, Long?>, Long>()
		var sent = 0
		val deadline = nowMs() + EXIT_WAIT_MS
		var rounds = 0
		while (true) {
			if (!keepGoing()) return sent
			val now = nowMs()
			// One unnamed for longer, or whose name cannot be told, is killed with the rest.
			val running =
				scan(procDir, myUid, myPid, uidOf, statOf, spared) { dir, stat ->
					runCatching { unnamed(dir) }.getOrDefault(false) &&
						now - unnamedSince.getOrPut(dir.name.toInt() to stat?.startTime) { now } < EXIT_WAIT_MS
				}
			val fresh = running.filter { (pid, stat, born) -> !born && (pid !in killed || isNewProcess(killed[pid], stat)) }
			if (fresh.isNotEmpty() && rounds < MAX_KILL_ROUNDS) {
				rounds++
				var failed = false
				for ((pid, stat) in fresh) {
					// GONE: it exited before the kill, so there is nothing to kill or wait for.
					val result = runCatching { kill(pid) }.getOrDefault(Kill.FAILED)
					if (result == Kill.SENT) {
						killed[pid] = stat?.startTime
						sent++
					}
					if (result == Kill.FAILED) failed = true
				}
				// Give a failed kill a moment before the next round tries it again.
				if (failed) sleepMs(POLL_MS)
				continue
			}
			val born = running.any { it.born }
			val waiting = born || running.any { (pid, stat) -> pid in killed && !isNewProcess(killed[pid], stat) }
			// Past the deadline only a process still being born is waited for: its own time is not up.
			if (!waiting || (nowMs() >= deadline && !born)) return sent
			sleepMs(POLL_MS)
		}
	}

	/** A process [scan] found: its pid, its stat, and whether it is still [unnamed][killOthers]. */
	private data class Running(
		val pid: Int,
		val stat: Stat?,
		val born: Boolean,
	)

	/** The pids in [procDir] owned by [myUid], except [myPid], the [spared] and those that have exited, with their stat. */
	private fun scan(
		procDir: File,
		myUid: Int,
		myPid: Int,
		uidOf: (File) -> Int?,
		statOf: (File) -> Stat?,
		spared: (File) -> Boolean,
		unnamed: (File, Stat?) -> Boolean,
	): List<Running> =
		procDir.listFiles().orEmpty().mapNotNull { dir ->
			val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
			if (pid == myPid || uidOf(dir) != myUid) return@mapNotNull null
			// An unreadable stat says nothing about the process: kill it anyway.
			val stat = statOf(dir)
			// Each reads the name again. Unnamed first: a process takes its own name once, after its birth
			// name, so one that does so between the two reads is still spared, not killed as neither.
			val young = unnamed(dir, stat)
			if (runCatching { spared(dir) }.getOrDefault(false)) return@mapNotNull null
			if (stat?.exited == true) null else Running(pid, stat, young)
		}

	/** Whether [stat] belongs to a process started after the one killed with [killedStartTime]. */
	private fun isNewProcess(
		killedStartTime: Long?,
		stat: Stat?,
	): Boolean = killedStartTime != null && stat != null && stat.startTime != killedStartTime

	/** Parses /proc/<pid>/stat: "pid (comm) state ppid ...", with the start time the 22nd field. */
	internal fun parseStat(text: String): Stat {
		// comm may hold spaces and ')', so the fields start after the last ')'.
		val fields = text.substring(text.lastIndexOf(')') + 2).trim().split(' ')
		return Stat(fields[0].single(), fields[19].toLong())
	}
}
