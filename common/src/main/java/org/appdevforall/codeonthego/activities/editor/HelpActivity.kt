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
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import org.adfa.constants.CONTENT_KEY
import org.adfa.constants.CONTENT_TITLE_KEY
import org.appdevforall.codeonthego.app.BaseIDEActivity
import org.appdevforall.codeonthego.common.databinding.ActivityHelpBinding
import org.appdevforall.codeonthego.documentation.DocumentationRequestInterceptor
import org.appdevforall.codeonthego.documentation.OffDeviceRequests
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.DeviceFormFactorUtils
import org.appdevforall.codeonthego.utils.UrlManager
import org.appdevforall.codeonthego.utils.applyMultiWindowFlags
import org.appdevforall.codeonthego.utils.isSystemInDarkMode
import org.slf4j.LoggerFactory
import org.appdevforall.codeonthego.common.R as CommonR

class HelpActivity : BaseIDEActivity() {
	companion object {
		private val EXTERNAL_SCHEMES = listOf("mailto:", "tel:", "sms:")
		private const val MULTI_WINDOW_URI = "cogo-help://tooltip/active-window"

		/**
		 * Opens the help activity with the specified documentation content.
		 *
		 * @param url The documentation URL to display.
		 * @param title The title to show for the documentation.
		 */
		fun launch(
			context: Context,
			url: String,
			title: String,
		) {
			val intent =
				Intent(context, HelpActivity::class.java)
					.apply {
						putExtra(CONTENT_KEY, url)
						putExtra(CONTENT_TITLE_KEY, title)

						if (DeviceFormFactorUtils.getCurrent(context).isLargeScreenLike) {
							data = MULTI_WINDOW_URI.toUri()
						}
					}.applyMultiWindowFlags(context)
			context.startActivity(intent)
		}
	}

	private val log = LoggerFactory.getLogger(HelpActivity::class.java)

	// ADFA-5176: answers documentation requests from the database in-process, so loading a page
	// no longer opens a TCP connection per asset to the local web server.
	//
	// A getter, not an initializer and not `by lazy`: an initializer runs during Activity
	// construction on the main thread -- which both stats external storage for the sentinel under
	// a StrictMode policy that reports it, and dies before this screen exists if the shared
	// interceptor cannot be built -- and `lazy` memoizes whatever the first call returned,
	// including the null that means Environment.DOC_DB was not set *yet*, pinning in-process
	// serving off for the whole screen. Only a non-null is cached, so the companion's
	// retry-on-null contract holds; first touched from shouldInterceptRequest, on a WebView
	// thread, the way FAQActivity does it.
	private var cachedDocumentation: DocumentationRequestInterceptor? = null
	private val documentation: DocumentationRequestInterceptor?
		get() = cachedDocumentation ?: DocumentationRequestInterceptor.shared?.also { cachedDocumentation = it }

	// Wall-clock start of the page currently loading, for the ADFA-5176 measurement.
	// elapsedRealtime, not currentTimeMillis: an NTP correction or a user clock change between
	// onPageStarted and onPageFinished would otherwise report a negative or absurd duration.
	private var pageLoadStartMillis = 0L

	@Suppress("ktlint:standard:backing-property-naming")
	private var _binding: ActivityHelpBinding? = null
	private val binding: ActivityHelpBinding
		get() =
			checkNotNull(_binding) {
				"HelpActivity has been destroyed"
			}

	/**
	 * Inflates and binds the help activity layout.
	 *
	 * @return The root view of the inflated layout.
	 */
	override fun bindLayout(): View {
		_binding = ActivityHelpBinding.inflate(layoutInflater)
		return binding.root
	}

	/**
	 * Initializes the help activity, configures its WebView and navigation controls, and loads the requested documentation.
	 *
	 * @param savedInstanceState Previously saved activity state, or `null` when creating the activity for the first time.
	 */
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		with(binding) {
			setSupportActionBar(toolbar)
			supportActionBar!!.setDisplayHomeAsUpEnabled(true)
			toolbar.setNavigationOnClickListener { handleBackNavigation() }

			// Set status bar icons to be dark in light mode and light in dark mode
			WindowCompat.getInsetsController(this@HelpActivity.window, this@HelpActivity.window.decorView).apply {
				isAppearanceLightStatusBars = !isSystemInDarkMode()
				isAppearanceLightNavigationBars = !isSystemInDarkMode()
			}

			val pageTitle = intent.getStringExtra(CONTENT_TITLE_KEY)

			supportActionBar?.title = pageTitle ?: getString(R.string.help)

			// Configure WebView settings for localhost access
			webView.settings.javaScriptEnabled = true
			webView.settings.allowFileAccess = true
			webView.settings.allowFileAccessFromFileURLs = true
			webView.settings.allowUniversalAccessFromFileURLs = true
			webView.settings.domStorageEnabled = true
			webView.settings.databaseEnabled = true
			webView.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
			OffDeviceRequests.keepOnDevice(webView.settings)

			// Set WebViewClient to handle page navigation within the WebView
			webView.webViewClient =
				object : WebViewClient() {
					override fun shouldInterceptRequest(
						view: android.webkit.WebView,
						request: android.webkit.WebResourceRequest,
					): android.webkit.WebResourceResponse? {
						val intercepted = documentation?.intercept(request)
						return intercepted ?: OffDeviceRequests.block(request) ?: super.shouldInterceptRequest(view, request)
					}

					override fun onPageStarted(
						view: android.webkit.WebView?,
						url: String?,
						favicon: android.graphics.Bitmap?,
					) {
						super.onPageStarted(view, url, favicon)
						pageLoadStartMillis = SystemClock.elapsedRealtime()
					}

					override fun onPageFinished(
						view: android.webkit.WebView?,
						url: String?,
					) {
						super.onPageFinished(view, url)
						invalidateOptionsMenu()

						if (pageLoadStartMillis != 0L) {
							// The summary's counters are process-cumulative, so they are labelled as
							// such rather than read as this page's -- the tenth page in a session
							// would otherwise report the whole session's bytes as its own.
							// Only read the interceptor if some request already forced it: this
							// runs on the main thread, and being the first touch would build the
							// interceptor (and stat external storage) here. Once the companion's
							// instance exists, reading it is a plain field access.
							val summary =
								if (DocumentationRequestInterceptor.isSharedInitialized) {
									documentation?.servedSummary()
								} else {
									"interceptor not yet used"
								}
							log.info(
								"Loaded '{}' in {} ms; in-process totals so far: {}.",
								url,
								SystemClock.elapsedRealtime() - pageLoadStartMillis,
								summary,
							)
							pageLoadStartMillis = 0L
						}
					}

					override fun doUpdateVisitedHistory(
						view: android.webkit.WebView?,
						url: String?,
						isReload: Boolean,
					) {
						super.doUpdateVisitedHistory(view, url, isReload)
						invalidateOptionsMenu()
					}

					override fun shouldOverrideUrlLoading(
						view: android.webkit.WebView?,
						url: String?,
					): Boolean = handleUrlLoading(view, url)

					override fun onReceivedError(
						view: android.webkit.WebView?,
						errorCode: Int,
						description: String?,
						failingUrl: String?,
					) {
						super.onReceivedError(view, errorCode, description, failingUrl)
						view?.loadData(
							"""
							<html><body>
							<h3>Error Loading Content</h3>
							<p>Unable to load: $failingUrl</p>
							<p>Error: $description</p>
							</body></html>
							""".trimIndent(),
							"text/html",
							"UTF-8",
						)
					}
				}

			// The page itself is loaded by updateUIFromIntent below -- the one place that does it,
			// since onNewIntent needs the same path. Loading it here as well made every open pay
			// two full reads: decode, render and serve the same row twice.
		}

		// Set up back navigation callback for system back button
		onBackPressedDispatcher.addCallback(
			this,
			object : OnBackPressedCallback(true) {
				override fun handleOnBackPressed() {
					handleBackNavigation()
				}
			},
		)
		updateUIFromIntent(intent)
	}

	/**
	 * Updates the displayed documentation and title from a new activity intent.
	 *
	 * @param intent The intent containing the documentation URL and title.
	 */
	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		setIntent(intent)
		updateUIFromIntent(intent)
	}

	/**
	 * Updates the help screen title and loads the documentation URL from the intent.
	 *
	 * @param currentIntent The intent containing the optional page title and documentation URL.
	 */
	private fun updateUIFromIntent(currentIntent: Intent) {
		val pageTitle = currentIntent.getStringExtra(CONTENT_TITLE_KEY)
		supportActionBar?.title = pageTitle ?: getString(R.string.help)

		currentIntent.getStringExtra(CONTENT_KEY)?.let { url ->
			// Nothing passes an off-device URL here today (ToolTipManager asks first itself); this keeps
			// a future caller from loading one.
			if (!OffDeviceRequests.openWithConsent(this, url)) {
				binding.webView.loadUrl(url)
			}
		}
	}

	/**
	 * Handles external links and localhost documentation URLs for the help WebView. An off-device web
	 * link goes through [OffDeviceRequests.openWithConsent], which asks before opening it outside the app.
	 *
	 * @param view The WebView used to reload localhost documentation URLs.
	 * @param url The URL to handle.
	 * @return `true` if the URL was handled, `false` otherwise.
	 */
	private fun handleUrlLoading(
		view: android.webkit.WebView?,
		url: String?,
	): Boolean {
		url ?: return false
		return when {
			EXTERNAL_SCHEMES.any { url.startsWith(it) } -> {
				UrlManager.openUrl(url, context = this)
				true
			}

			url.startsWith("http://localhost:6174/") -> {
				view?.loadUrl(url)
				true
			}

			else -> {
				OffDeviceRequests.openWithConsent(this, url)
			}
		}
	}

	/**
	 * Inflates the help options menu.
	 *
	 * @param menu The menu to populate.
	 * @return `true` after the menu is created.
	 */
	override fun onCreateOptionsMenu(menu: Menu): Boolean {
		menuInflater.inflate(CommonR.menu.menu_help, menu)
		return true
	}

	/**
	 * Updates the close-help menu action based on whether the WebView can navigate backward.
	 *
	 * @param menu The options menu to prepare.
	 * @return Whether the options menu preparation completed successfully.
	 */
	override fun onPrepareOptionsMenu(menu: Menu): Boolean {
		menu.findItem(CommonR.id.action_close_help)?.isVisible =
			_binding != null && binding.webView.canGoBack()
		return super.onPrepareOptionsMenu(menu)
	}

	override fun onOptionsItemSelected(item: MenuItem): Boolean =
		when (item.itemId) {
			CommonR.id.action_close_help -> {
				finish()
				true
			}

			else -> {
				super.onOptionsItemSelected(item)
			}
		}

	/**
	 * Navigates back in the WebView history or finishes the activity when no history is available.
	 */
	private fun handleBackNavigation() {
		if (binding.webView.canGoBack()) {
			binding.webView.goBack()
		} else {
			finish()
		}
	}
}
