package org.appdevforall.codeonthego.debug

/**
 * Whether Android treats an app as the debug app, from three public Global settings (ADFA-7162, D8).
 * Only the debug app is spared Android's "not responding" timers while paused at a breakpoint.
 */
enum class DebugAppState {
	/** Developer options are off, so "Select debug app" cannot be reached. */
	DEVELOPER_OPTIONS_OFF,

	/** Another app, or none, is the debug app. */
	NOT_SELECTED,

	/** As [NOT_SELECTED], but Android does not say whether Developer options are on. */
	NOT_SELECTED_OPTIONS_UNKNOWN,

	/** The app is selected, but "Wait for debugger" would hold it before the runtime attaches. */
	WAIT_FOR_DEBUGGER_ON,

	/** The app is the debug app. */
	SELECTED,
	;

	companion object {
		/**
		 * [developerOptions] is null when Android does not say whether they are on, [debugApp] is
		 * `DEBUG_APP`, [waitForDebugger] is `WAIT_FOR_DEBUGGER`, and [packageName] is the installed
		 * variant's application id, suffix included.
		 */
		fun of(
			developerOptions: Boolean?,
			debugApp: String?,
			waitForDebugger: Int,
			packageName: String,
		): DebugAppState =
			when {
				developerOptions == false -> DEVELOPER_OPTIONS_OFF
				debugApp != packageName -> if (developerOptions == null) NOT_SELECTED_OPTIONS_UNKNOWN else NOT_SELECTED
				waitForDebugger != 0 -> WAIT_FOR_DEBUGGER_ON
				else -> SELECTED
			}

		/**
		 * Whether Developer options are on, null when Android does not say. [enabled] is
		 * `DEVELOPMENT_SETTINGS_ENABLED` read with default 0 (absent on a fresh phone). Android 17 gives
		 * every app a 0, also while they are on; `DEBUG_APP` and `WAIT_FOR_DEBUGGER` are not hidden.
		 */
		fun developerOptions(
			enabled: Int,
			sdk: Int,
		): Boolean? =
			when {
				enabled == 1 -> true
				sdk >= ANDROID_17 -> null
				else -> false
			}

		private const val ANDROID_17 = 37
	}
}

/** Makers whose phones run ColorOS, which closes an app paused about 15 s before its first screen. */
fun isColorOs(manufacturer: String): Boolean =
	manufacturer.equals("OPPO", ignoreCase = true) ||
		manufacturer.equals("OnePlus", ignoreCase = true) ||
		manufacturer.equals("realme", ignoreCase = true)
