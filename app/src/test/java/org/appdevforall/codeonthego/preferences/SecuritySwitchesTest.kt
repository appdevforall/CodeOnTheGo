package org.appdevforall.codeonthego.preferences

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.text.Spanned
import android.text.style.BulletSpan
import android.text.style.StyleSpan
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreference
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.HidePracticeActivity
import org.appdevforall.codeonthego.security.PhoneGesturesActivity
import org.appdevforall.codeonthego.security.StealthIconActivity
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import com.google.android.material.R as MaterialR
import org.appdevforall.codeonthego.R as AppR

/** The security page's switches (F2191). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SecuritySwitchesTest.TestApp::class)
class SecuritySwitchesTest {
	open class TestApp : BaseApplication()

	// An activity's, as in Settings: turning a switch on starts its rehearsal.
	private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
	private val screen = controller.get()
	private val context: Context = themed(screen)

	private fun themed(activity: Activity) = ContextThemeWrapper(activity, MaterialR.style.Theme_Material3_DayNight)

	private val touchscreen = shadowOf(context.packageManager)

	private fun screenReader(on: Boolean) {
		shadowOf(context.getSystemService(AccessibilityManager::class.java)).setTouchExplorationEnabled(on)
	}

	private fun startedPractice(): Boolean =
		shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity?.component?.className == HidePracticeActivity::class.java.name

	/** Ends the rehearsal that [screen] started, with [result]. */
	private fun endRehearsal(result: Int) {
		val started = shadowOf(screen).nextStartedActivityForResult
		shadowOf(screen).receiveResult(started.intent, result, null)
		shadowOf(Looper.getMainLooper()).idle()
	}

	private fun dialogText(id: Int): String? =
		ShadowDialog
			.getLatestDialog()
			?.takeIf { it.isShowing }
			?.findViewById<TextView>(id)
			?.text
			?.toString()

	/** Presses [switch] to turn it on; false if it refused. */
	private fun turnOn(switch: Preference): Boolean {
		val accepted = switch.callChangeListener(true)
		shadowOf(Looper.getMainLooper()).idle()
		return accepted
	}

	@Before
	fun setUp() {
		SecurityPreferences.instantHideEnabled = false
		ShadowDialog.reset()
	}

	@After
	fun tearDown() {
		SecurityPreferences.instantHideEnabled = false
		SecurityPreferences.threeFingerTap = SecurityPreferences.TAP_NOT_SEEN
	}

	@Test
	fun `a touchscreen that can't report the three-finger exit can't turn Instant Hide on`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, false)

		assertThat(turnOn(InstantHide().onCreateView(context))).isFalse()

		assertThat(SecurityPreferences.instantHideEnabled).isFalse()
		assertThat(ShadowDialog.getLatestDialog()?.isShowing).isTrue()
	}

	@Test
	fun `Instant Hide turns on only once its rehearsal is finished`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		screenReader(false)
		val switch = InstantHide().onCreateView(context) as SwitchPreference

		assertThat(turnOn(switch)).isFalse()
		assertThat(SecurityPreferences.instantHideEnabled).isFalse()
		assertThat(startedPractice()).isTrue()

		endRehearsal(Activity.RESULT_OK)

		assertThat(SecurityPreferences.instantHideEnabled).isTrue()
		assertThat(switch.isChecked).isTrue()
		assertThat(ShadowDialog.getLatestDialog()).isNull()
		assertThat(shadowOf(screen).nextStartedActivity.component?.className).isEqualTo(StealthIconActivity::class.java.name)
	}

	@Test
	fun `a rehearsal on a phone that takes three-finger touches turns Instant Hide on, and says what else hides`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		SecurityPreferences.threeFingerTap = SecurityPreferences.TAP_TAKEN
		turnOn(InstantHide().onCreateView(context))

		endRehearsal(Activity.RESULT_OK)

		assertThat(SecurityPreferences.instantHideEnabled).isTrue()
		assertThat(dialogText(android.R.id.message)).isEqualTo(context.getString(R.string.phone_gestures_found_message))
		assertThat(shadowOf(screen).nextStartedActivity.component?.className).isEqualTo(StealthIconActivity::class.java.name)

		// It has explained the problem, so its button leads to the first step.
		(ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()
		val opened = shadowOf(screen).nextStartedActivity
		assertThat(opened.filterEquals(PhoneGesturesActivity.stepsIntent(context))).isTrue()
		assertThat(opened.extras?.keySet()).isEqualTo(PhoneGesturesActivity.stepsIntent(context).extras?.keySet())
	}

	@Test
	fun `the row about the phone's gestures says what the last check found, and opens the page`() {
		val row = PhoneGesturesNotice(1).onCreateView(context)
		row.onAttached()
		assertThat(row.summary).isEqualTo(context.getString(R.string.phone_gestures_row_unknown))

		SecurityPreferences.threeFingerTap = SecurityPreferences.TAP_LEFT
		controller.pause().resume()
		assertThat(row.summary).isEqualTo(context.getString(R.string.phone_gestures_row_leaves))

		// Each visit to the Security page makes a new row: an old one must not stay with the activity.
		row.onDetached()
		SecurityPreferences.threeFingerTap = SecurityPreferences.TAP_TAKEN
		controller.pause().resume()
		assertThat(row.summary).isEqualTo(context.getString(R.string.phone_gestures_row_leaves))

		row.performClick()
		assertThat(shadowOf(screen).nextStartedActivity.component?.className).isEqualTo(PhoneGesturesActivity::class.java.name)
	}

	@Test
	fun `the row about the phone's gestures has a button that says what a tap does, and opens the page`() {
		val row = PhoneGesturesNotice(1).onCreateView(context)
		row.onAttached()
		val view = LayoutInflater.from(context).inflate(row.layoutResource, null)
		val holder = PreferenceViewHolder.createInstanceForTests(view)
		val button = view.findViewById<Button>(AppR.id.open_phone_gestures)

		val labels =
			listOf(SecurityPreferences.TAP_NOT_SEEN, SecurityPreferences.TAP_TAKEN, SecurityPreferences.TAP_LEFT).map {
				SecurityPreferences.threeFingerTap = it
				controller.pause().resume()
				row.onBindViewHolder(holder)
				button.text.toString()
			}
		assertThat(labels)
			.containsExactly(
				context.getString(R.string.phone_gestures_row_open_test),
				context.getString(R.string.phone_gestures_row_open_steps),
				context.getString(R.string.phone_gestures_row_open_again),
			).inOrder()

		button.performClick()
		assertThat(shadowOf(screen).nextStartedActivity.component?.className).isEqualTo(PhoneGesturesActivity::class.java.name)
	}

	@Test
	fun `the warnings are numbered from 1 in the order shown`() {
		val warnings = SecurityWarnings().children

		assertThat(warnings.map { it.onCreateView(context).title.toString() })
			.isEqualTo(warnings.mapIndexed { i, it -> "${i + 1}. ${context.getString(it.title)}" })
	}

	@Test
	fun `the row about the phone's gestures is red until a check finds no problem, in the same view`() {
		val row = PhoneGesturesNotice(1).onCreateView(context)
		val view = LayoutInflater.from(context).inflate(row.layoutResource, null)
		val holder = PreferenceViewHolder.createInstanceForTests(view)
		val texts = listOf(android.R.id.title, android.R.id.summary).map { view.findViewById<TextView>(it) }
		val looks = { texts.map { it.currentTextColor to it.typeface } }
		val plain = looks()
		val red = ContextCompat.getColor(context, R.color.security_warning)
		row.onAttached()

		row.onBindViewHolder(holder)
		assertThat(texts.map { it.isBoldIn(red) }).containsExactly(true, true)

		SecurityPreferences.threeFingerTap = SecurityPreferences.TAP_LEFT
		controller.pause().resume()
		row.onBindViewHolder(holder)
		assertThat(texts.map { it.isBoldIn(red) }).containsExactly(false, false)
		assertThat(looks()).isEqualTo(plain)
	}

	// As on a phone that keeps three-finger gestures for itself: the rehearsal can only be left with Back.
	@Test
	fun `leaving the rehearsal unfinished keeps Instant Hide off, and says so`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		val switch = InstantHide().onCreateView(context) as SwitchPreference
		turnOn(switch)

		endRehearsal(Activity.RESULT_CANCELED)

		assertThat(SecurityPreferences.instantHideEnabled).isFalse()
		assertThat(switch.isChecked).isFalse()
		assertThat(dialogText(android.R.id.message)).isEqualTo(context.getString(R.string.instant_hide_unfinished_message))
		// The last screen opened is still the rehearsal, not the icon to look for.
		assertThat(shadowOf(screen).nextStartedActivity.component?.className).isEqualTo(HidePracticeActivity::class.java.name)
	}

	@Test
	fun `leaving the rehearsal does not say Instant Hide is off once another Settings window turned it on`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		val switch = InstantHide().onCreateView(context) as SwitchPreference
		turnOn(switch)
		SecurityPreferences.instantHideEnabled = true

		endRehearsal(Activity.RESULT_CANCELED)

		assertThat(ShadowDialog.getLatestDialog()).isNull()
		assertThat(switch.isChecked).isTrue()
	}

	// Leaving the second one would say that Instant Hide is off, though finishing the first turned it on.
	@Test
	fun `a second quick tap does not open a second rehearsal, and a tap after the first ends does`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		val switch = InstantHide().onCreateView(context)
		turnOn(switch)
		turnOn(switch)

		endRehearsal(Activity.RESULT_CANCELED)
		assertThat(shadowOf(screen).nextStartedActivityForResult).isNull()

		turnOn(switch)
		assertThat(shadowOf(screen).nextStartedActivityForResult).isNotNull()
	}

	// The app keeps one set of rows, which outlives a Settings screen and is shared by two of them.
	@Test
	fun `a switch's rehearsal answers to its own screen, not to one built later from the same rows`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		val row = InstantHide()
		val switch = row.onCreateView(context) as SwitchPreference
		val later = row.onCreateView(themed(Robolectric.buildActivity(ComponentActivity::class.java).setup().get())) as SwitchPreference

		turnOn(switch)
		endRehearsal(Activity.RESULT_OK)

		assertThat(switch.isChecked).isTrue()
		assertThat(later.isChecked).isFalse()
	}

	@Test
	fun `a Security page restored after the app was killed has each row once`() {
		val parcel = Parcel.obtain()
		parcel.writeParcelable(SecurityPreferencesScreen(), 0)
		parcel.setDataPosition(0)
		@Suppress("DEPRECATION")
		val restored = parcel.readParcelable<SecurityPreferencesScreen>(javaClass.classLoader)!!
		parcel.recycle()

		assertThat(rowKeys(restored)).isEqualTo(rowKeys(SecurityPreferencesScreen()))
	}

	private fun rowKeys(group: IPreferenceGroup): List<String> =
		group.children.flatMap { listOf(it.key) + ((it as? IPreferenceGroup)?.let(::rowKeys) ?: emptyList()) }

	@Test
	fun `a rehearsal finished after Settings was recreated turns the new screen's switch on`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		turnOn(InstantHide().onCreateView(context))
		val request = shadowOf(screen).nextStartedActivityForResult.requestCode
		val saved = Bundle().also(screen.activityResultRegistry::onSaveInstanceState)

		val recreated = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
		recreated.activityResultRegistry.onRestoreInstanceState(saved)
		recreated.activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, null)
		assertThat(SecurityPreferences.instantHideEnabled).isFalse()
		val switch = InstantHide().onCreateView(themed(recreated)) as SwitchPreference

		assertThat(SecurityPreferences.instantHideEnabled).isTrue()
		assertThat(switch.isChecked).isTrue()
	}

	@Test
	fun `with a screen reader on, the rehearsal starts only once the user confirms the warning`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		screenReader(true)
		val switch = InstantHide().onCreateView(context) as SwitchPreference

		assertThat(turnOn(switch)).isFalse()
		assertThat(SecurityPreferences.instantHideEnabled).isFalse()
		assertThat(startedPractice()).isFalse()

		(ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()
		assertThat(startedPractice()).isTrue()
		assertThat(SecurityPreferences.instantHideEnabled).isFalse()

		endRehearsal(Activity.RESULT_OK)

		assertThat(SecurityPreferences.instantHideEnabled).isTrue()
		assertThat(switch.isChecked).isTrue()
	}

	@Test
	fun `the screen reader warning shows all of its summary`() = checkWholeSummary(ScreenReaderWarning(3))

	@Test
	fun `the stopped app notice shows all of its summary`() = checkWholeSummary(StoppedAppNotice(4))

	@Test
	fun `the Instant Hide switch shows all of its summary`() = checkWholeSummary(InstantHide())

	@Test
	fun `the Instant Wipe switch shows all of its summary`() = checkWholeSummary(InstantWipe())

	@Test
	fun `the Instant Hide switch shows its triggers as bullets and its warning in italics`() {
		val text = shownSummary(InstantHide()).text as Spanned

		val bullets = text.getSpans(0, text.length, BulletSpan::class.java)
		assertThat(bullets.map { text.substring(text.getSpanStart(it), text.getSpanEnd(it)) })
			.containsExactly("a three-finger tap in the app", "turn the screen off", "turn the phone face down")
			.inOrder()
		val styled = text.getSpans(0, text.length, StyleSpan::class.java).single()
		assertThat(styled.style).isEqualTo(Typeface.ITALIC)
		assertThat(text.substring(text.getSpanStart(styled), text.getSpanEnd(styled))).isEqualTo("unsaved changes will be lost")
	}

	@Test
	fun `with an accessibility service on, a tap keeps the styles of the Instant Hide summary`() = checkStylesAfterTap(InstantHide())

	@Test
	fun `with an accessibility service on, a tap keeps the styles of the Instant Wipe summary`() = checkStylesAfterTap(InstantWipe())

	private fun checkStylesAfterTap(row: IPreference) {
		shadowOf(context.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
		val view = shownRow(row)
		val summary = view.findViewById<TextView>(android.R.id.summary)
		val before = summary.text.toString()

		assertThat(view.performClick()).isTrue()
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(summary.text.toString()).isEqualTo(before)
		assertThat((summary.text as Spanned).getSpans(0, summary.length(), StyleSpan::class.java)).isNotEmpty()
	}

	private fun shownRow(row: IPreference): View {
		val view = LayoutInflater.from(context).inflate(androidx.preference.R.layout.preference_material, null)
		row.onCreateView(context).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))
		return view
	}

	private fun shownSummary(row: IPreference): TextView = shownRow(row).findViewById(android.R.id.summary)

	private fun checkWholeSummary(row: IPreference) {
		val view = LayoutInflater.from(context).inflate(androidx.preference.R.layout.preference_material, null)
		val summary = view.findViewById<TextView>(android.R.id.summary)
		check(summary.maxLines != Int.MAX_VALUE) { "the standard row already shows every line" }

		row.onCreateView(context).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))

		assertThat(summary.maxLines).isEqualTo(Int.MAX_VALUE)
	}
}
