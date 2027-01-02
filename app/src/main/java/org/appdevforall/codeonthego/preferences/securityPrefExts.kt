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
import android.content.Intent
import android.content.pm.ShortcutManager
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BulletSpan
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.appdevforall.codeonthego.app.CredentialProtectedApplicationLoader
import org.appdevforall.codeonthego.app.OutsideDeletes
import org.appdevforall.codeonthego.app.TelemetryOff
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.DisguiseLink
import org.appdevforall.codeonthego.security.GestureDetectorHelper
import org.appdevforall.codeonthego.security.HidePracticeActivity
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.security.WipePracticeActivity
import org.appdevforall.codeonthego.security.WiperLink
import kotlinx.parcelize.Parcelize
import org.appdevforall.codeonthego.idetooltips.TooltipTag.PREFS_SECURITY
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.viewmodel.RunningClones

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
		addPreference(InstantWipe())
		addPreference(PinnedShortcuts())
	}
}

/**
 * The warnings, under a heading that names both features they apply to: right below the last switch, they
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
 * Says to close a popup menu or list before either gesture: a popup has no `Window` to hook, so the watcher
 * never sees touches on it. Dialogs are hooked (ADFA-7657); see security/README.md for the exceptions. Bold
 * and red, so it is not read past.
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

/** Says that a screen reader can take the taps and the circle: one turned on after arming gets no warning of its own. */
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
 * its own, and Android lets one app uninstall another only once the user confirms. Also that the app
 * stays, as the game. One bullet per line of the summary.
 */
@Parcelize
class BuiltAppsNotice(
	override val key: String = "idepref_security_builtApps",
	override val title: Int = R.string.idepref_security_builtApps_title,
	override val summary: Int? = R.string.idepref_security_builtApps_summary,
) : SimplePreference() {
	override fun onCreatePreference(context: Context): Preference =
		object : Preference(context) {
			override fun onBindViewHolder(holder: PreferenceViewHolder) {
				super.onBindViewHolder(holder)
				val text = holder.findViewById(android.R.id.summary) as? TextView ?: return
				// The standard row cuts a summary at 10 lines, which this one passes at twice the font size.
				text.maxLines = Int.MAX_VALUE
				text.text = bulleted(text.text, text)
			}
		}.apply { isSelectable = false }
}

/** Each line of [lines] as a bullet in [view]'s text color; a line that wraps stays indented under its bullet. */
internal fun bulleted(
	lines: CharSequence,
	view: TextView,
): CharSequence {
	val dp = view.resources.displayMetrics.density
	val out = SpannableStringBuilder()
	lines.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
		if (out.isNotEmpty()) out.append('\n')
		val start = out.length
		out.append(line)
		out.setSpan(
			BulletSpan((8 * dp).toInt(), view.currentTextColor, (3 * dp).toInt()),
			start,
			out.length,
			Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
		)
	}
	return out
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
						setArmed(context, true)
					}.show()
				return false
			}
		}
		setArmed(context, newValue as Boolean? ?: SecurityPreferences.instantHideEnabled)
		return true
	}

	private fun setArmed(
		context: Context,
		on: Boolean,
	) {
		SecurityPreferences.instantHideEnabled = on
		DisguiseLink.update(context)
		if (on) TelemetryOff.apply()
		// Every window with a controller now, not just this Settings one: on a large screen another IDE
		// window can stay resumed beside it, and would otherwise get FLAG_SECURE and its triggers only on
		// its next resume. Also clears both at once when the user turns it back off.
		InstantHide.armedChanged()
		if (on) {
			// Offer a safe rehearsal of the eyes-free hide and exit gestures (nothing is hidden there).
			context.startActivity(Intent(context, HidePracticeActivity::class.java))
		}
	}
}

@Parcelize
class InstantWipe(
	override val key: String = SecurityPreferences.INSTANT_WIPE,
	override val title: Int = R.string.idepref_security_instantWipe_title,
	override val summary: Int? = R.string.idepref_security_instantWipe_summary,
) : SwitchPreference() {

	override fun onCreatePreference(context: Context): Preference {
		val pref = wholeSummarySwitch(context)
		pref.isChecked = SecurityPreferences.instantWipeEnabled
		// An offer the screen lost before it was answered comes back.
		OutsideProjectsOffer.showIfPending(context) { practice(context) }
		return pref
	}

	// A safe rehearsal of the irreversible gesture (nothing is wiped there).
	private fun practice(context: Context) = context.startActivity(Intent(context, WipePracticeActivity::class.java))

	override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
		val switch = preference as? androidx.preference.SwitchPreference
		if (newValue != true) {
			// Disarming is immediate and needs no confirmation. What a delete outside the projects folder
			// left is the user's again.
			SecurityPreferences.instantWipeEnabled = false
			OutsideDeletes.clear(preference.context)
			WiperLink.unbind(preference.context)
			DisguiseLink.update(preference.context)
			return true
		}
		// A project open where a wipe would leave it would stay open.
		OutsideProjectsOffer.openProjectOutside()?.let { open ->
			flashError(preference.context.getString(R.string.instant_wipe_close_project_first, open.name, projectsRoot().name))
			return false
		}
		// Arming is destructive and has no per-trigger confirmation, so gate it behind an explicit,
		// non-dismissable warning. Reject the toggle now; only the dialog's positive button actually
		// arms and re-checks the switch.
		val context = preference.context
		// A screen reader takes the circle, the only way to wipe. Said first in the same warning, not in a
		// dialog before it.
		val message =
			listOfNotNull(
				R.string.idepref_security_screenReader_summary
					.takeIf { GestureDetectorHelper.isTouchExplorationOn(context) }
					?.let(context::getString),
				context.getString(R.string.instant_wipe_arm_message, context.getString(R.string.app_name)),
				pinnedShortcutsWarning(context),
			).joinToString("\n\n")
		MaterialAlertDialogBuilder(context)
			.setTitle(R.string.instant_wipe_arm_title)
			.setMessage(message)
			.setCancelable(false)
			.setNegativeButton(android.R.string.cancel) { _, _ -> switch?.isChecked = false }
			.setPositiveButton(R.string.instant_wipe_arm_confirm) { _, _ ->
				SecurityPreferences.instantWipeEnabled = true
				switch?.isChecked = true
				WiperLink.bind(preference.context)
				DisguiseLink.update(preference.context)
				// A clone where a wipe would leave it stops, and its work goes.
				StoppedClonesNotice.show(preference.context, RunningClones.stopOutside(projectsRoot()))
				TelemetryOff.apply()
				CredentialProtectedApplicationLoader.eraseCrashLog()
				OutsideProjectsOffer.show(preference.context) { practice(preference.context) }
			}
			.show()
		return false
	}
}

/**
 * Says how many of this app's launcher shortcuts are pinned to the home screen, which Instant Hide and
 * Instant Wipe can grey out but not remove (ADFA-7375). Shown only when there are some; the summary is
 * read each time the screen opens, so a shortcut pinned after arming still shows here.
 */
@Parcelize
class PinnedShortcuts(
	override val key: String = "idepref_security_pinned_shortcuts",
	override val title: Int = R.string.idepref_security_pinnedShortcuts_title,
) : SimplePreference() {
	override fun onCreateView(context: Context): Preference {
		val pref = super.onCreateView(context)
		val warning = pinnedShortcutsWarning(context)
		pref.summary = warning
		pref.isVisible = warning != null
		pref.isSelectable = false
		return pref
	}
}

/**
 * The warning about pinned shortcuts, or null when none is pinned. "At least": the count is of
 * shortcuts, and a launcher can pin one shortcut more than once.
 */
internal fun pinnedShortcutsWarning(context: Context): String? {
	val count =
		runCatching { context.getSystemService(ShortcutManager::class.java)?.pinnedShortcuts?.size ?: 0 }
			.getOrDefault(0)
	if (count == 0) return null
	return context.resources.getQuantityString(
		R.plurals.idepref_security_pinnedShortcuts_summary,
		count,
		count,
		context.getString(R.string.app_name),
	)
}
