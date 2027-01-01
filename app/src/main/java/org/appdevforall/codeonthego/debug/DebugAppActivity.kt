package org.appdevforall.codeonthego.debug

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.os.bundleOf
import androidx.core.text.HtmlCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.IDEActivity
import org.appdevforall.codeonthego.databinding.ActivityDebugAppBinding
import org.appdevforall.codeonthego.idetooltips.TooltipTag
import org.appdevforall.codeonthego.utils.displayTooltipOnLongPress
import org.appdevforall.codeonthego.utils.getTextWithIcon
import org.slf4j.LoggerFactory

/**
 * The Debug app card's screen (ADFA-7162, D8). Its content is derived from the settings in [onResume],
 * so it is right when the user comes back from Settings.
 */
class DebugAppActivity : IDEActivity() {
	private lateinit var binding: ActivityDebugAppBinding
	private lateinit var targetPackage: String
	private var answered = false
	private var request = 0

	// The package and its label, once loaded.
	private var loadedLabel: Pair<String, String>? = null

	override fun bindLayout(): View {
		binding = ActivityDebugAppBinding.inflate(layoutInflater)
		return binding.root
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		val pkg = intent.getStringExtra(EXTRA_PACKAGE)
		if (pkg == null) {
			finish()
			return
		}
		targetPackage = pkg
		request = intent.getIntExtra(EXTRA_REQUEST, 0)
		binding.coloros.isVisible = isColorOs(Build.MANUFACTURER)
		bindDontAsk(pkg)
		binding.debugNow.setOnClickListener { answer(true) }
		binding.cancel.setOnClickListener { answer(false) }
		bindHelp()
	}

	private fun bindHelp() {
		binding.card.displayTooltipOnLongPress(this, TooltipTag.DEBUG_APP_CARD)
		binding.dontAsk.displayTooltipOnLongPress(this, TooltipTag.DEBUG_APP_DONT_ASK)
		binding.openSettings.displayTooltipOnLongPress(this, TooltipTag.DEBUG_APP_OPEN_SETTINGS)
		binding.debugNow.displayTooltipOnLongPress(this, TooltipTag.DEBUG_APP_DEBUG_NOW)
		binding.cancel.displayTooltipOnLongPress(this, TooltipTag.DEBUG_APP_CANCEL)
	}

	// singleTop: a second ask while the card shows (Restart, a second Debug) reuses it. The first ask
	// was answered false, and this card now answers the second.
	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		setIntent(intent)
		val pkg = intent.getStringExtra(EXTRA_PACKAGE) ?: return
		targetPackage = pkg
		request = intent.getIntExtra(EXTRA_REQUEST, 0)
		answered = false
		bindDontAsk(pkg)
	}

	// The first read of the card's preferences touches disk (REVIEW.md: not on the UI thread). The launcher
	// does not read them first in every state, and a card restored after process death has no launcher.
	private fun bindDontAsk(pkg: String) {
		binding.dontAsk.setOnCheckedChangeListener(null)
		lifecycleScope.launch {
			val dontAsk = withContext(Dispatchers.IO) { DebugAppCard.isDontAsk(applicationContext, pkg) }
			if (pkg != targetPackage) return@launch
			binding.dontAsk.isChecked = dontAsk
			binding.dontAsk.setOnCheckedChangeListener { _, checked -> DebugAppCard.setDontAsk(applicationContext, pkg, checked) }
		}
	}

	override fun onResume() {
		super.onResume()
		if (!::targetPackage.isInitialized) return
		// Here and not in onStart: a new request for this card comes in between.
		if (DebugAppCard.isDismissed(request)) {
			finish()
			return
		}
		render(DebugAppCard.state(this, targetPackage))
		loadLabel(targetPackage)
	}

	// Reading the label can touch disk (ColorOS opens a theme file), so the card shows the package name until then.
	private fun loadLabel(pkg: String) {
		if (loadedLabel?.first == pkg) return
		lifecycleScope.launch {
			val label = withContext(Dispatchers.IO) { appLabel(pkg) }
			if (pkg != targetPackage) return@launch
			loadedLabel = pkg to label
			render(DebugAppCard.state(this@DebugAppActivity, pkg))
		}
	}

	override fun onDestroy() {
		super.onDestroy()
		if (isFinishing && !answered) DebugAppCard.answer(request, false)
	}

	private fun answer(debug: Boolean) {
		answered = true
		// Before the answer, which can run the launch up to its first failure: a dialog shown on this
		// screen would close with it. DebugLauncher shows none on a finishing screen.
		finish()
		if (!DebugAppCard.answer(request, debug) && debug) {
			val message = getTextWithIcon(R.string.debug_err_editor_closed, R.drawable.ic_db_startdebugger, getString(R.string.app_name))
			Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
		}
	}

	private fun render(state: DebugAppState) {
		val label = loadedLabel?.takeIf { it.first == targetPackage }?.second ?: targetPackage
		val b = binding
		listOf(b.step1, b.step2, b.step3, b.step4, b.note, b.drawing1, b.drawing2, b.openSettings).forEach {
			it.isVisible = true
		}
		b.dontAsk.isVisible = state != DebugAppState.SELECTED && state != DebugAppState.WAIT_FOR_DEBUGGER_ON
		// The app would wait for a debugger that cannot connect, and Android kills it after 10 s.
		b.debugNow.isVisible = state != DebugAppState.WAIT_FOR_DEBUGGER_ON
		when (state) {
			DebugAppState.DEVELOPER_OPTIONS_OFF -> {
				b.intro.html(R.string.debug_app_dev_off_intro)
				b.step1.html(R.string.debug_app_step_open_about)
				b.step2.html(R.string.debug_app_step_build_number)
				b.drawing1.setImageResource(R.drawable.debug_app_about)
				b.drawing1.contentDescription = getString(R.string.cd_debug_app_about)
				b.step3.html(R.string.debug_app_step_back_3)
				b.drawing2.isVisible = false
				b.step4.isVisible = false
				b.note.html(R.string.debug_app_path_varies)
				// Developer options closes itself, or does not resolve on API 28, while it is off.
				b.openSettings.setup(R.string.debug_app_open_about, Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
			}

			DebugAppState.NOT_SELECTED, DebugAppState.NOT_SELECTED_OPTIONS_UNKNOWN -> {
				val optionsUnknown = state == DebugAppState.NOT_SELECTED_OPTIONS_UNKNOWN
				b.intro.html(R.string.debug_app_intro)
				b.step1.html(if (optionsUnknown) R.string.debug_app_step_open_dev_unknown else R.string.debug_app_step_open_dev)
				b.step2.html(R.string.debug_app_step_select)
				b.drawing1.setImageResource(R.drawable.debug_app_dev_options)
				b.drawing1.contentDescription = getString(R.string.cd_debug_app_dev_options)
				b.step3.html(R.string.debug_app_step_pick, label, targetPackage)
				b.step4.html(R.string.debug_app_step_back_4)
				b.note.html(R.string.debug_app_remember)
				b.openSettings.setup(R.string.debug_app_open_dev, developerOptions(KEY_DEBUG_APP))
			}

			DebugAppState.WAIT_FOR_DEBUGGER_ON -> {
				b.intro.html(R.string.debug_app_wait_intro)
				b.step1.html(R.string.debug_app_step_open_dev)
				b.step2.html(R.string.debug_app_step_wait_off)
				b.drawing1.isVisible = false
				b.step3.html(R.string.debug_app_step_back_3)
				b.drawing2.isVisible = false
				b.step4.isVisible = false
				b.note.isVisible = false
				b.openSettings.setup(R.string.debug_app_open_dev, developerOptions(KEY_WAIT_FOR_DEBUGGER))
			}

			DebugAppState.SELECTED -> {
				b.intro.html(R.string.debug_app_selected, label, targetPackage)
				listOf(b.step1, b.step2, b.step3, b.step4, b.drawing1, b.drawing2, b.openSettings).forEach {
					it.isVisible = false
				}
				b.note.html(R.string.debug_app_remember)
			}
		}
	}

	private fun appLabel(pkg: String): String =
		try {
			packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
		} catch (e: PackageManager.NameNotFoundException) {
			log.warn("No label for {}", pkg, e)
			pkg
		}

	private fun TextView.html(
		@StringRes id: Int,
		vararg args: String,
	) {
		val escaped = args.map { TextUtils.htmlEncode(it) }.toTypedArray()
		text = HtmlCompat.fromHtml(getString(id, *escaped), HtmlCompat.FROM_HTML_MODE_LEGACY)
	}

	private fun com.google.android.material.button.MaterialButton.setup(
		@StringRes label: Int,
		intent: Intent,
	) {
		intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
		setText(label)
		isVisible = intent.resolveActivity(packageManager) != null
		setOnClickListener {
			try {
				startActivity(intent)
			} catch (e: ActivityNotFoundException) {
				// The steps stay; only the shortcut goes.
				log.warn("Cannot open {}", intent.action, e)
				isVisible = false
			}
		}
	}

	companion object {
		const val EXTRA_PACKAGE = "org.appdevforall.codeonthego.debug.PACKAGE"
		const val EXTRA_REQUEST = "org.appdevforall.codeonthego.debug.REQUEST"

		private val log = LoggerFactory.getLogger(DebugAppActivity::class.java)

		private const val KEY_DEBUG_APP = "debug_app"
		private const val KEY_WAIT_FOR_DEBUGGER = "wait_for_debugger"

		// Stock Settings reads the key only from the Bundle (pie through 14) and then scrolls to the item
		// and highlights it; the top-level extra covers newer builds.
		private const val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
		private const val EXTRA_SHOW_FRAGMENT_ARGUMENTS = ":settings:show_fragment_args"

		private fun developerOptions(key: String) =
			Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
				.putExtra(EXTRA_FRAGMENT_ARG_KEY, key)
				.putExtra(EXTRA_SHOW_FRAGMENT_ARGUMENTS, bundleOf(EXTRA_FRAGMENT_ARG_KEY to key))
	}
}
