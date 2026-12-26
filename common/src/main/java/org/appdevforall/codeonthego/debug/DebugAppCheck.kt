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

	/** The app is selected, but "Wait for debugger" would hold it before the runtime attaches. */
	WAIT_FOR_DEBUGGER_ON,

	/** The app is the debug app. */
	SELECTED,
	;

	companion object {
		/**
		 * [developmentSettingsEnabled] is `DEVELOPMENT_SETTINGS_ENABLED` read with default 0 (absent on a
		 * fresh phone), [debugApp] is `DEBUG_APP`, [waitForDebugger] is `WAIT_FOR_DEBUGGER`, and
		 * [packageName] is the installed variant's application id, suffix included.
		 */
		fun of(
			developmentSettingsEnabled: Int,
			debugApp: String?,
			waitForDebugger: Int,
			packageName: String,
		): DebugAppState =
			when {
				developmentSettingsEnabled != 1 -> DEVELOPER_OPTIONS_OFF
				debugApp != packageName -> NOT_SELECTED
				waitForDebugger != 0 -> WAIT_FOR_DEBUGGER_ON
				else -> SELECTED
			}
	}
}

/** Makers whose phones run ColorOS, which closes an app paused about 15 s before its first screen. */
fun isColorOs(manufacturer: String): Boolean =
	manufacturer.equals("OPPO", ignoreCase = true) ||
		manufacturer.equals("OnePlus", ignoreCase = true) ||
		manufacturer.equals("realme", ignoreCase = true)
