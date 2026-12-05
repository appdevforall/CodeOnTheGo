package com.itsaky.androidide.resources

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.res.Resources
import android.graphics.Typeface
import android.net.Uri
import android.os.Looper
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.descendants
import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.actions.ActionData
import com.itsaky.androidide.actions.main.DocsAction
import com.itsaky.androidide.actions.showPairingDialog
import com.itsaky.androidide.activities.editor.HelpActivity
import com.itsaky.androidide.utils.FeedbackManager
import com.itsaky.androidide.utils.OverlayPermissionGuide
import kotlinx.coroutines.test.runTest
import org.adfa.constants.CONTENT_TITLE_KEY
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.slf4j.LoggerFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-rUS")
class RenamedAppUiTest {
	@Test
	fun `docs passes the renamed app in a string title extra`() =
		runTest {
			Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
				val activity = controller.get()
				val context = renamedContext(activity)

				assertThat(DocsAction(context).execAction(ActionData.create(context))).isEqualTo(true)

				val intent = shadowOf(activity).nextStartedActivity
				assertThat(intent.component?.className).isEqualTo(HelpActivity::class.java.name)
				assertThat(intent.getStringExtra(CONTENT_TITLE_KEY)).isEqualTo("Back to $APP_NAME")
			}
		}

	@Test
	fun `pairing step and footer display a literal name alongside formatted instructions`() {
		Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
			val dialog =
				checkNotNull(
					showPairingDialog(renamedContext(controller.get()), LoggerFactory.getLogger(javaClass)) { throw it },
				)
			try {
				val content =
					(dialog.window!!.decorView as ViewGroup)
						.descendants
						.filterIsInstance<TextView>()
						.single { it.movementMethod is LinkMovementMethod }
						.text as Spanned

				assertThat(content.toString()).contains("When you return to $APP_NAME,")
				assertThat(content.toString()).contains("require giving $APP_NAME the")
				assertThat(content.toString()).doesNotContain("%1\$s")
				val boldText =
					content
						.getSpans(0, content.length, StyleSpan::class.java)
						.filter { it.style == Typeface.BOLD }
						.map { content.substring(content.getSpanStart(it), content.getSpanEnd(it)) }
				val links =
					content
						.getSpans(0, content.length, ClickableSpan::class.java)
						.map { content.substring(content.getSpanStart(it), content.getSpanEnd(it)) }
				assertThat(boldText).contains("Wireless debugging")
				assertThat(links).contains("See more information including troubleshooting tips")
			} finally {
				dialog.dismiss()
			}
		}
	}

	@Test
	fun `overlay guide displays the renamed app in both the introduction and the HTML step`() {
		Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
			OverlayPermissionGuide.showRestrictedSettingsDialog(renamedContext(controller.get()))
			val dialog = ShadowDialog.getLatestDialog() as AlertDialog
			try {
				val text = checkNotNull(dialog.findViewById<TextView>(android.R.id.message)).text.toString()
				val (introduction, steps) = text.split("\n\n", limit = 2)
				assertThat(introduction).contains(APP_NAME)
				assertThat(steps).contains("turn it on for $APP_NAME.")
				assertThat(text).doesNotContain("%1\$s")
			} finally {
				dialog.dismiss()
			}
		}
	}

	@Test
	fun `contact dialog encodes the entire renamed app subject as one mailto parameter`() {
		Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
			val activity = controller.get()
			FeedbackManager.showContactDialog(renamedContext(activity))
			val dialog = ShadowDialog.getLatestDialog() as AlertDialog
			try {
				dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
				shadowOf(Looper.getMainLooper()).idle()

				val intent = shadowOf(activity).nextStartedActivity
				assertThat(intent.action).isEqualTo(Intent.ACTION_SENDTO)
				val mailto = checkNotNull(intent.data)
				assertThat(mailto.scheme).isEqualTo("mailto")
				val subject = mailto.encodedSchemeSpecificPart.substringAfter("?subject=")
				assertThat(subject).doesNotContain("&")
				assertThat(mailto.encodedFragment).isNull()
				assertThat(Uri.decode(subject)).isEqualTo("Feedback for $APP_NAME")
			} finally {
				dialog.dismiss()
			}
		}
	}

	// Override just the resource the packaging plugin replaces; keep the shipped strings and arrays.
	private fun renamedContext(activity: Activity): ContextThemeWrapper {
		val original = activity.resources
		@Suppress("DEPRECATION")
		val renamed =
			object : Resources(original.assets, original.displayMetrics, original.configuration) {
				override fun getString(id: Int): String = if (id == R.string.app_name) APP_NAME else super.getString(id)
			}
		return object : ContextThemeWrapper(activity, com.google.android.material.R.style.Theme_Material3_Light) {
			override fun getResources(): Resources = renamed
		}
	}

	private companion object {
		const val APP_NAME = "Lab & <Tools> 100% #1"
	}
}
