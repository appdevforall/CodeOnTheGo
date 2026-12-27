package com.itsaky.androidide.plugins.util

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Runs in a child JVM for [DownloadUtilsCacheTest], so a lock is held by another process.
 *
 * - `<lockPath> <readyFile>`: lock the file, create the ready file, then sleep until killed (or 60 s).
 * - `<lockPath>`: print `HELD` if another process holds the lock, `FREE` if it could be taken.
 */
object LockHolderMain {
	@JvmStatic
	fun main(args: Array<String>) {
		FileChannel.open(File(args[0]).toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
			if (args.size == 1) {
				val lock = channel.tryLock()
				println(if (lock == null) "HELD" else "FREE")
				lock?.release()
				return
			}
			channel.lock().use {
				File(args[1]).writeText("ready")
				Thread.sleep(60_000)
			}
		}
	}
}
