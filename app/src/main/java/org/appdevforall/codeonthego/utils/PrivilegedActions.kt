package org.appdevforall.codeonthego.utils

import android.content.ComponentName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import rikka.shizuku.Shizuku

/**
 * @author Akash Yadav
 */
object PrivilegedActions {
	private val logger = LoggerFactory.getLogger(PrivilegedActions::class.java)

	/**
	 * Launch an application with privileged Shizuku APIs.
	 * @return Whether the launch was successful.
	 */
	suspend fun launchApp(
		component: ComponentName,
		action: String,
		categories: Set<String>,
		forceStop: Boolean = false,
		skipAnimation: Boolean = false,
	): Boolean {
		try {
			// @formatter:off
			val launchCmd = mutableListOf(
				"/system/bin/am",
				"start",

				// component name (e.g. com.itsaky.example/com.itsaky.example.MainActivity)
				"-n", component.flattenToString(),

				// action (e.g. android.intent.action.MAIN)
				"-a", action,
			)
			// @formatter:on

			categories.forEach { category ->
				// category (e.g. android.intent.category.LAUNCHER)
				launchCmd.add("-c")
				launchCmd.add(category)
			}

			if (skipAnimation) {
				launchCmd.add("--activity-no-animation")
			}

			if (forceStop) {
				launchCmd.add("-S")
			}

			logger.debug("Launching app with command: {}", launchCmd.joinToString(" "))

			// TODO: Maybe use a UserService to handle this? Or maybe add custom APIs to Shizuku?
			@Suppress("DEPRECATION")
			val process =
				Shizuku.newProcess(
					launchCmd.toTypedArray(),
					null,
					null,
				)

			val exitCode = withContext(Dispatchers.IO) { process.waitFor() }
			logger.debug("Launch process exited with exit code {}", exitCode)
			return exitCode == 0
		} catch (e: Throwable) {
			logger.error(
				"Failed to launch component={} action={} category={} forceStop={}",
				component.flattenToString(),
				action,
				categories.joinToString(separator = ","),
				forceStop,
				e,
			)

			return false
		}
	}
}
