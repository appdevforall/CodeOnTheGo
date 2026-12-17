package org.appdevforall.codeonthego.app

import android.content.Context
import android.os.Build
import org.slf4j.LoggerFactory

/**
 * Samsung's clipboard manager, `com.samsung.android.content.clipboard.SemClipboardManager`, is one
 * instance per process: its `getInstance(Context)` creates it with the first caller's context and
 * keeps it in the static `sInstance` (read from a Galaxy J7's Android 9 framework). Samsung's text
 * fields fetch it through `getSystemService("semclipboard")`, so the first screen with one, the main
 * menu, stayed in memory after it closed: LeakCanary's `SemClipboardManager.sInstance` -> `mContext`
 * -> `MainActivity`, about 0.55 MB (ADFA-7464). Fetching it from the Application first, before any
 * activity exists, makes the shared instance hold the Application instead.
 *
 * Safe in Direct Boot: the J7's constructor only builds lists, a Handler and listener objects and
 * looks up the Knox persona service; it reads no storage. The main menu's text fields would fetch
 * the same instance on the main thread anyway, so this moves that cost earlier rather than adding it.
 */
internal object SamsungClipboardLeakFix {
	private const val SEM_CLIPBOARD_SERVICE = "semclipboard"
	private val logger = LoggerFactory.getLogger(SamsungClipboardLeakFix::class.java)

	/** Whether Samsung's clipboard manager now exists; does nothing on other makers' phones. */
	fun apply(
		context: Context,
		manufacturer: String = Build.MANUFACTURER,
	): Boolean {
		if (!manufacturer.equals("samsung", ignoreCase = true)) return false
		return try {
			context.getSystemService(SEM_CLIPBOARD_SERVICE) != null
		} catch (err: Exception) {
			// The fix is optional: without it the main menu leaks as before.
			logger.warn("Could not create Samsung's clipboard manager early", err)
			false
		} catch (err: LinkageError) {
			// A trimmed Samsung ROM can lack a class the constructor needs (for example a Knox
			// persona class), which throws NoClassDefFoundError; that must not crash startup.
			logger.warn("Could not create Samsung's clipboard manager early", err)
			false
		}
	}
}
