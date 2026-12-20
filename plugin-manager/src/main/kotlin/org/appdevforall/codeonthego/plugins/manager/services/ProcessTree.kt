package org.appdevforall.codeonthego.plugins.manager.services

import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Kills a [Process] together with every descendant, found by walking `/proc/<pid>/stat`.
 * [Process.destroy] signals only the direct child, so `sh -c "build.sh; other"` would leave
 * build.sh running.
 *
 * Each process is identified by its pid and start time. The root's are recorded by [rootOf] right
 * after it starts, and every process's are re-read just before it is signalled, so a pid the kernel
 * has reused is left alone. The re-read and the signal are not atomic: a pid freed and reused in
 * between could still be hit.
 *
 * The root pid comes from [Process.pid], the `pid=N` in [Process.toString] (Android prints
 * `Process[pid=N, ...]`), or the implementation's `pid` field. If none works, a warning is logged
 * and only the direct child is signalled.
 */
internal object ProcessTree {
	private val log = LoggerFactory.getLogger(ProcessTree::class.java)

	private const val SIGTERM = 15
	private const val SIGKILL = 9
	private const val POLL_MS = 50L
	private const val KILL_COMMAND_TIMEOUT_MS = 2_000L
	private const val REAP_WAIT_MS = 50L
	private const val MAX_WALKS = 3
	private val PID_IN_TO_STRING = Regex("pid=(\\d+)")

	internal data class Proc(
		val pid: Long,
		val startTime: Long,
	)

	fun interface Signaller {
		fun send(
			pids: List<Long>,
			signal: Int,
		)
	}

	/** ART reports itself as Dalvik; there no child process is needed to send a signal. */
	private val defaultSignaller: Signaller =
		if (System.getProperty("java.vm.name") == "Dalvik") AndroidSignaller else KillBinarySignaller

	/**
	 * Identifies [process] while it is known to be ours: call right after it starts. Null if it has
	 * already exited or its pid cannot be found.
	 */
	fun rootOf(process: Process): Proc? {
		val pid = pidOf(process)
		if (pid == null) {
			log.warn("No pid for {}: a timeout or cancel will kill only the direct child, not its descendants", process)
			return null
		}
		val stat = readStat(pid)
		if (stat == null) {
			if (process.isAlive) {
				log.warn("Cannot read /proc/{}/stat: a timeout or cancel will kill only the direct child, not its descendants", pid)
			}
			return null
		}
		// Until the JVM reaps the process its pid cannot be reused, so a live process means the stat was its own.
		return Proc(pid, stat.startTime).takeIf { process.isAlive }
	}

	/**
	 * [root], the root of [process], and its descendants, parents before children; empty if [root] is
	 * null.
	 *
	 * Linux reparents a process's children when it exits, not when it is reaped, so only a snapshot
	 * taken while the root still runs reaches them; take it as soon as the command is to be stopped.
	 * The root is read again after the walk: if another process now holds its pid, the children seen
	 * may be that process's, and the snapshot is dropped. If the root's stat cannot be read, there is
	 * no start time to compare, and the children are kept only if [process] was alive when the walk
	 * began: until the JVM reaps it, its pid cannot be reused, so the walk found the root's own
	 * children. A root reaped before the walk may have passed its pid to another process, whose
	 * children the walk found, so then only the root is kept. After the walk, the children are dropped
	 * if another process may now hold the pid: they are kept while [process] is still alive
	 * ([stillAlive]), or once it is reaped if `/proc/<pid>` is now absent or hidden from us
	 * ([procExists], which opens no file, so EMFILE does not hide it). Otherwise only the root is kept.
	 *
	 * Two gaps remain, both needing the pid to be reused within microseconds. [Process.isAlive] can
	 * still be true just after the JVM reaped the root (see [stillAlive]), so a root reaped right
	 * before the walk can pass as alive; and a pid reaped and reused while the walk runs goes
	 * unnoticed if the new holder has exited again by the re-read. In both, the walk may find another
	 * process's children, and [kill] would signal them. Checking with [stillAlive] before the walk
	 * would close the first, but it waits [REAP_WAIT_MS] on every running root, and a root that exits
	 * in that wait takes its children out of the walk's reach: the likelier failure.
	 */
	fun snapshot(
		root: Proc?,
		process: Process,
	): List<Proc> {
		root ?: return emptyList()
		val aliveAtWalk = process.isAlive
		val descendants = stableDescendants(root.pid)
		val now = readStat(root.pid)
		// procExists before stillAlive: it is cheap, and stillAlive can wait REAP_WAIT_MS.
		return when {
			now != null -> if (now.startTime == root.startTime) listOf(root) + descendants else emptyList()
			aliveAtWalk && (!procExists(root.pid) || stillAlive(process)) -> listOf(root) + descendants
			else -> listOf(root)
		}
	}

	/**
	 * Stops [tree], a [snapshot] of [root]: SIGTERM, up to [graceMs] for all of it to exit, then
	 * SIGKILL to what is left, including anything the survivors started meanwhile. A [graceMs] of 0
	 * skips straight to SIGKILL.
	 *
	 * Returns whether the root was still running when it was about to be signalled. If it was not, the
	 * command exited on its own and its own result stands; the descendants in [tree] are stopped all
	 * the same. Those are only the ones still attached when [snapshot] walked /proc: a root that exited
	 * before the walk had already passed its children to another parent. The check and the signal
	 * are not atomic, so a root that exits in between counts as stopped. Once the JVM has reaped the
	 * root its pid may belong to someone else, so the check compares start times, and only the root's
	 * own [Process] is signalled when its pid is unknown.
	 *
	 * The tree is stopped by signals alone, so the caller can read stdout and stderr to their end,
	 * including what a TERM handler prints. [Process.destroy] would also close our end of those pipes,
	 * on Android and the JVM alike, so it is used only when there is no pid to signal, or as a last
	 * resort if the root outlives SIGKILL. If the root's stat cannot be read while [process] is
	 * still alive, the root counts as running and is stopped through [Process.destroy], and through
	 * [Process.destroyForcibly] for SIGKILL. That holds whether the read fails at the start or only
	 * when a signal is about to be sent. "Alive" here is [stillAlive]: a root the JVM reports exited
	 * within [REAP_WAIT_MS] is left alone, as its pid may already be someone else's. The wait narrows
	 * that window but cannot close it: a reaper thread stalled for longer between reaping the root and
	 * marking it exited leaves [Process.destroy] to signal the pid, as it would anyway.
	 */
	fun kill(
		process: Process,
		root: Proc?,
		tree: List<Proc>,
		graceMs: Long,
		signaller: Signaller = defaultSignaller,
	): Boolean {
		// An unreadable /proc (EMFILE, a parse error) says nothing about the root; only a stat it can
		// read, or the JVM having reaped it, says the root has exited. Then [Process] is all there is.
		val rootStat = root?.let { readStat(it.pid) }
		val rootRunning =
			when {
				root == null -> process.isAlive
				rootStat != null -> rootStat.startTime == root.startTime && rootStat.isRunning
				else -> stillAlive(process)
			}
		val destroyRoot = rootRunning && rootStat == null

		// Until the JVM reaps the root its pid cannot be reused, so an unreadable root that is still
		// alive is ours: stop it through [Process], as the signal skipped it.
		fun missed(unreadable: List<Proc>) = destroyRoot || (rootRunning && root in unreadable && stillAlive(process))

		if (graceMs > 0) {
			if (missed(signal(signaller, tree, SIGTERM))) process.destroy()
			// nanoTime, not the wall clock: a clock change must not stretch or cut the grace.
			val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs)
			while (System.nanoTime() - deadline < 0 && ((rootRunning && process.isAlive) || tree.any(::isAlive))) {
				sleepQuietly(POLL_MS)
			}
		}

		val survivors = tree.filter(::isAlive)
		val byParent = childrenByParent()
		// The whole tree, not just the survivors, so a root whose stat fails now is reported as unreadable.
		if (missed(signal(signaller, tree + survivors.flatMap { walk(byParent, it.pid) }, SIGKILL))) process.destroyForcibly()
		if (rootRunning && !waitQuietly(process)) {
			log.warn("{} outlived SIGKILL; destroying it", process)
			process.destroyForcibly()
			waitQuietly(process)
		}
		return rootRunning
	}

	/**
	 * Whether [process] is still alive after up to [REAP_WAIT_MS], for a root whose stat cannot be read.
	 * The JVM reaps a child and only then marks it exited, so [Process.isAlive] can be true just after
	 * the pid was freed. Any failure counts, not only a missing /proc entry: EMFILE also surfaces as
	 * FileNotFoundException. On an interrupted thread the wait returns at once and this is
	 * [Process.isAlive] alone; callers run on a scope that is never interrupted.
	 */
	private fun stillAlive(process: Process): Boolean =
		process.isAlive &&
			!runCatching { process.waitFor(REAP_WAIT_MS, TimeUnit.MILLISECONDS) }
				.onFailure { if (it is InterruptedException) Thread.currentThread().interrupt() }
				.getOrDefault(false)

	private fun waitQuietly(process: Process): Boolean =
		runCatching { process.waitFor(KILL_COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
			.onFailure { if (it is InterruptedException) Thread.currentThread().interrupt() }
			.getOrDefault(false)

	fun pidOf(process: Process): Long? =
		runCatching { Process::class.java.getMethod("pid").invoke(process) as Long }.getOrNull()
			?: PID_IN_TO_STRING
				.find(process.toString())
				?.groupValues
				?.get(1)
				?.toLongOrNull()
			?: generateSequence<Class<*>>(process.javaClass) { it.superclass }
				.firstNotNullOfOrNull { cls ->
					runCatching {
						val field = cls.getDeclaredField("pid").apply { isAccessible = true }
						(field.get(process) as Number).toLong()
					}.getOrNull()
				}

	/** All live descendants of [pid], parents before children. */
	fun descendants(pid: Long): List<Proc> = walk(childrenByParent(), pid)

	// A child forked while /proc was being listed can be missed; walk until the tree stops changing.
	private fun stableDescendants(pid: Long): List<Proc> {
		var result = descendants(pid)
		repeat(MAX_WALKS - 1) {
			val again = descendants(pid)
			if (again.map { it.pid }.toSet() == result.map { it.pid }.toSet()) return again
			result = again
		}
		return result
	}

	private fun childrenByParent(): Map<Long, List<Proc>> =
		File("/proc")
			.listFiles()
			.orEmpty()
			.mapNotNull { it.name.toLongOrNull() }
			.mapNotNull { p -> readStat(p)?.let { p to it } }
			.filter { (_, s) -> s.isRunning }
			.groupBy({ (_, s) -> s.ppid }, { (p, s) -> Proc(p, s.startTime) })

	private fun walk(
		byParent: Map<Long, List<Proc>>,
		pid: Long,
	): List<Proc> {
		val result = mutableListOf<Proc>()
		val seen = mutableSetOf(pid)
		val queue = ArrayDeque(byParent[pid].orEmpty())
		while (queue.isNotEmpty()) {
			val proc = queue.removeFirst()
			if (!seen.add(proc.pid)) continue
			result += proc
			queue += byParent[proc.pid].orEmpty()
		}
		return result
	}

	fun isAlive(proc: Proc): Boolean {
		val stat = readStat(proc.pid) ?: return false
		return stat.startTime == proc.startTime && stat.isRunning
	}

	/** Sends [signal] to those of [procs] that still run, and returns those whose stat could not be read. */
	private fun signal(
		signaller: Signaller,
		procs: List<Proc>,
		signal: Int,
	): List<Proc> {
		val unreadable = mutableListOf<Proc>()
		val pids =
			procs
				.filter { proc ->
					val stat = readStat(proc.pid)
					if (stat == null) unreadable += proc
					stat != null && stat.startTime == proc.startTime && stat.isRunning
				}.map { it.pid }
				.distinct()
		if (pids.isNotEmpty()) signaller.send(pids, signal)
		return unreadable
	}

	private fun sleepQuietly(ms: Long) {
		try {
			Thread.sleep(ms)
		} catch (_: InterruptedException) {
			// Finish the escalation; whoever interrupted will see the flag.
			Thread.currentThread().interrupt()
		}
	}

	private object AndroidSignaller : Signaller {
		override fun send(
			pids: List<Long>,
			signal: Int,
		) {
			pids.forEach { android.os.Process.sendSignal(it.toInt(), signal) }
		}
	}

	/** For the JVM, where the unit tests run. */
	private object KillBinarySignaller : Signaller {
		override fun send(
			pids: List<Long>,
			signal: Int,
		) {
			try {
				val kill =
					ProcessBuilder(listOf("kill", "-$signal") + pids.map { it.toString() })
						.redirectErrorStream(true)
						.start()
				kill.outputStream.close()
				kill.inputStream.use { it.readBytes() }
				kill.waitFor(KILL_COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
			} catch (_: InterruptedException) {
				Thread.currentThread().interrupt()
			} catch (e: java.io.IOException) {
				log.warn("Could not run kill -{} {}", signal, pids, e)
			}
		}
	}

	private class Stat(
		val state: Char,
		val ppid: Long,
		val startTime: Long,
	) {
		val isRunning get() = state != 'Z' && state != 'X'
	}

	/** Reads `/proc/<pid>/stat`. Replaced only by tests, to make /proc fail. */
	@Volatile
	internal var statText: (Long) -> String = { File("/proc/$it/stat").readText() }

	/**
	 * Whether `/proc/<pid>` exists and is visible to us: false for any error too, such as a `/proc`
	 * mounted with hidepid. Replaced only by tests, to stand for a pid that was freed.
	 */
	@Volatile
	internal var procExists: (Long) -> Boolean = { File("/proc/$it").exists() }

	// Fields after "pid (comm) ": state ppid pgrp ... with starttime the 20th; comm may hold spaces or ')'.
	private fun readStat(pid: Long): Stat? =
		runCatching {
			val text = statText(pid)
			val fields = text.substring(text.lastIndexOf(')') + 2).trim().split(' ')
			Stat(fields[0].single(), fields[1].toLong(), fields[19].toLong())
		}.getOrNull()
}
