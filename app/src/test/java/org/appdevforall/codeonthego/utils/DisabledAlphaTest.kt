package org.appdevforall.codeonthego.utils

import android.app.Application
import android.graphics.Color
import android.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DisabledAlphaTest {
	@Test
	fun `XML and Kotlin use the same opacity for disabled items`() {
		val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_AndroidIDE)
		val colors = ContextCompat.getColorStateList(context, R.color.button_outlined_foreground_selector)!!

		val disabled = colors.getColorForState(intArrayOf(-android.R.attr.state_enabled), Color.TRANSPARENT)

		assertThat(context.disabledAlpha).isEqualTo(0.38f)
		assertThat(Color.alpha(disabled) / 255f).isWithin(0.01f).of(context.disabledAlpha)
	}
}
