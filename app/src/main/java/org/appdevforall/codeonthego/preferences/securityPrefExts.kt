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
import android.graphics.Typeface
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.appdevforall.codeonthego.app.TelemetryOff
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.GestureDetectorHelper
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
		addPreference(SecurityWarnings())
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
	}
}

/**
 * The warnings, under a heading that names the feature they apply to: right below the last switch, they
 * read as that switch's alone.
 */
@Parcelize
class SecurityWarnings(
	override val key: String = "idepref_security_warnings",
	override val title: Int = R.string.idepref_security_warnings_group,
	override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {
	init {
		addPreference(DialogsWarning())
		addPreference(ScreenReaderWarning())
		addPreference(StoppedAppNotice())
		addPreference(BuiltAppsNotice())
		addPreference(ProjectsFolderNotice())
	}
}

/**
 * Says to close a dialog or menu before the gesture: each is a window of its own and takes the touches, so
 * the watcher on the screen below never sees them. Bold and red, so it is not read past.
 */
@Parcelize
class DialogsWarning(
	override val key: String = "idepref_security_dialogs",
	override val title: Int = R.string.idepref_security_dialogs_title,
	override val summary: Int? = R.string.idepref_security_dialogs_summary,
) : SimplePreference() {
	override fun onCreatePreference(context: Context): Preference =
		object : Preference(context) {
			override fun onBindViewHolder(holder: PreferenceViewHolder) {
				super.onBindViewHolder(holder)
				for (id in listOf(android.R.id.title, android.R.id.summary)) {
					val text = holder.findViewById(id) as? TextView ?: continue
					text.setTextColor(ContextCompat.getColor(text.context, R.color.security_warning))
					text.setTypeface(text.typeface, Typeface.BOLD)
					text.maxLines = Int.MAX_VALUE
				}
			}
		}.apply { isSelectable = false }
}

/** A row of text that shows all of its summary, for the reason [wholeSummarySwitch] does, and is not a button. */
private fun wholeSummaryNotice(context: Context): Preference =
	object : Preference(context) {
		override fun onBindViewHolder(holder: PreferenceViewHolder) {
			super.onBindViewHolder(holder)
			(holder.findViewById(android.R.id.summary) as? TextView)?.maxLines = Int.MAX_VALUE
		}
	}.apply { isSelectable = false }

/** Says that a screen reader can take the gestures: one turned on after arming gets no warning of its own. */
@Parcelize
class ScreenReaderWarning(
	override val key: String = "idepref_security_screenReader",
	override val title: Int = R.string.idepref_security_screenReader_title,
	override val summary: Int? = R.string.idepref_security_screenReader_summary,
) : SimplePreference() {
	override fun onCreatePreference(context: Context): Preference = wholeSummaryNotice(context)
}

/** Says that the screen-off trigger needs the app running, which Android decides once the user has left it. */
@Parcelize
class StoppedAppNotice(
	override val key: String = "idepref_security_stoppedApp",
	override val title: Int = R.string.idepref_security_stoppedApp_title,
	override val summary: Int? = R.string.idepref_security_stoppedApp_summary,
) : SimplePreference() {
	override fun onCreatePreference(context: Context): Preference = wholeSummaryNotice(context)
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

/** Says the projects folder keeps its name in shared storage, where any Files app shows it while hidden. */
@Parcelize
class ProjectsFolderNotice(
	override val key: String = "idepref_security_projectsFolder",
	override val title: Int = R.string.idepref_security_projectsFolder_title,
	override val summary: Int? = R.string.idepref_security_projectsFolder_summary,
) : SimplePreference() {
	override fun onCreatePreference(context: Context): Preference = super.onCreatePreference(context).apply { isSelectable = false }
}

/**
 * A switch that shows all of its summary. The standard row stops at ten lines, and at a large font size
 * a security switch's summary runs near that, with the feature's limits at its end.
 */
private fun wholeSummarySwitch(context: Context): androidx.preference.SwitchPreference =
	object : androidx.preference.SwitchPreference(context) {
		override fun onBindViewHolder(holder: PreferenceViewHolder) {
			super.onBindViewHolder(holder)
			(holder.findViewById(android.R.id.summary) as? TextView)?.maxLines = Int.MAX_VALUE
		}
	}

@Parcelize
class InstantHide(
	override val key: String = SecurityPreferences.INSTANT_HIDE,
	override val title: Int = R.string.idepref_security_instantHide_title,
	override val summary: Int? = R.string.idepref_security_instantHide_summary,
) : SwitchPreference() {

	override fun onCreatePreference(context: Context): Preference {
		val pref = wholeSummarySwitch(context)
		pref.isChecked = SecurityPreferences.instantHideEnabled
		return pref
	}

	override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
		val context = preference.context
		if (newValue == true) {
			// The three-finger exit is the game's only one: arming without it could lock the user out.
			if (!GestureDetectorHelper.canReportThreeFingers(context)) {
				MaterialAlertDialogBuilder(context)
					.setTitle(R.string.instant_hide_no_three_fingers_title)
					.setMessage(R.string.instant_hide_no_three_fingers_message)
					.setPositiveButton(android.R.string.ok, null)
					.show()
				return false
			}
			if (GestureDetectorHelper.isTouchExplorationOn(context)) {
				MaterialAlertDialogBuilder(context)
					.setTitle(R.string.instant_hide_screen_reader_title)
					.setMessage(R.string.idepref_security_screenReader_summary)
					.setNegativeButton(android.R.string.cancel, null)
					.setPositiveButton(R.string.instant_hide_turn_on_anyway) { _, _ ->
						(preference as? androidx.preference.SwitchPreference)?.isChecked = true
						setArmed(true)
					}.show()
				return false
			}
		}
		setArmed(newValue as Boolean? ?: SecurityPreferences.instantHideEnabled)
		return true
	}

	private fun setArmed(on: Boolean) {
		SecurityPreferences.instantHideEnabled = on
		if (on) TelemetryOff.apply()
		// Every window with a controller now, not just this Settings one: on a large screen another IDE
		// window can stay resumed beside it, and would otherwise get FLAG_SECURE and its triggers only on
		// its next resume. Also clears both at once when the user turns it back off.
		InstantHide.armedChanged()
	}
}
