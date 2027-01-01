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
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BulletSpan
import android.widget.Button
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.text.HtmlCompat
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
import org.appdevforall.codeonthego.security.PhoneGestures
import org.appdevforall.codeonthego.security.PhoneGesturesActivity
import org.appdevforall.codeonthego.security.StealthIconActivity
import org.appdevforall.codeonthego.security.WipePracticeActivity
import org.appdevforall.codeonthego.security.WiperLink
import kotlinx.parcelize.Parcelize
import org.appdevforall.codeonthego.idetooltips.TooltipTag.PREFS_SECURITY
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.activities.projectsRoot
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.viewmodel.RunningClones
import org.appdevforall.codeonthego.R as AppR

@Parcelize
class SecurityPreferencesScreen(
	override val key: String = "idepref_security",
	override val title: Int = R.string.idepref_security_title,
	override val summary: Int? = R.string.idepref_security_summary,
	override val children: List<IPreference> = mutableListOf(),
	override val tooltipTag: String = PREFS_SECURITY,
) : IPreferenceScreen() {

	init {
		// A screen restored after the app was killed brings its children: adding them again shows each row twice,
		// and a finished rehearsal turns only one of the two switches on.
		if (children.isEmpty()) {
			addPreference(EmergencyHidingConfig())
			addPreference(SecurityWarnings())
		}
	}
}

@Parcelize
class EmergencyHidingConfig(
	override val key: String = "idepref_security_emergency",
	override val title: Int = R.string.idepref_security_emergency_group,
	override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

	init {
		if (children.isEmpty()) {
			addPreference(InstantHide())
			addPreference(InstantWipe())
			addPreference(PinnedShortcuts())
		}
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
		if (children.isEmpty()) {
			addPreference(PhoneGesturesNotice(1))
			addPreference(DialogsWarning(2))
			addPreference(ScreenReaderWarning(3))
			addPreference(StoppedAppNotice(4))
			addPreference(BuiltAppsNotice(5))
			addPreference(ProjectsFolderNotice(6))
		}
	}
}

/** A warning below the heading. Its number shows that each one stands alone. */
abstract class NumberedWarning : SimplePreference() {
	abstract val number: Int

	override fun onCreateView(context: Context): Preference =
		super.onCreateView(context).also { row ->
			row.title = context.getString(R.string.idepref_security_warning_numbered, number, row.title)
		}
}

/**
 * Says to close a popup menu or list before either gesture: a popup has no `Window` to hook, so the watcher
 * never sees touches on it. Dialogs are hooked (ADFA-7657); see security/README.md for the exceptions.
 */
@Parcelize
class DialogsWarning(
	override val number: Int,
	override val key: String = "idepref_security_dialogs",
	override val title: Int = R.string.idepref_security_dialogs_title,
	override val summary: Int? = R.string.idepref_security_dialogs_summary,
) : NumberedWarning() {
	override fun onCreatePreference(context: Context): Preference = redNotice(context)
}

/**
 * Says what this phone's own three-finger gestures do to Instant Hide, as far as the app knows about this phone,
 * and opens the pages that test the phone and show how to turn them off: a tap on the row or its button does.
 * Red unless the last test found no problem.
 */
@Parcelize
class PhoneGesturesNotice(
	override val number: Int,
	override val key: String = "idepref_security_phoneGestures",
	override val title: Int = R.string.phone_gestures_title,
) : NumberedWarning() {
	override fun onCreatePreference(context: Context): Preference = PhoneGesturesRow(context).apply { update() }

	override fun onPreferenceClick(preference: Preference): Boolean {
		preference.context.startActivity(Intent(preference.context, PhoneGesturesActivity::class.java))
		return true
	}
}

private class PhoneGesturesRow(
	context: Context,
) : Preference(context) {
	private var status = PhoneGestures.Status.UNKNOWN

	init {
		layoutResource = AppR.layout.preference_phone_gestures
	}

	// Told again each time Settings comes back: the rehearsal or the check may have found out more.
	private val onResume = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) update() }

	override fun onAttached() {
		super.onAttached()
		activityOf(context)?.lifecycle?.addObserver(onResume)
	}

	override fun onDetached() {
		activityOf(context)?.lifecycle?.removeObserver(onResume)
		super.onDetached()
	}

	fun update() {
		status = PhoneGestures.status(context)
		summary =
			when (status) {
				PhoneGestures.Status.TAKES -> context.getString(R.string.phone_gestures_row_takes)
				PhoneGestures.Status.MAY_TAKE ->
					context.getString(R.string.phone_gestures_row_may, PhoneGestures.Maker.ofThisPhone()?.label.orEmpty())
				PhoneGestures.Status.LEAVES -> context.getString(R.string.phone_gestures_row_leaves)
				PhoneGestures.Status.UNKNOWN -> context.getString(R.string.phone_gestures_row_unknown)
			}
	}

	override fun onBindViewHolder(holder: PreferenceViewHolder) {
		super.onBindViewHolder(holder)
		if (status != PhoneGestures.Status.LEAVES) showRed(holder)
		(holder.findViewById(AppR.id.open_phone_gestures) as? Button)?.apply {
			setText(
				when (status) {
					PhoneGestures.Status.TAKES -> R.string.phone_gestures_row_open_steps
					PhoneGestures.Status.MAY_TAKE, PhoneGestures.Status.UNKNOWN -> R.string.phone_gestures_row_open_test
					PhoneGestures.Status.LEAVES -> R.string.phone_gestures_row_open_again
				},
			)
			setOnClickListener { holder.itemView.performClick() }
		}
	}
}

/** A row of bold red text, so it is not read past; not a button. */
private fun redNotice(context: Context): Preference =
	object : Preference(context) {
		override fun onBindViewHolder(holder: PreferenceViewHolder) {
			super.onBindViewHolder(holder)
			showRed(holder)
		}
	}.apply { isSelectable = false }

/** Styles the text and not its view: the list uses the view again, also for a row that is red no longer. */
private fun showRed(holder: PreferenceViewHolder) {
	for (id in listOf(android.R.id.title, android.R.id.summary)) {
		val view = holder.findViewById(id) as? TextView ?: continue
		view.maxLines = Int.MAX_VALUE
		view.text =
			buildSpannedString {
				color(ContextCompat.getColor(view.context, R.color.security_warning)) { bold { append(view.text) } }
			}
	}
}

/** A row of text that shows all of [summary] with its styles, for the reason [SecuritySwitch] does, and is not a button. */
private fun wholeSummaryNotice(
	context: Context,
	@StringRes summary: Int,
): Preference =
	object : Preference(context) {
		override fun onBindViewHolder(holder: PreferenceViewHolder) {
			super.onBindViewHolder(holder)
			showWholeSummary(holder, summary)
		}
	}.apply { isSelectable = false }

/**
 * Shows [summary] in the row with every line, its bold and italics, and a bullet for each line that starts
 * with "- ", and returns that text. The standard row stops at ten lines, and [BasePreference] sets a summary
 * as plain text.
 */
private fun showWholeSummary(
	holder: PreferenceViewHolder,
	@StringRes summary: Int,
): CharSequence? {
	val view = holder.findViewById(android.R.id.summary) as? TextView ?: return null
	view.maxLines = Int.MAX_VALUE
	return bulleted(styledText(view.context, summary), view).also { view.text = it }
}

/** The string [text] with its escaped b and i tags as bold and italics. */
private fun styledText(
	context: Context,
	@StringRes text: Int,
): CharSequence = HtmlCompat.fromHtml(context.getString(text).replace("\n", "<br>"), HtmlCompat.FROM_HTML_MODE_COMPACT)

/** Says that a screen reader can take the taps and the circle: one turned on after arming gets no warning of its own. */
@Parcelize
class ScreenReaderWarning(
	override val number: Int,
	override val key: String = "idepref_security_screenReader",
	override val title: Int = R.string.idepref_security_screenReader_title,
	override val summary: Int? = R.string.idepref_security_screenReader_summary,
) : NumberedWarning() {
	override fun onCreatePreference(context: Context): Preference =
		wholeSummaryNotice(context, R.string.idepref_security_screenReader_summary)
}

/** Says that the screen-off trigger needs the app running, which Android decides once the user has left it. */
@Parcelize
class StoppedAppNotice(
	override val number: Int,
	override val key: String = "idepref_security_stoppedApp",
	override val title: Int = R.string.idepref_security_stoppedApp_title,
	override val summary: Int? = R.string.idepref_security_stoppedApp_summary,
) : NumberedWarning() {
	override fun onCreatePreference(context: Context): Preference =
		wholeSummaryNotice(context, R.string.idepref_security_stoppedApp_summary)
}

/**
 * Says that the apps the user built and installed stay in view, and to uninstall them: each is an app of
 * its own, and Android lets one app uninstall another only once the user confirms. Also that the app
 * stays, as the game.
 */
@Parcelize
class BuiltAppsNotice(
	override val number: Int,
	override val key: String = "idepref_security_builtApps",
	override val title: Int = R.string.idepref_security_builtApps_title,
	override val summary: Int? = R.string.idepref_security_builtApps_summary,
) : NumberedWarning() {
	override fun onCreatePreference(context: Context): Preference =
		wholeSummaryNotice(context, R.string.idepref_security_builtApps_summary)
}

/**
 * [text], styles kept, with each line that starts with "- " as a bullet in [view]'s text color; a line that
 * wraps stays indented under its bullet.
 */
internal fun bulleted(
	text: CharSequence,
	view: TextView,
): CharSequence {
	val dp = view.resources.displayMetrics.density
	val out = SpannableStringBuilder()
	var from = 0
	while (from <= text.length) {
		val to = text.indexOf('\n', from).let { if (it < 0) text.length else it }
		// Not split(): it returns plain strings.
		val line = text.subSequence(from, to).trim()
		if (from > 0) out.append('\n')
		val start = out.length
		if (line.startsWith(BULLET)) {
			out.append(line.subSequence(BULLET.length, line.length))
			out.setSpan(
				BulletSpan((8 * dp).toInt(), view.currentTextColor, (3 * dp).toInt()),
				start,
				out.length,
				Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
			)
		} else {
			out.append(line)
		}
		from = to + 1
	}
	return out
}

private const val BULLET = "- "

/** Says the projects folder keeps its name in shared storage, where any Files app shows it while hidden. */
@Parcelize
class ProjectsFolderNotice(
	override val number: Int,
	override val key: String = "idepref_security_projectsFolder",
	override val title: Int = R.string.idepref_security_projectsFolder_title,
	override val summary: Int? = R.string.idepref_security_projectsFolder_summary,
) : NumberedWarning() {
	override fun onCreatePreference(context: Context): Preference = super.onCreatePreference(context).apply { isSelectable = false }
}

/**
 * A switch that shows all of [summary] with its styles. The standard row stops at ten lines, which a security
 * switch's summary passes.
 */
private class SecuritySwitch(
	context: Context,
	@param:StringRes private val summary: Int,
) : androidx.preference.SwitchPreference(context) {
	// Here, not in InstantHide or InstantWipe: those outlive the Settings screen, and two of its windows share them.
	var rehearsal: Rehearsal? = null

	private var shown: CharSequence? = null

	// With an accessibility service on, the switch writes this over the row's text after each tap.
	override fun getSummary(): CharSequence? = shown ?: super.getSummary()

	override fun onBindViewHolder(holder: PreferenceViewHolder) {
		super.onBindViewHolder(holder)
		shown = showWholeSummary(holder, summary)
	}
}

/** Says that the feature is off because its rehearsal was not finished. */
private fun showRehearsalUnfinished(
	context: Context,
	@StringRes title: Int,
	@StringRes message: Int,
) {
	MaterialAlertDialogBuilder(context)
		.setTitle(title)
		.setMessage(message)
		.setPositiveButton(android.R.string.ok, null)
		.show()
}

/** Says, once Instant Hide is on, that the rehearsal saw this phone take the tap for a gesture of its own. */
private fun showPhoneGesturesFound(context: Context) {
	MaterialAlertDialogBuilder(context)
		.setTitle(R.string.phone_gestures_found_title)
		.setMessage(R.string.phone_gestures_found_message)
		.setPositiveButton(R.string.phone_gestures_show_how) { _, _ ->
			context.startActivity(PhoneGesturesActivity.stepsIntent(context))
		}.setNegativeButton(android.R.string.ok, null)
		.show()
}

@Parcelize
class InstantHide(
	override val key: String = SecurityPreferences.INSTANT_HIDE,
	override val title: Int = R.string.idepref_security_instantHide_title,
	override val summary: Int? = R.string.idepref_security_instantHide_summary,
) : SwitchPreference() {
	override fun onCreatePreference(context: Context): Preference {
		val pref = SecuritySwitch(context, R.string.idepref_security_instantHide_summary)
		pref.isChecked = SecurityPreferences.instantHideEnabled
		pref.rehearsal =
			Rehearsal(context, HidePracticeActivity::class.java) { finished ->
				if (finished) {
					setArmed(context, true)
					pref.isChecked = true
					// Waits below the page with the icon.
					if (PhoneGestures.tookLastTap) showPhoneGesturesFound(context)
					context.startActivity(Intent(context, StealthIconActivity::class.java))
				} else {
					// Another Settings window can have turned it on meanwhile.
					pref.isChecked = SecurityPreferences.instantHideEnabled
					if (!pref.isChecked) {
						showRehearsalUnfinished(context, R.string.instant_hide_unfinished_title, R.string.instant_hide_unfinished_message)
					}
				}
			}
		return pref
	}

	override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
		val context = preference.context
		val rehearsal = (preference as? SecuritySwitch)?.rehearsal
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
					.setPositiveButton(R.string.instant_hide_turn_on_anyway) { _, _ -> rehearsal?.start() }
					.show()
				return false
			}
			// Off until the user has made both gestures in a safe rehearsal (nothing is hidden there).
			rehearsal?.start()
			return false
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
	}
}

@Parcelize
class InstantWipe(
	override val key: String = SecurityPreferences.INSTANT_WIPE,
	override val title: Int = R.string.idepref_security_instantWipe_title,
	override val summary: Int? = R.string.idepref_security_instantWipe_summary,
) : SwitchPreference() {
	override fun onCreatePreference(context: Context): Preference {
		val pref = SecuritySwitch(context, R.string.idepref_security_instantWipe_summary)
		pref.isChecked = SecurityPreferences.instantWipeEnabled
		// An offer the screen lost before it was answered comes back.
		OutsideProjectsOffer.showIfPending(context)
		pref.rehearsal =
			Rehearsal(context, WipePracticeActivity::class.java) { finished ->
				if (finished) {
					// Again: another window can have opened one during the rehearsal.
					if (!refusedForOpenProject(context)) {
						arm(context)
						pref.isChecked = true
					}
				} else {
					// Another Settings window can have turned it on meanwhile.
					pref.isChecked = SecurityPreferences.instantWipeEnabled
					if (!pref.isChecked) {
						showRehearsalUnfinished(context, R.string.instant_wipe_unfinished_title, R.string.instant_wipe_unfinished_message)
					}
				}
			}
		return pref
	}

	private fun arm(context: Context) {
		SecurityPreferences.instantWipeEnabled = true
		WiperLink.bind(context)
		DisguiseLink.update(context)
		// A clone where a wipe would leave it stops, and its work goes.
		StoppedClonesNotice.show(context, RunningClones.stopOutside(projectsRoot()))
		TelemetryOff.apply()
		CredentialProtectedApplicationLoader.eraseCrashLog()
		OutsideProjectsOffer.show(context)
	}

	/** Whether a project is open where a wipe would leave it, and so would stay open; says to close it first. */
	private fun refusedForOpenProject(context: Context): Boolean {
		val open = OutsideProjectsOffer.openProjectOutside() ?: return false
		// On this screen: after the rehearsal, Settings is not in front again yet.
		activityOf(context)?.flashError(context.getString(R.string.instant_wipe_close_project_first, open.name, projectsRoot().name))
		return true
	}

	override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
		val switch = preference as? SecuritySwitch
		if (newValue != true) {
			// Disarming is immediate and needs no confirmation. What a delete outside the projects folder
			// left is the user's again.
			SecurityPreferences.instantWipeEnabled = false
			OutsideDeletes.clear(preference.context)
			WiperLink.unbind(preference.context)
			DisguiseLink.update(preference.context)
			return true
		}
		if (refusedForOpenProject(preference.context)) return false
		// Arming is destructive and has no per-trigger confirmation, so gate it behind an explicit,
		// non-dismissable warning. Reject the toggle now; only the rehearsal that the dialog's positive
		// button starts, once finished, arms and re-checks the switch.
		val context = preference.context
		// A screen reader takes the circle, the only way to wipe. Said first in the same warning, not in a
		// dialog before it.
		val parts =
			listOfNotNull(
				R.string.idepref_security_screenReader_summary
					.takeIf { GestureDetectorHelper.isTouchExplorationOn(context) }
					?.let(context::getString),
				styledText(context, R.string.instant_wipe_arm_message),
				pinnedShortcutsWarning(context),
			)
		// Not joinToString(): it drops the styles.
		val message = parts.drop(1).fold(parts.first()) { all, part -> TextUtils.concat(all, "\n\n", part) }
		MaterialAlertDialogBuilder(context)
			.setTitle(R.string.instant_wipe_arm_title)
			.setMessage(message)
			.setCancelable(false)
			.setNegativeButton(android.R.string.cancel) { _, _ -> switch?.isChecked = false }
			.setPositiveButton(R.string.instant_wipe_arm_confirm) { _, _ -> switch?.rehearsal?.start() }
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
	return context.resources.getQuantityString(R.plurals.idepref_security_pinnedShortcuts_summary, count, count)
}
