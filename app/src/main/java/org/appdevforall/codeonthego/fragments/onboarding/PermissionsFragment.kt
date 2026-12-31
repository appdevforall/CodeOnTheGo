/*
 *  This file is part of AndroidIDE.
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

package org.appdevforall.codeonthego.fragments.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import androidx.recyclerview.widget.RecyclerView
import com.github.appintro.SlidePolicy
import com.github.appintro.SlideSelectionListener
import com.google.android.material.button.MaterialButton
import com.itsaky.androidide.buildinfo.BuildInfo
import io.sentry.Sentry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.activities.OnboardingActivity
import org.appdevforall.codeonthego.adapters.onboarding.OnboardingPermissionsAdapter
import org.appdevforall.codeonthego.app.DeviceProtectedApplicationLoader
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.assets.SetupProgress
import org.appdevforall.codeonthego.assets.SetupStep
import org.appdevforall.codeonthego.assets.SetupStepProgress
import org.appdevforall.codeonthego.assets.SetupStepStatus
import org.appdevforall.codeonthego.databinding.LayoutDialogPrivacyConsentBinding
import org.appdevforall.codeonthego.databinding.LayoutOnboardingPermissionsBinding
import org.appdevforall.codeonthego.databinding.LayoutSetupStepItemBinding
import org.appdevforall.codeonthego.documentation.OffDeviceRequests
import org.appdevforall.codeonthego.events.InstallationEvent
import org.appdevforall.codeonthego.flashbar.Flashbar
import org.appdevforall.codeonthego.preferences.internal.StatPreferences
import org.appdevforall.codeonthego.preferences.internal.TelemetryConsent
import org.appdevforall.codeonthego.utils.DialogUtils
import org.appdevforall.codeonthego.utils.FeatureFlags
import org.appdevforall.codeonthego.utils.OverlayPermissionGuide
import org.appdevforall.codeonthego.utils.PermissionsHelper
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashSuccess
import org.appdevforall.codeonthego.utils.isAtLeastR
import org.appdevforall.codeonthego.utils.isTestMode
import org.appdevforall.codeonthego.utils.showErrorBar
import org.appdevforall.codeonthego.utils.viewLifecycleScope
import org.appdevforall.codeonthego.utils.viewLifecycleScopeOrNull
import org.appdevforall.codeonthego.viewmodel.InstallationState
import org.appdevforall.codeonthego.viewmodel.InstallationViewModel
import org.slf4j.LoggerFactory

/**
 * @author Akash Yadav
 */
class PermissionsFragment :
	OnboardingFragment(),
	SlidePolicy,
	SlideSelectionListener {
	var adapter: OnboardingPermissionsAdapter? = null
	private val viewModel: InstallationViewModel by activityViewModels()
	private var permissionsBinding: LayoutOnboardingPermissionsBinding? = null
	private var recyclerView: RecyclerView? = null
	private var finishButton: MaterialButton? = null
	private var errorBar: Flashbar? = null
	private lateinit var pulseAnimation: Animation

	private val storagePermissionRequestLauncher =
		registerForActivityResult(
			ActivityResultContracts.RequestMultiplePermissions(),
		) {
			onPermissionsUpdated()
		}

	private val settingsTogglePermissionRequestLauncher =
		registerForActivityResult(
			ActivityResultContracts.StartActivityForResult(),
		) {
			onPermissionsUpdated()
		}

	private val permissions by lazy {
		PermissionsHelper.getRequiredPermissions(requireContext())
	}

	private var privacyDialog: AlertDialog? = null
	private var consentResolutionJob: Job? = null
	private var isSlideSelected = false

	companion object {
		private val logger = LoggerFactory.getLogger(PermissionsFragment::class.java)

		private var awaitingOverlayGrantResult = false

		@JvmStatic
		fun newInstance(context: Context): PermissionsFragment =
			PermissionsFragment().apply {
				arguments =
					Bundle().apply {
						putCharSequence(
							KEY_ONBOARDING_TITLE,
							context.getString(R.string.onboarding_title_permissions),
						)
						putCharSequence(
							KEY_ONBOARDING_SUBTITLE,
							context.getString(R.string.onboarding_subtitle_permissions, context.getString(R.string.app_name)),
						)
					}
			}
	}

	override fun createContentView(
		parent: ViewGroup,
		attachToParent: Boolean,
	) {
		permissionsBinding = LayoutOnboardingPermissionsBinding.inflate(layoutInflater, parent, attachToParent)
		permissionsBinding?.let { b ->
			recyclerView = b.onboardingItems
			finishButton = b.finishInstallationButton
			pulseAnimation = AnimationUtils.loadAnimation(requireContext(), R.anim.pulse_animation)

			b.onboardingItems.adapter = createAdapter()

			b.finishInstallationButton.setOnClickListener {
				if (viewModel.state.value is InstallationState.InstallationPending) {
					onPermissionsUpdated()
					return@setOnClickListener
				}
				startIdeSetup()
			}
		}
	}

	override fun onViewCreated(
		view: View,
		savedInstanceState: Bundle?,
	) {
		super.onViewCreated(view, savedInstanceState)
		observeViewModelState()
		observeViewModelEvents()
		val allGranted = PermissionsHelper.areAllPermissionsGranted(requireContext())
		viewModel.onPermissionsUpdated(allGranted)
	}

	override fun onResume() {
		super.onResume()
		(activity as? OnboardingActivity)?.setOnboardingChromeVisible(false)
		onPermissionsUpdated()
		if (isSlideSelected) {
			showPrivacyDialogIfNeeded()
		}
	}

	override fun onPause() {
		(activity as? OnboardingActivity)?.setOnboardingChromeVisible(true)
		super.onPause()
	}

	private fun observeViewModelState() {
		viewLifecycleScope.launch {
			viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
				launch { viewModel.installationProgress.collect(::showSetupProgress) }
				viewModel.state.collect { state ->
					handleState(state)
				}
			}
		}
	}

	private fun observeViewModelEvents() {
		viewLifecycleScope.launch {
			viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
				viewModel.events.collect { event ->
					when (event) {
						is InstallationEvent.ShowError -> {
							showError(event.message)
						}

						is InstallationEvent.InstallationResultEvent -> {}
					}
				}
			}
		}
	}

	private fun handleState(state: InstallationState) {
		showSetupPanel(state is InstallationState.Installing || state is InstallationState.InstallationComplete)
		when (state) {
			is InstallationState.InstallationPending -> {
				disableFinishButton()
			}

			is InstallationState.InstallationGranted -> {
				enableFinishButton()
			}

			is InstallationState.Installing -> {
				disableFinishButton()
				// The bar has no time limit and would cover the setup panel.
				errorBar?.dismiss()
				errorBar = null
			}

			is InstallationState.InstallationComplete -> {
				finishButton?.text = getString(R.string.finish_installation)
				activity?.flashSuccess(getString(R.string.ide_setup_complete, getString(R.string.app_name)))
				(activity as? OnboardingActivity)?.navigateToMain()
			}

			is InstallationState.InstallationError -> {
				enableFinishButton()
				finishButton?.text = getString(R.string.finish_installation)
				if (!viewModel.isFailureShown) {
					viewModel.isFailureShown = true
					showError(state.errorMessage)
				}
			}
		}
	}

	private fun showError(message: String) {
		errorBar?.dismiss()
		errorBar = activity?.showErrorBar(message)
	}

	override fun onDestroyView() {
		super.onDestroyView()
		// The bar goes away with the activity. If the user had not dismissed it, the next one shows it again.
		if (errorBar?.let { it.isShown() || it.isShowing() } == true) {
			viewModel.isFailureShown = false
		}
		errorBar = null
		privacyDialog?.dismiss()
		privacyDialog = null
		consentResolutionJob = null
		permissionsBinding = null
		recyclerView = null
		finishButton = null
	}

	private fun createAdapter(): RecyclerView.Adapter<*> =
		OnboardingPermissionsAdapter(
			permissions,
			this::requestPermission,
		).also { this.adapter = it }

	private fun onPermissionsUpdated() {
		permissions.forEach { it.isGranted = PermissionsHelper.isPermissionGranted(requireContext(), it.permission) }
		recyclerView?.adapter = createAdapter()
		handlePostOverlayPermissionState()
		// The startup read fails with EACCES until storage access is granted, so read the flags again.
		// App scope: leaving onboarding must not cancel the read.
		if (PermissionsHelper.isStoragePermissionGranted(requireContext())) {
			IDEApplication.instance.coroutineScope.launch { FeatureFlags.refresh() }
		}

		val allGranted = PermissionsHelper.areAllPermissionsGranted(requireContext())
		viewModel.onPermissionsUpdated(allGranted)
	}

	private fun handlePostOverlayPermissionState() {
		if (!awaitingOverlayGrantResult) {
			return
		}
		awaitingOverlayGrantResult = false

		viewLifecycleScope.launch {
			viewLifecycleOwner.withResumed {
				if (!PermissionsHelper.canDrawOverlays(requireContext())) {
					OverlayPermissionGuide.showRestrictedSettingsDialog(requireContext())
				}
			}
		}
	}

	private fun startIdeSetup() {
		viewLifecycleScope.launch {
			val shouldProceed = viewModel.checkStorageAndNotify(requireContext())
			if (!shouldProceed) {
				return@launch
			}

			if (viewModel.isSetupCompleteAsync()) {
				(activity as? OnboardingActivity)?.navigateToMain()
				return@launch
			}

			viewModel.startIdeSetup(requireContext())
		}
	}

	private fun showSetupPanel(show: Boolean) {
		val panel = permissionsBinding ?: return
		panel.setupProgress.root.isVisible = show
		panel.onboardingItems.isVisible = !show
		panel.finishInstallationButton.isVisible = !show

		val arguments = requireArguments()
		binding.onboardingTitle.text =
			if (show) getString(R.string.setup_title, getString(R.string.app_name)) else arguments.getCharSequence(KEY_ONBOARDING_TITLE)
		binding.onboardingSubtitle.text =
			if (show) getString(R.string.setup_subtitle) else arguments.getCharSequence(KEY_ONBOARDING_SUBTITLE)

		// The permissions list fills what the title leaves and scrolls inside it. The panel takes
		// its full height instead, so at a large font scale the whole page scrolls. The landscape and
		// tablet layouts hold the container in a LinearLayout that already scrolls.
		(binding.contentContainer.layoutParams as? ConstraintLayout.LayoutParams)?.let { params ->
			params.height = if (show) ViewGroup.LayoutParams.WRAP_CONTENT else 0
			params.verticalBias = if (show) 0f else 1f
			binding.contentContainer.layoutParams = params
		}

		panel.setupProgress.elapsed.apply {
			if (show) {
				base = viewModel.setupStartedAt
				start()
			} else {
				stop()
			}
		}
	}

	private fun showSetupProgress(progress: SetupProgress?) {
		val panel = permissionsBinding?.setupProgress ?: return
		if (progress == null) {
			// Nothing reported yet. After a failure the panel still holds the last attempt's progress.
			panel.percent.text = null
			panel.progressBar.progress = 0
			panel.steps.removeAllViews()
			panel.lastStepNote.isVisible = false
			return
		}

		panel.percent.text = getString(R.string.setup_percent, progress.percent)
		panel.progressBar.setProgressCompat(progress.percent, true)

		if (panel.steps.childCount == 0) {
			repeat(progress.steps.size) { LayoutSetupStepItemBinding.inflate(layoutInflater, panel.steps, true) }
		}
		progress.steps.forEachIndexed { index, item ->
			showSetupStep(LayoutSetupStepItemBinding.bind(panel.steps.getChildAt(index)), item)
		}

		val lastStepRunning = progress.steps.all { it.status == SetupStepStatus.DONE || it.step == SetupStep.TERMINAL_CONFIGURE }
		panel.lastStepNote.isVisible = lastStepRunning
	}

	private fun showSetupStep(
		row: LayoutSetupStepItemBinding,
		item: SetupStepProgress,
	) {
		val isRunning = item.status == SetupStepStatus.RUNNING
		row.done.isVisible = item.status == SetupStepStatus.DONE
		row.running.isVisible = isRunning
		row.title.setText(item.step.title)
		row.title.typeface = Typeface.create(row.title.typeface, if (isRunning) Typeface.BOLD else Typeface.NORMAL)
		row.files.isVisible = item.fileCount > 0
		row.files.text = getString(R.string.setup_files, item.filesDone, item.fileCount)
	}

	private fun requestPermission(permission: String) {
		when (permission) {
			Manifest.permission_group.STORAGE -> {
				requestStoragePermission()
			}

			Manifest.permission.REQUEST_INSTALL_PACKAGES -> {
				requestSettingsTogglePermission(
					Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
				)
			}

			Manifest.permission.SYSTEM_ALERT_WINDOW -> {
				requestOverlayPermission()
			}

			Manifest.permission.POST_NOTIFICATIONS -> {
				requestSettingsTogglePermission(
					Settings.ACTION_APP_NOTIFICATION_SETTINGS,
					setData = false,
				)
			}
		}
	}

	private fun requestOverlayPermission() {
		val state = PermissionsHelper.getOverlayPermissionState(requireContext())

		when (state) {
			PermissionsHelper.OverlayPermissionState.UNSUPPORTED -> {
				flashError(getString(R.string.permission_overlay_unsupported_hint))
			}

			PermissionsHelper.OverlayPermissionState.REQUESTABLE -> {
				awaitingOverlayGrantResult = requestSettingsTogglePermission(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
			}

			PermissionsHelper.OverlayPermissionState.GRANTED -> {}
		}
	}

	private fun requestStoragePermission() {
		if (isAtLeastR()) {
			requestSettingsTogglePermission(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
			return
		}

		storagePermissionRequestLauncher.launch(
			arrayOf(
				Manifest.permission.READ_EXTERNAL_STORAGE,
				Manifest.permission.WRITE_EXTERNAL_STORAGE,
			),
		)
	}

	private fun requestSettingsTogglePermission(
		action: String,
		setData: Boolean = true,
	): Boolean {
		val intent = Intent(action)
		intent.putExtra(Settings.EXTRA_APP_PACKAGE, BuildInfo.PACKAGE_NAME)
		if (setData) {
			intent.setData(Uri.fromParts("package", BuildInfo.PACKAGE_NAME, null))
		}
		return try {
			settingsTogglePermissionRequestLauncher.launch(intent)
			true
		} catch (err: Throwable) {
			logger.error("Failed to launch settings with intent {}", intent, err)
			flashError(getString(R.string.err_no_activity_to_handle_action, action))
			false
		}
	}

	override val isPolicyRespected: Boolean
		get() = permissions.all { it.isOptional || it.isGranted } && viewModel.isSetupComplete()

	override fun onUserIllegallyRequestedNextPage() {
		if (!permissions.all { it.isOptional || it.isGranted }) {
			showError(getString(R.string.msg_grant_permissions))
		} else if (!viewModel.isSetupComplete()) {
			showError(getString(R.string.msg_complete_ide_setup))
		}
	}

	override fun onSlideSelected() {
		isSlideSelected = true
		showPrivacyDialogIfNeeded()
	}

	override fun onSlideDeselected() {
		isSlideSelected = false
	}

	private fun showPrivacyDialogIfNeeded() {
		if (privacyDialog != null || consentResolutionJob?.isActive == true) {
			return
		}

		val scope = viewLifecycleScopeOrNull ?: return
		consentResolutionJob =
			scope.launch {
				val consent = withContext(Dispatchers.IO) { StatPreferences.telemetryConsent }
				if (consent == TelemetryConsent.UNSET && privacyDialog == null) {
					showPrivacyDialog()
				}
			}
	}

	private fun showPrivacyDialog() {
		val builder = DialogUtils.newMaterialDialogBuilder(requireContext())

		// Inflate from the builder's themed context so the dialog-scoped attributes the
		// layout refers to (body text style, preferred padding) resolve.
		val binding = LayoutDialogPrivacyConsentBinding.inflate(LayoutInflater.from(builder.context))

		// getText keeps the <i> spans that getString would strip, so fill the app name in by hand.
		val appName = getString(org.appdevforall.codeonthego.resources.R.string.app_name)
		val privacyMessage =
			SpannableStringBuilder(getText(org.appdevforall.codeonthego.resources.R.string.privacy_disclosure_message))
		val appNameToken = "%1\$s"
		var tokenAt = privacyMessage.indexOf(appNameToken)
		while (tokenAt >= 0) {
			privacyMessage.replace(tokenAt, tokenAt + appNameToken.length, appName)
			tokenAt = privacyMessage.indexOf(appNameToken, tokenAt + appName.length)
		}
		binding.privacyMessage.text = privacyMessage

		val dialog =
			builder
				.setTitle(org.appdevforall.codeonthego.resources.R.string.privacy_disclosure_title)
				.setView(binding.root)
				.setCancelable(false)
				.create()

		binding.privacyAccept.setOnClickListener {
			StatPreferences.telemetryConsent = TelemetryConsent.GRANTED
			DeviceProtectedApplicationLoader.onTelemetryConsentGranted(IDEApplication.instance)
			OffDeviceRequests.setOffline(false)
			dialog.dismiss()
		}

		binding.privacyDecline.setOnClickListener {
			StatPreferences.telemetryConsent = TelemetryConsent.DECLINED
			Sentry.close()
			dialog.dismiss()
		}

		privacyDialog = dialog
		dialog.show()
	}

	private fun enableFinishButton() {
		finishButton?.isEnabled = true
		if (!isTestMode()) {
			finishButton?.startAnimation(pulseAnimation)
		}
	}

	private fun disableFinishButton() {
		finishButton?.isEnabled = false
		finishButton?.clearAnimation()
	}
}
