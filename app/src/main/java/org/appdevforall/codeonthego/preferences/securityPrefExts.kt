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

package org.appdevforall.codeonthego.preferences

import android.content.Context
import androidx.preference.Preference
import org.appdevforall.codeonthego.app.TelemetryOff
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.InstantHide
import kotlinx.parcelize.Parcelize
import org.appdevforall.codeonthego.idetooltips.TooltipTag.PREFS_SECURITY
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences

@Parcelize
class SecurityPreferencesScreen(
	override val key: String = "idepref_security",
	override val title: Int = R.string.idepref_security_title,
	override val summary: Int? = R.string.idepref_security_summary,
	override val children: List<IPreference> = mutableListOf(),
	override val tooltipTag: String = PREFS_SECURITY,
) : IPreferenceScreen() {

	init {
		addPreference(EmergencyHidingConfig())
	}
}

@Parcelize
class EmergencyHidingConfig(
	override val key: String = "idepref_security_emergency",
	override val title: Int = R.string.idepref_security_emergency_group,
	override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

	init {
		addPreference(InstantHide())
		addPreference(BuiltAppsNotice())
	}
}

/**
 * Says that the apps the user built and installed stay in view, and to uninstall them: each is an app of
 * its own, and Android lets one app uninstall another only once the user confirms.
 */
@Parcelize
class BuiltAppsNotice(
	override val key: String = "idepref_security_builtApps",
	override val title: Int = R.string.idepref_security_builtApps_title,
	override val summary: Int? = R.string.idepref_security_builtApps_summary,
) : SimplePreference() {
	override fun onCreatePreference(context: Context): Preference = super.onCreatePreference(context).apply { isSelectable = false }
}

@Parcelize
class InstantHide(
	override val key: String = SecurityPreferences.INSTANT_HIDE,
	override val title: Int = R.string.idepref_security_instantHide_title,
	override val summary: Int? = R.string.idepref_security_instantHide_summary,
) : SwitchPreference() {

	override fun onCreatePreference(context: Context): Preference {
		val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
		pref.isChecked = SecurityPreferences.instantHideEnabled
		return pref
	}

	override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
		SecurityPreferences.instantHideEnabled =
			newValue as Boolean? ?: SecurityPreferences.instantHideEnabled
		if (newValue == true) TelemetryOff.apply()
		// Apply the FLAG_SECURE policy to every window with a controller now, not just this Settings
		// one: on a large screen another IDE window can stay resumed beside it, and applyScreenSecurity()
		// otherwise only runs on a window's next onResume, leaving a gap right after arming. Also clears
		// the flag at once when the user turns it back off.
		InstantHide.applyScreenSecurity()
		return true
	}
}
