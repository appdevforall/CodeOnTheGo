/*
 *  This file is part of Code on the Go.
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

package org.appdevforall.codeonthego.activities.editor

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.webkit.WebView
import android.widget.ImageButton
import androidx.appcompat.app.ActionBar
import com.google.android.material.appbar.MaterialToolbar
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.adfa.constants.CONTENT_KEY
import org.adfa.constants.CONTENT_TITLE_KEY
import org.appdevforall.codeonthego.documentation.OffDeviceRequests
import org.appdevforall.codeonthego.ui.themes.IDETheme
import org.appdevforall.codeonthego.ui.themes.IThemeManager
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import com.google.android.material.R as MaterialR
import org.appdevforall.codeonthego.common.R as CommonR

/**
 * Verifies [HelpActivity]'s toolbar navigation state (ADFA-4479):
 * - Without WebView history (root/direct entry): only the close (X) button is visible, no back arrow.
 * - With WebView history (sub-pages): both back arrow and close (X) button are visible.
 *
 * Conscrypt off: Robolectric otherwise installs it as the JVM's first security provider and leaves
 * it there, which breaks SelfSignedCertTest later in the same JVM.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@ConscryptMode(ConscryptMode.Mode.OFF)
class HelpActivityMenuTest {
	@Before
	fun setUp() {
		RuntimeEnvironment
			.getApplication()
			.setTheme(MaterialR.style.Theme_Material3_DayNight_NoActionBar)

		mockkObject(IThemeManager)
		every { IThemeManager.getInstance() } returns
			object : IThemeManager {
				override fun applyTheme(activity: Activity) {
					activity.setTheme(MaterialR.style.Theme_Material3_DayNight_NoActionBar)
				}

				override fun getCurrentTheme(): IDETheme = IDETheme.DEFAULT
			}

		// Robolectric does not shadow ServiceWorkerController.getInstance(), called inside keepOnDevice.
		mockkObject(OffDeviceRequests)
		every { OffDeviceRequests.keepOnDevice(any()) } just Runs
	}

	@After
	fun tearDown() {
		unmockkAll()
	}

	private fun launchHelpActivity(
		title: String = "Learn more about debugging",
		url: String = "http://localhost:6174/docs/debug.html",
	): HelpActivity {
		val intent =
			Intent(RuntimeEnvironment.getApplication(), HelpActivity::class.java).apply {
				putExtra(CONTENT_TITLE_KEY, title)
				putExtra(CONTENT_KEY, url)
			}
		val activity = Robolectric.buildActivity(HelpActivity::class.java, intent).setup().get()
		shadowOf(Looper.getMainLooper()).idle()
		return activity
	}

	@Test
	fun `initial page without backstack shows close button and hides back arrow`() {
		val activity = launchHelpActivity()
		val toolbar = activity.findViewById<MaterialToolbar>(CommonR.id.toolbar)
		val webView = activity.findViewById<WebView>(CommonR.id.webView)

		assertThat(webView.canGoBack()).isFalse()

		val menu = toolbar.menu
		activity.onPrepareOptionsMenu(menu)
		val closeItem = menu.findItem(CommonR.id.action_close_help)
		assertThat(closeItem).isNotNull()
		assertThat(closeItem.isVisible).isTrue()

		val displayOptions = activity.supportActionBar!!.displayOptions
		assertThat(displayOptions and ActionBar.DISPLAY_HOME_AS_UP).isEqualTo(0)
		assertThat(toolbar.navigationIcon).isNull()
	}

	@Test
	fun `sub-page with backstack shows both back arrow and close button, and back arrow navigates back`() {
		val activity = launchHelpActivity()
		val toolbar = activity.findViewById<MaterialToolbar>(CommonR.id.toolbar)
		val webView = activity.findViewById<WebView>(CommonR.id.webView)
		val shadowWebView = shadowOf(webView)

		// Navigate to a second page so WebView builds a backstack.
		shadowWebView.pushEntryToHistory("http://localhost:6174/docs/debug.html")
		shadowWebView.pushEntryToHistory("http://localhost:6174/docs/enable-debugger.html")
		shadowWebView.webViewClient.doUpdateVisitedHistory(
			webView,
			"http://localhost:6174/docs/enable-debugger.html",
			false,
		)
		shadowWebView.webViewClient.onPageFinished(
			webView,
			"http://localhost:6174/docs/enable-debugger.html",
		)
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(webView.canGoBack()).isTrue()

		val menu = toolbar.menu
		activity.onPrepareOptionsMenu(menu)
		assertThat(menu.findItem(CommonR.id.action_close_help)?.isVisible).isTrue()

		val displayOptions = activity.supportActionBar!!.displayOptions
		assertThat(displayOptions and ActionBar.DISPLAY_HOME_AS_UP).isNotEqualTo(0)
		assertThat(toolbar.navigationIcon).isNotNull()

		// Clicking the toolbar back arrow unwinds WebView history rather than finishing the activity.
		val navButton =
			(0 until toolbar.childCount)
				.map { toolbar.getChildAt(it) }
				.filterIsInstance<ImageButton>()
				.first()
		navButton.performClick()

		assertThat(activity.isFinishing).isFalse()
		assertThat(shadowWebView.goBackInvocations).isEqualTo(1)
	}

	@Test
	fun `returning to root hides back arrow again while keeping close button visible`() {
		val activity = launchHelpActivity()
		val toolbar = activity.findViewById<MaterialToolbar>(CommonR.id.toolbar)
		val webView = activity.findViewById<WebView>(CommonR.id.webView)
		val shadowWebView = shadowOf(webView)

		// Push a sub-page, then unwind back to root.
		shadowWebView.pushEntryToHistory("http://localhost:6174/docs/debug.html")
		shadowWebView.pushEntryToHistory("http://localhost:6174/docs/enable-debugger.html")
		shadowWebView.webViewClient.onPageFinished(
			webView,
			"http://localhost:6174/docs/enable-debugger.html",
		)
		shadowOf(Looper.getMainLooper()).idle()
		assertThat(toolbar.navigationIcon).isNotNull()

		webView.goBack()
		shadowWebView.webViewClient.doUpdateVisitedHistory(
			webView,
			"http://localhost:6174/docs/debug.html",
			false,
		)
		shadowWebView.webViewClient.onPageFinished(
			webView,
			"http://localhost:6174/docs/debug.html",
		)
		shadowOf(Looper.getMainLooper()).idle()

		assertThat(webView.canGoBack()).isFalse()
		val displayOptions = activity.supportActionBar!!.displayOptions
		assertThat(displayOptions and ActionBar.DISPLAY_HOME_AS_UP).isEqualTo(0)
		assertThat(toolbar.navigationIcon).isNull()

		val menu = toolbar.menu
		activity.onPrepareOptionsMenu(menu)
		assertThat(menu.findItem(CommonR.id.action_close_help)?.isVisible).isTrue()
	}

	@Test
	fun `selecting close button finishes HelpActivity on initial page and on sub-page`() {
		val rootActivity = launchHelpActivity()
		val rootToolbar = rootActivity.findViewById<MaterialToolbar>(CommonR.id.toolbar)
		val rootCloseItem = rootToolbar.menu.findItem(CommonR.id.action_close_help)
		assertThat(rootActivity.onOptionsItemSelected(rootCloseItem)).isTrue()
		assertThat(rootActivity.isFinishing).isTrue()

		val subPageActivity = launchHelpActivity()
		val subPageToolbar = subPageActivity.findViewById<MaterialToolbar>(CommonR.id.toolbar)
		val webView = subPageActivity.findViewById<WebView>(CommonR.id.webView)
		shadowOf(webView).pushEntryToHistory("http://localhost:6174/docs/debug.html")
		shadowOf(webView).pushEntryToHistory("http://localhost:6174/docs/enable-debugger.html")
		assertThat(webView.canGoBack()).isTrue()

		val subPageCloseItem = subPageToolbar.menu.findItem(CommonR.id.action_close_help)
		assertThat(subPageActivity.onOptionsItemSelected(subPageCloseItem)).isTrue()
		assertThat(subPageActivity.isFinishing).isTrue()
	}
}
