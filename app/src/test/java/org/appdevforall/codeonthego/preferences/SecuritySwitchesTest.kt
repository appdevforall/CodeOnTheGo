package org.appdevforall.codeonthego.preferences

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Looper
import android.text.Spanned
import android.text.style.BulletSpan
import android.text.style.StyleSpan
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreference
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.security.HidePracticeActivity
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

/** The security page's switches (F2191). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SecuritySwitchesTest.TestApp::class)
class SecuritySwitchesTest {
	open class TestApp : BaseApplication()

	// An activity's, as in Settings: turning a switch on starts its rehearsal.
	private val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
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
	}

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
	fun `the screen reader warning shows all of its summary`() = checkWholeSummary(ScreenReaderWarning())

	@Test
	fun `the stopped app notice shows all of its summary`() = checkWholeSummary(StoppedAppNotice())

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

	private fun shownSummary(row: IPreference): TextView {
		val view = LayoutInflater.from(context).inflate(androidx.preference.R.layout.preference_material, null)
		row.onCreateView(context).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))
		return view.findViewById(android.R.id.summary)
	}

	private fun checkWholeSummary(row: IPreference) {
		val view = LayoutInflater.from(context).inflate(androidx.preference.R.layout.preference_material, null)
		val summary = view.findViewById<TextView>(android.R.id.summary)
		check(summary.maxLines != Int.MAX_VALUE) { "the standard row already shows every line" }

		row.onCreateView(context).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))

		assertThat(summary.maxLines).isEqualTo(Int.MAX_VALUE)
	}
}
