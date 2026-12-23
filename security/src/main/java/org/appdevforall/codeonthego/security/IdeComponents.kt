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
 * with it. The disguise's own process keeps its components. The launcher aliases, and the
 * activities they open, are [LauncherAliasManager]'s.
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
			set(context, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
		}

	/** The components that run in the IDE's process, but for the launcher aliases and what they open. */
	internal fun of(context: Context): List<ComponentName> {
		val flags =
			PackageManager.GET_ACTIVITIES or PackageManager.GET_RECEIVERS or PackageManager.GET_SERVICES or
				PackageManager.GET_PROVIDERS or PackageManager.MATCH_DISABLED_COMPONENTS
		val info = context.packageManager.getPackageInfo(context.packageName, flags)
		val activities = info.activities.orEmpty()
		val aliasTargets = activities.mapNotNull { it.targetActivity }.toSet()
		val components: List<ComponentInfo> =
			activities.filter { it.targetActivity == null && it.name !in aliasTargets } +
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
		val components = runCatching { of(context) }.getOrDefault(emptyList())
		components.forEach { runCatching { pm.setComponentEnabledSetting(it, state, PackageManager.DONT_KILL_APP) } }
	}
}
