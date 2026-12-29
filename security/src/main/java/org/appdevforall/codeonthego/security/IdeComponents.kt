/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.security

import android.content.ComponentName
import android.content.Context
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager

/**
 * Switches off, while the disguise is up, every component of the app's that runs in the IDE's
 * process, so that nothing can start that process again: no broadcast (a restart's BOOT_COMPLETED),
 * no file picker listing the IDE's storage under the app's real name, no other app opening a file
 * with it, no explicit start of the activity the real icon opens. The disguise's own process keeps its
 * components, the activity the disguise's icon opens among them. The launcher aliases are
 * [LauncherAliasManager]'s.
 */
object IdeComponents {
	/**
	 * Switches the IDE's components off, unless [stillHidden] says the user has left the disguise by
	 * now: the exit switches them on under the same lock, and a late switch-off must not undo it.
	 */
	fun switchOff(
		context: Context,
		stillHidden: () -> Boolean,
	) = synchronized(this) {
		if (stillHidden()) set(context, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
	}

	/**
	 * Gives the IDE's components back the state their manifest declares. Nothing else sets theirs at
	 * run time but WorkManager, which switches its job service on again whenever it starts.
	 */
	fun switchOn(context: Context) =
		synchronized(this) {
			// The activity the real icon opens, named here too: should the list of components fail to load,
			// the icon still opens the IDE.
			runCatching {
				context.packageManager.setComponentEnabledSetting(
					launcher(context),
					PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
					PackageManager.DONT_KILL_APP,
				)
			}
			set(context, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
		}

	/** The activity the real icon's alias opens, in the app module; a test there checks it. */
	const val LAUNCHER_ACTIVITY = "org.appdevforall.codeonthego.activities.LauncherActivity"

	/** The activity the real icon opens. A test replaces it. */
	internal var launcher: (Context) -> ComponentName = { ComponentName(it.packageName, LAUNCHER_ACTIVITY) }

	/** The components [set] switches. A test replaces it. */
	internal var components: (Context) -> List<ComponentName> = ::of

	/** The components that run in the IDE's process, but for the launcher aliases. */
	internal fun of(context: Context): List<ComponentName> {
		val flags =
			PackageManager.GET_ACTIVITIES or PackageManager.GET_RECEIVERS or PackageManager.GET_SERVICES or
				PackageManager.GET_PROVIDERS or PackageManager.MATCH_DISABLED_COMPONENTS
		val info = context.packageManager.getPackageInfo(context.packageName, flags)
		val components: List<ComponentInfo> =
			info.activities.orEmpty().filter { it.targetActivity == null } +
				info.receivers.orEmpty() + info.services.orEmpty() + info.providers.orEmpty()
		return components
			.filterNot { DisguiseProcess.runsApart(it.processName, context.packageName) }
			.map { ComponentName(context.packageName, it.name) }
	}

	// One failing component must not keep the others on.
	private fun set(
		context: Context,
		state: Int,
	) {
		val pm = context.packageManager
		val components = runCatching { components(context) }.getOrDefault(emptyList())
		components.forEach { runCatching { pm.setComponentEnabledSetting(it, state, PackageManager.DONT_KILL_APP) } }
	}
}
