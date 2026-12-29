package org.appdevforall.sqlitedebugger

import android.util.AtomicFile
import android.util.Log
import org.appdevforall.sqlitedebugger.engine.Breakpoint
import org.appdevforall.sqlitedebugger.mcp.BreakpointJson
import java.io.File
import java.io.FileNotFoundException

/** The app's breakpoints, kept for its next process (ADFA-7872). There is no file without a breakpoint. */
internal class BreakpointFile(
	private val file: File,
) {
	private val atomic = AtomicFile(file)

	/** Never throws. A file that cannot be read is moved aside, or the next [save] would overwrite it. */
	fun load(): List<Breakpoint> =
		try {
			BreakpointJson.decodeList(atomic.readFully().toString(Charsets.UTF_8))
		} catch (e: FileNotFoundException) {
			emptyList()
		} catch (e: Exception) {
			val aside = File(file.path + ".bad")
			val moved = file.renameTo(aside)
			Log.w("SqliteDebugger", "the saved SQL breakpoints cannot be read" + if (moved) "; moved to $aside" else "", e)
			emptyList()
		}

	/** @throws java.io.IOException if it cannot be written; the file is then as it was. */
	fun save(breakpoints: List<Breakpoint>) {
		if (breakpoints.isEmpty()) {
			atomic.delete()
			return
		}
		val stream = atomic.startWrite()
		try {
			stream.write(BreakpointJson.encodeList(breakpoints).toByteArray())
		} catch (e: Exception) {
			atomic.failWrite(stream)
			throw e
		}
		atomic.finishWrite(stream)
	}

	companion object {
		const val NAME = "sqlite-debugger-breakpoints.json"
	}
}
