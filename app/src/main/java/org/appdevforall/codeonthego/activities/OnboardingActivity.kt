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

package org.appdevforall.codeonthego.activities

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.widget.ImageButton
import androidx.activity.viewModels
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.github.appintro.AppIntro2
import com.github.appintro.AppIntroPageTransformerType
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.termux.shared.android.PackageUtils
import com.termux.shared.markdown.MarkdownUtils
import com.termux.shared.termux.TermuxConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.FeedbackButtonManager
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.R.string
import org.appdevforall.codeonthego.app.configuration.IDEBuildConfigProvider
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.fragments.onboarding.GreetingFragment
import org.appdevforall.codeonthego.fragments.onboarding.OnboardingInfoFragment
import org.appdevforall.codeonthego.fragments.onboarding.PermissionsFragment
import org.appdevforall.codeonthego.models.JdkDistribution
import org.appdevforall.codeonthego.preferences.internal.prefManager
import org.appdevforall.codeonthego.tasks.doAsyncWithProgress
import org.appdevforall.codeonthego.ui.themes.IThemeManager
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.PermissionsHelper
import org.appdevforall.codeonthego.utils.isAtLeastV
import org.appdevforall.codeonthego.utils.isSystemInDarkMode
import org.appdevforall.codeonthego.utils.isTestMode
import org.appdevforall.codeonthego.utils.resolveAttr
import org.appdevforall.codeonthego.viewmodel.InstallationState
import org.appdevforall.codeonthego.viewmodel.InstallationViewModel
import org.slf4j.LoggerFactory

class OnboardingActivity : AppIntro2() {
	private val installationViewModel: InstallationViewModel by viewModels()
	private var listJdkInstallationsJob: Job? = null
	private lateinit var feedbackButton: FloatingActionButton
	private var feedbackButtonManager: FeedbackButtonManager? = null
	private lateinit var nextButton: ImageButton
	private lateinit var pulseAnimation: Animation

	companion object {
		private val logger = LoggerFactory.getLogger(OnboardingActivity::class.java)
		private const val KEY_ARCHCONFIG_WARNING_IS_SHOWN =
			"ide.archConfig.experimentalWarning.isShown"
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		IThemeManager.getInstance().applyTheme(this)

		super.onCreate(savedInstanceState)

		WindowCompat.getInsetsController(this.window, this.window.decorView).apply {
			isAppearanceLightStatusBars = !isSystemInDarkMode()
			isAppearanceLightNavigationBars = !isSystemInDarkMode()
		}

		if (isAtLeastV()) {
			ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { view, insets ->
				view.setBackgroundColor(resolveAttr(R.attr.colorSurface))
				insets
			}
		} else {
			@Suppress("DEPRECATION")
			window.statusBarColor = resolveAttr(R.attr.colorSurface)
		}

		if (tryNavigateToMainIfSetupIsCompleted()) {
			return
		}

		setSwipeLock(true)
		setTransformer(AppIntroPageTransformerType.Fade)
		setProgressIndicator()
		showStatusBar(true)
		setupFeedbackButton()
		isIndicatorEnabled = true
		isWizardMode = true

		nextButton = findViewById(R.id.next)
		pulseAnimation = AnimationUtils.loadAnimation(this, R.anim.pulse_animation)

		addSlide(GreetingFragment())

		if (!PackageUtils.isCurrentUserThePrimaryUser(this)) {
			val errorMessage =
				getString(
					string.bootstrap_error_not_primary_user_message,
					MarkdownUtils.getMarkdownCodeForString(
						TermuxConstants.TERMUX_PREFIX_DIR_PATH,
						false,
					),
				)
			addSlide(
				OnboardingInfoFragment.newInstance(
					getString(string.title_unsupported_user),
					errorMessage,
					R.drawable.ic_alert,
					ContextCompat.getColor(this, R.color.color_error),
				),
			)
			return
		}

		if (isInstalledOnSdCard()) {
			val errorMessage =
				getString(
					string.bootstrap_error_installed_on_portable_sd,
					MarkdownUtils.getMarkdownCodeForString(
						TermuxConstants.TERMUX_PREFIX_DIR_PATH,
						false,
					),
				)
			addSlide(
				OnboardingInfoFragment.newInstance(
					getString(string.title_install_location_error),
					errorMessage,
					R.drawable.ic_alert,
					ContextCompat.getColor(this, R.color.color_error),
				),
			)
			return
		}

		if (!checkDeviceSupported()) {
			return
		}

		if (isSetupRunning || !PermissionsHelper.areAllPermissionsGranted(this) || !checkToolsIsInstalled()) {
			addSlide(PermissionsFragment.newInstance(this))
		}
	}

	private fun setupFeedbackButton() {
		val contentRootView = findViewById<View>(android.R.id.content)
		contentRootView.viewTreeObserver.addOnGlobalLayoutListener(
			object :
				ViewTreeObserver.OnGlobalLayoutListener {
				override fun onGlobalLayout() {
					contentRootView.viewTreeObserver.removeOnGlobalLayoutListener(this)

					val appIntroContainer: ConstraintLayout? = findViewById(R.id.background)
					if (appIntroContainer != null) {
						// Reuse the shared feedback FAB definition (size, icon, elevation) so this
						// matches every other screen (ADFA-2686); only positioning is set here.
						feedbackButton =
							(
								layoutInflater.inflate(
									R.layout.feedback_fab,
									appIntroContainer,
									false,
								) as FloatingActionButton
							).apply {
								layoutParams =
									ConstraintLayout
										.LayoutParams(
											ConstraintLayout.LayoutParams.WRAP_CONTENT,
											ConstraintLayout.LayoutParams.WRAP_CONTENT,
										).apply {
											startToStart = ConstraintLayout.LayoutParams.PARENT_ID
											bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
											val marginInPx =
												resources.getDimensionPixelSize(R.dimen.feedback_fab_margin)
											setMargins(marginInPx, marginInPx, marginInPx, marginInPx)
										}
							}

						appIntroContainer.addView(feedbackButton)
						feedbackButtonManager =
							FeedbackButtonManager(
								activity = this@OnboardingActivity,
								feedbackFab = feedbackButton,
							)
						feedbackButtonManager?.setupDraggableFab()
					} else {
						logger.error("Could not find AppIntro2 container to add FAB.")
					}
				}
			},
		)
	}

	override fun onResume() {
		super.onResume()

		if (!isTestMode()) {
			lifecycleScope.launch {
				reloadJdkDistInfo {
					tryNavigateToMainIfSetupIsCompleted()
				}
			}
		}
	}

	override fun onDonePressed(currentFragment: Fragment?) {
		if (!IDEBuildConfigProvider.getInstance().supportsCpuAbi()) {
			finishAffinity()
			return
		}

		tryNavigateToMainIfSetupIsCompleted()
	}

	fun setOnboardingChromeVisible(visible: Boolean) {
		isIndicatorEnabled = visible
		isButtonsEnabled = visible
	}

	override fun onPageSelected(position: Int) {
		super.onPageSelected(position)

		when {
			!nextButton.isVisible -> nextButton.clearAnimation()
			!isTestMode() && nextButton.animation == null -> nextButton.startAnimation(pulseAnimation)
		}
	}

	private fun checkToolsIsInstalled(): Boolean =
		IJdkDistributionProvider.getInstance().installedDistributions.isNotEmpty() &&
			Environment.ANDROID_HOME.exists()

	// Deliberately the provider's loaded list, not isIdeSetupComplete()'s on-disk check: this screen
	// can afford to wait for a validated JDK (it calls loadDistributions() itself when the list is
	// empty, a few lines below) and should not hand over to MainActivity until one is really usable.
	// The deep-link gate asks the weaker on-disk question because it runs on a cold-start main
	// thread and cannot wait -- see SetupState.kt.
	private fun isSetupCompleted(): Boolean =
		!isSetupRunning &&
			checkToolsIsInstalled() &&
			PermissionsHelper.areAllPermissionsGranted(this)

	internal fun navigateToMain() {
		// Both onResume and PermissionsFragment come here when setup has ended.
		if (isFinishing) return
		startActivity(Intent(this, MainActivity::class.java))
		finish()
	}

	internal fun tryNavigateToMainIfSetupIsCompleted(): Boolean {
		if (isSetupCompleted()) {
			navigateToMain()
			return true
		}

		return false
	}

	// The JDK and the SDK are in place minutes before setup ends, so their presence alone would hand
	// over to MainActivity while the terminal is still being configured.
	private val isSetupRunning: Boolean
		get() = installationViewModel.state.value is InstallationState.Installing

	private suspend fun reloadJdkDistInfo(distConsumer: (List<JdkDistribution>) -> Unit) {
		val distributionProvider = IJdkDistributionProvider.getInstance()
		val currentDistributions = distributionProvider.installedDistributions
		if (currentDistributions.isNotEmpty()) {
			distConsumer(currentDistributions)
			return
		}

		if (listJdkInstallationsJob?.isActive == true) {
			return
		}

		listJdkInstallationsJob =
			doAsyncWithProgress(
				Dispatchers.Default,
				configureFlashbar = { builder, _ ->
					builder.message(string.please_wait)
				},
			) { _, _ ->
				distributionProvider.loadDistributions()
				withContext(Dispatchers.Main) {
					if (!isFinishing && !isDestroyed) {
						distConsumer(distributionProvider.installedDistributions)
					}
				}
			}.also {
				it?.invokeOnCompletion {
					listJdkInstallationsJob = null
				}
			}
	}

	private fun isInstalledOnSdCard(): Boolean {
		// noinspection SdCardPath
		return PackageUtils.isAppInstalledOnExternalStorage(this) &&
			TermuxConstants.TERMUX_FILES_DIR_PATH !=
			filesDir.absolutePath
				.replace("^/data/user/0/".toRegex(), "/data/data/")
	}

	private fun checkDeviceSupported(): Boolean {
		val configProvider = IDEBuildConfigProvider.getInstance()

		if (!configProvider.supportsCpuAbi()) {
			// TODO JMT figure out how to build v8a and/or x64_86
//            addSlide(
//                OnboardingInfoFragment.newInstance(
//                    getString(string.title_unsupported_device),
//                    getString(
//                        string.msg_unsupported_device,
//                        configProvider.cpuArch.abi,
//                        configProvider.deviceArch.abi
//                    ),
//                    R.drawable.ic_alert,
//                    ContextCompat.getColor(this, R.color.color_error)
//                )
//            )
//            return false
			return true
		}

		if (configProvider.cpuArch != configProvider.deviceArch) {
			// IDE's build flavor is NOT the primary arch of the device
			// warn the user
			if (!archConfigExperimentalWarningIsShown()) {
				// TODO JMT get build to support v8a and/or x86_64
//                addSlide(
//                    OnboardingInfoFragment.newInstance(
//                        getString(string.title_experiment_flavor),
//                        getString(
//                            string.msg_experimental_flavor,
//                            configProvider.cpuArch.abi,
//                            configProvider.deviceArch.abi
//                        ),
//                        R.drawable.ic_alert,
//                        ContextCompat.getColor(this, R.color.color_warning)
//                    )
//                )
				prefManager.putBoolean(KEY_ARCHCONFIG_WARNING_IS_SHOWN, true)
			}
		}

		return true
	}

	private fun archConfigExperimentalWarningIsShown() = prefManager.getBoolean(KEY_ARCHCONFIG_WARNING_IS_SHOWN, false)
}
