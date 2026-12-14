package org.appdevforall.codeonthego.plugins.manager.services

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Kills a [Process] together with every descendant, found by walking `/proc/<pid>/stat`.
 * [Process.destroy] signals only the direct child, so `sh -c "build.sh; other"` would leave
 * build.sh running.
 *
 * Each process is identified by its pid and start time, and both are re-read just before it is
 * signalled, so a pid the kernel has reused is left alone. The re-read and the `kill` are not
 * atomic: a pid freed and reused in between could still be hit. Signals go through the `kill`
 * binary, which needs no API level and works on Android and the JVM alike.
 *
 * The pid comes from [Process.pid], or the `pid` field of the platform's implementation class. If
 * neither is reachable, only the direct child is signalled.
 */
internal object ProcessTree {
	private const val SIGTERM = 15
	private const val SIGKILL = 9
	private const val POLL_MS = 50L
	private const val KILL_COMMAND_TIMEOUT_MS = 2_000L

	internal data class Proc(
		val pid: Long,
		val startTime: Long,
	)

	/**
	 * Sends SIGTERM to the tree, waits up to [graceMs] for all of it to exit, then sends SIGKILL to
	 * what is left, including anything the survivors started meanwhile. A [graceMs] of 0 skips
	 * straight to SIGKILL.
	 */
	fun kill(
		process: Process,
		graceMs: Long,
	) {
		val root = pidOf(process)?.let { stat(it) }
		// Snapshot while the root is alive: once it dies its children are reparented and the
		// ppid link to them is gone.
		val tree = root?.let { listOf(it) + descendants(it.pid) }.orEmpty()

		if (graceMs > 0) {
			signal(tree, SIGTERM)
			process.destroy()
			val deadline = System.currentTimeMillis() + graceMs
			while (System.currentTimeMillis() < deadline && (process.isAlive || tree.any(::isAlive))) {
				Thread.sleep(POLL_MS)
			}
		}

		val survivors = tree.filter(::isAlive)
		signal(survivors + survivors.flatMap { descendants(it.pid) }, SIGKILL)
		process.destroyForcibly()
		process.waitFor(KILL_COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
	}

	fun pidOf(process: Process): Long? =
		runCatching { Process::class.java.getMethod("pid").invoke(process) as Long }.getOrNull()
			?: generateSequence<Class<*>>(process.javaClass) { it.superclass }
				.firstNotNullOfOrNull { cls ->
					runCatching {
						val field = cls.getDeclaredField("pid").apply { isAccessible = true }
						(field.get(process) as Number).toLong()
					}.getOrNull()
				}

	/** All live descendants of [pid], parents before children. */
	fun descendants(pid: Long): List<Proc> {
		val byParent =
			File("/proc")
				.listFiles()
				.orEmpty()
				.mapNotNull { it.name.toLongOrNull() }
				.mapNotNull { p -> readStat(p)?.let { p to it } }
				.filter { (_, s) -> s.state != 'Z' && s.state != 'X' }
				.groupBy({ (_, s) -> s.ppid }, { (p, s) -> Proc(p, s.startTime) })
		val result = mutableListOf<Proc>()
		val queue = ArrayDeque(byParent[pid].orEmpty())
		while (queue.isNotEmpty()) {
			val proc = queue.removeFirst()
			if (result.any { it.pid == proc.pid }) continue
			result += proc
			queue += byParent[proc.pid].orEmpty()
		}
		return result
	}

	fun isAlive(proc: Proc): Boolean {
		val stat = readStat(proc.pid) ?: return false
		return stat.startTime == proc.startTime && stat.state != 'Z' && stat.state != 'X'
	}

	private fun stat(pid: Long): Proc? = readStat(pid)?.let { Proc(pid, it.startTime) }

	private fun signal(
		procs: List<Proc>,
		signal: Int,
	) {
		val pids = procs.filter(::isAlive).map { it.pid.toString() }.distinct()
		if (pids.isEmpty()) return
		runCatching {
			ProcessBuilder(listOf("kill", "-$signal") + pids)
				.redirectErrorStream(true)
				.start()
				.waitFor(KILL_COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
		}
	}

	private class Stat(
		val state: Char,
		val ppid: Long,
		val startTime: Long,
	)

	// Fields after "pid (comm) ": state ppid pgrp ... with starttime the 20th; comm may hold spaces or ')'.
	private fun readStat(pid: Long): Stat? =
		runCatching {
			val text = File("/proc/$pid/stat").readText()
			val fields = text.substring(text.lastIndexOf(')') + 2).trim().split(' ')
			Stat(fields[0].single(), fields[1].toLong(), fields[19].toLong())
		}.getOrNull()
}
