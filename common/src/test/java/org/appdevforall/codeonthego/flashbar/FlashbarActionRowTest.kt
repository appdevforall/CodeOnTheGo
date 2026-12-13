package org.appdevforall.codeonthego.flashbar

import android.content.Context
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup.MarginLayoutParams
import com.google.android.material.button.MaterialButton
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.flashbar.databinding.FlashBarViewBinding
import org.appdevforall.codeonthego.resources.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlashbarActionRowTest {
	@Test
	fun `at 2x font scale the sync banner gives each action the width its label needs`() {
		val banner = syncBanner(fontScale = 2f)

		for (action in listOf(banner.fbNegativeAction, banner.fbPositiveAction)) {
			assertThat(action.width).isAtLeast(widthNeededBy(action, banner.actionRow))
		}
	}

	@Test
	fun `at 1x font scale the sync banner keeps both actions on one row`() {
		val banner = syncBanner(fontScale = 1f)

		assertThat(banner.fbPositiveAction.top).isEqualTo(banner.fbNegativeAction.top)
	}

	private fun syncBanner(fontScale: Float): FlashBarViewBinding {
		val app: Context = RuntimeEnvironment.getApplication()
		val config = Configuration(app.resources.configuration).apply { this.fontScale = fontScale }
		val context =
			ContextThemeWrapper(
				app.createConfigurationContext(config),
				com.google.android.material.R.style.Theme_Material3_Light,
			)
		val banner = FlashBarViewBinding.inflate(LayoutInflater.from(context))
		banner.actionRow.visibility = View.VISIBLE
		banner.fbNegativeAction.show(context.getString(R.string.btn_ignore_changes))
		banner.fbPositiveAction.show(context.getString(R.string.btn_sync))

		val width = (PHONE_WIDTH_DP * context.resources.displayMetrics.density).toInt()
		banner.root.measure(
			MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
			MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
		)
		banner.root.layout(0, 0, banner.root.measuredWidth, banner.root.measuredHeight)
		return banner
	}

	private val FlashBarViewBinding.actionRow: View
		get() = root.findViewById(org.appdevforall.codeonthego.flashbar.R.id.fbSecondaryActionContainer)

	private fun MaterialButton.show(label: String) {
		text = label
		visibility = View.VISIBLE
	}

	private fun widthNeededBy(
		action: View,
		row: View,
	): Int {
		val margins = action.layoutParams as MarginLayoutParams
		val rowSpace = row.width - row.paddingLeft - row.paddingRight - margins.leftMargin - margins.rightMargin
		val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
		action.measure(unbounded, unbounded)
		return minOf(action.measuredWidth, rowSpace)
	}

	private companion object {
		const val PHONE_WIDTH_DP = 360
	}
}
