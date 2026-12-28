package org.appdevforall.codeonthego.preferences

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreference
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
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

	// An activity's, as in Settings: turning a switch on starts its practice screen.
	private val context: Context =
		ContextThemeWrapper(Robolectric.buildActivity(Activity::class.java).setup().get(), MaterialR.style.Theme_Material3_DayNight)

	private val touchscreen = shadowOf(context.packageManager)

	private fun screenReader(on: Boolean) {
		shadowOf(context.getSystemService(AccessibilityManager::class.java)).setTouchExplorationEnabled(on)
	}

	private fun startedPractice(): Boolean =
		shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity?.component?.className == HidePracticeActivity::class.java.name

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
	fun `with no screen reader, a multi-touch screen turns Instant Hide on without a question`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		screenReader(false)

		assertThat(turnOn(InstantHide().onCreateView(context))).isTrue()

		assertThat(SecurityPreferences.instantHideEnabled).isTrue()
		assertThat(ShadowDialog.getLatestDialog()).isNull()
		assertThat(startedPractice()).isTrue()
	}

	@Test
	fun `with a screen reader on, Instant Hide turns on only once the user confirms the warning`() {
		touchscreen.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		screenReader(true)
		val switch = InstantHide().onCreateView(context) as SwitchPreference

		assertThat(turnOn(switch)).isFalse()
		assertThat(SecurityPreferences.instantHideEnabled).isFalse()
		assertThat(startedPractice()).isFalse()

		(ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(SecurityPreferences.instantHideEnabled).isTrue()
		assertThat(switch.isChecked).isTrue()
		assertThat(startedPractice()).isTrue()
	}

	@Test
	fun `the screen reader warning shows all of its summary`() = checkWholeSummary(ScreenReaderWarning())

	@Test
	fun `the stopped app notice shows all of its summary`() = checkWholeSummary(StoppedAppNotice())

	// At font scale 2.0 the summary uses 9 of the standard row's 10 lines on a 412 dp phone, and a
	// narrower phone needs more; the last sentence, on unsaved changes, is the one that would go.
	@Test
	fun `the Instant Hide switch shows all of its summary`() = checkWholeSummary(InstantHide())

	@Test
	fun `the Instant Wipe switch shows all of its summary`() = checkWholeSummary(InstantWipe())

	private fun checkWholeSummary(row: IPreference) {
		val view = LayoutInflater.from(context).inflate(androidx.preference.R.layout.preference_material, null)
		val summary = view.findViewById<TextView>(android.R.id.summary)
		check(summary.maxLines != Int.MAX_VALUE) { "the standard row already shows every line" }

		row.onCreateView(context).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))

		assertThat(summary.maxLines).isEqualTo(Int.MAX_VALUE)
	}
}
