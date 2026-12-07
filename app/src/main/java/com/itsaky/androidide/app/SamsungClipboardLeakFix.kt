package com.itsaky.androidide.app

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
 */
internal object SamsungClipboardLeakFix {
	private const val SEM_CLIPBOARD_SERVICE = "semclipboard"
	private val log = LoggerFactory.getLogger(SamsungClipboardLeakFix::class.java)

	/** Whether Samsung's clipboard manager now exists; does nothing on other makers' phones. */
	fun apply(
		context: Context,
		manufacturer: String = Build.MANUFACTURER,
	): Boolean {
		if (!manufacturer.equals("samsung", ignoreCase = true)) return false
		return try {
			context.getSystemService(SEM_CLIPBOARD_SERVICE) != null
		} catch (err: RuntimeException) {
			// The fix is optional: without it the main menu leaks as before.
			log.warn("Could not create Samsung's clipboard manager early", err)
			false
		}
	}
}
