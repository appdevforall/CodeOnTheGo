package com.itsaky.androidide.utils

import android.content.Context
import android.util.TypedValue
import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.resources.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-rUS")
class GetStringWithAppNameTest {
	private val context: Context = RuntimeEnvironment.getApplication()
	private val appName = "Lab & <Tools> 100%"

	@Test
	fun `an app name argument is substituted literally`() {
		assertThat(context.getStringWithAppName(R.string.back_to_cogo, appName))
			.isEqualTo("Back to Lab & <Tools> 100%")
	}

	@Test
	@Config(qualifiers = "de-rDE")
	fun `a translation that omits the app name still renders`() {
		assertThat(context.getStringWithAppName(R.string.permission_desc_storage, appName))
			.isEqualTo("Erforderlich um auf Projektdateien zuzugreifen.")
	}

	@Test
	fun `a first argument for the feedback screen name is left alone`() {
		assertThat(context.getStringWithAppName(R.string.feedback_subject, appName))
			.isEqualTo("Feedback for %1\$s Screen")
	}

	@Test
	fun `a plugin error that takes the app name second is left unformatted`() {
		assertThat(context.getStringWithAppName(R.string.msg_plugin_install_still_loaded, appName))
			.isEqualTo(context.getString(R.string.msg_plugin_install_still_loaded))
	}

	@Test
	fun `a numeric format with an escaped percent is left alone`() {
		assertThat(context.getStringWithAppName(R.string.agent_tokens_percentage, appName))
			.isEqualTo("Tokens: %1\$d%%")
	}

	@Test
	fun `the legacy app label resolves to the main app name`() {
		val label = TypedValue()
		context.resources.getValue(R.string.code_on_the_go, label, false)

		assertThat(label.type).isEqualTo(TypedValue.TYPE_REFERENCE)
		assertThat(label.data).isEqualTo(R.string.app_name)
	}
}
