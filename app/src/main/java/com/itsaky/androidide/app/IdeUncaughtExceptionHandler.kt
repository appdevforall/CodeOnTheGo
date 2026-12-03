package com.itsaky.androidide.app

import java.lang.Thread.UncaughtExceptionHandler

/**
 * The default uncaught-exception handler that [IDEApplication] installs.
 *
 * It is a named class (not a lambda or function reference) so that [isIdeHandler] can recognise
 * it by class name. A class-name check is needed because, under Robolectric, each SDK sandbox
 * loads its own copy of [IDEApplication] and of this class, while the JVM-wide default handler is
 * shared, so an `is` check fails across sandboxes.
 */
internal class IdeUncaughtExceptionHandler(
	private val delegate: (Thread, Throwable) -> Unit,
) : UncaughtExceptionHandler {
	override fun uncaughtException(
		thread: Thread,
		exception: Throwable,
	) = delegate(thread, exception)

	companion object {
		/**
		 * Installs a new IDE handler as the default one and returns the handler it replaced, or
		 * null if that was itself an IDE handler (never keep one as the "previous" handler, or a
		 * crash is passed around until StackOverflowError, ADFA-7339).
		 */
		fun install(delegate: (Thread, Throwable) -> Unit): UncaughtExceptionHandler? {
			val previous = Thread.getDefaultUncaughtExceptionHandler()
			Thread.setDefaultUncaughtExceptionHandler(IdeUncaughtExceptionHandler(delegate))
			return previous?.takeUnless(::isIdeHandler)
		}

		/**
		 * Whether [handler] is an IDE handler, possibly one loaded by a different class loader.
		 */
		fun isIdeHandler(handler: UncaughtExceptionHandler?): Boolean =
			handler != null && handler.javaClass.name == IdeUncaughtExceptionHandler::class.java.name
	}
}
