package org.appdevforall.codeonthego.lsp.java.debug

import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.ThreadGroupReference
import com.sun.jdi.ThreadReference
import com.sun.jdi.VirtualMachine

/** A debugged app that counts suspends as the VM does (threadControl.c in oj-libjdwp). */
internal class FakeApp {
	class AppThread(
		app: FakeApp,
		id: Long,
	) {
		var suspends = 0
		var inMethod = false
		val ref =
			fake<ThreadReference>(
				"uniqueID" to { id },
				"threadGroup" to { fake<ThreadGroupReference>() },
				"suspendCount" to { synchronized(app) { suspends } },
				"suspend" to { synchronized(app) { suspends++ } },
				"resume" to { synchronized(app) { if (suspends > 0) suspends-- } },
			)
	}

	val threads = List(3) { AppThread(this, it + 1L) }

	/** The VM has a count for the whole app too. A new thread starts with that count. */
	private var suspendsOfApp = 0

	/** Runs right after each resume of the whole app. */
	var afterResume: () -> Unit = {}

	val vm =
		fake<VirtualMachine>(
			"allThreads" to { threads.map { it.ref } },
			"suspend" to { suspendAll() },
			"resume" to {
				synchronized(this) {
					threads.forEach { if (it.suspends > 0) it.suspends-- }
					if (suspendsOfApp > 0) suspendsOfApp--
				}
				afterResume()
			},
		)

	/** The counts of the threads, and last the one of the whole app. */
	@Synchronized
	fun suspends() = threads.map { it.suspends } + suspendsOfApp

	/** The app reaches a breakpoint in [thread], if that thread runs. The debugger hears of it later. */
	@Synchronized
	fun hit(thread: AppThread): Boolean = (thread.suspends == 0).also { if (it) suspendAll() }

	/** Whether a stop holds a thread in the middle of a method. */
	@Synchronized
	fun holdsMethod() = threads.any { it.inMethod && it.suspends > 0 }

	/** The VM starts a method for the debugger in [thread], which must be stopped. */
	@Synchronized
	fun begin(thread: AppThread) {
		if (thread.suspends == 0) throw IncompatibleThreadStateException()
		thread.suspends--
		thread.inMethod = true
	}

	/** The method in [thread] ends, if nothing holds the thread. The VM stops the thread again. */
	@Synchronized
	fun tryEnd(thread: AppThread): Boolean {
		if (thread.suspends > 0) return false
		thread.inMethod = false
		thread.suspends++
		return true
	}

	@Synchronized
	private fun suspendAll() {
		threads.forEach { it.suspends++ }
		suspendsOfApp++
	}
}
