package org.appdevforall.codeonthego.preferences

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.TextView
import androidx.preference.PreferenceViewHolder
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.google.android.material.R as MaterialR

/** The security page's switches (F2191). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SecuritySwitchesTest.TestApp::class)
class SecuritySwitchesTest {
	open class TestApp : BaseApplication()

	private val context: Context =
		ContextThemeWrapper(RuntimeEnvironment.getApplication(), MaterialR.style.Theme_Material3_DayNight)

	// At font scale 2.0 the summary uses 9 of the standard row's 10 lines on a 412 dp phone, and a
	// narrower phone needs more; the last sentence, on unsaved changes, is the one that would go.
	@Test
	fun `the Instant Hide switch shows all of its summary`() = checkWholeSummary(InstantHide())

	@Test
	fun `the Instant Wipe switch shows all of its summary`() = checkWholeSummary(InstantWipe())

	private fun checkWholeSummary(switch: IPreference) {
		val view = LayoutInflater.from(context).inflate(androidx.preference.R.layout.preference_material, null)
		val summary = view.findViewById<TextView>(android.R.id.summary)
		check(summary.maxLines != Int.MAX_VALUE) { "the standard row already shows every line" }

		switch.onCreateView(context).onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))

		assertThat(summary.maxLines).isEqualTo(Int.MAX_VALUE)
	}
}
