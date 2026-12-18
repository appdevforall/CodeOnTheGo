package org.appdevforall.codeonthego.activities

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.compose.ui.platform.ComposeView
import org.appdevforall.codeonthego.app.IDEActivity
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.viewmodels.ExternalFileInstallViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel

/**
 * Trampoline activity that receives a `.cgp`/`.cgt` file opened from outside the app (e.g. an
 * email attachment) or handed over by the editor's Install action for a `.cgt` tab (via a
 * FileProvider Uri, see `templateInstallIntent`), prompts to install it, and finishes - it has no
 * content of its own beyond the dialogs [ExternalFileInstallScreen] shows.
 *
 * `singleTask` (manifest) + [onNewIntent] collapse a rapid double-tap on the same file
 * into this one instance/ViewModel, where [ExternalFileInstallViewModel]'s `receivedUriGate`
 * already dedupes by Uri - without it, `standard` launch mode would spin up a second
 * Activity+ViewModel pair minting an independent temp file, which `PluginManagerViewModel`'s
 * path-based dedup guard can't recognize as the same source.
 */
class ExternalFileInstallActivity : IDEActivity() {
	private val viewModel: ExternalFileInstallViewModel by viewModel()

	override fun bindLayout(): View =
		ComposeView(this).apply {
			setContent { ExternalFileInstallScreen(viewModel) }
		}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		// Instant Hide (ADFA-40): a file opened while disguised must not start an install.
		if (InstantHide.redirectIfHidden(this)) return
		handleIntent()
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		if (InstantHide.redirectIfHidden(this)) return
		setIntent(intent)
		handleIntent()
	}

	private fun handleIntent() {
		val uri = intent?.data
		if (uri == null) {
			finish()
			return
		}

		// No savedInstanceState guard here: onReceived() is idempotent per ViewModel instance
		// (a rotation, or a re-delivered intent via onNewIntent, keeps the same instance, so this
		// is a no-op there), and calling it unconditionally means a process-death-recreated
		// instance - which starts fresh and would otherwise never see the restored intent's data -
		// still gets processed.
		viewModel.onReceived(uri)
	}
}
