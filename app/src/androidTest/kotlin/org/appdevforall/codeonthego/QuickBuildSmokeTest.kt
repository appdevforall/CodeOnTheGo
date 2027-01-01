package org.appdevforall.codeonthego

import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiSelector
import com.kaspersky.kaspresso.testcases.api.testcase.TestCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.activities.LauncherActivity
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider
import org.appdevforall.codeonthego.helper.FakeInstalledPackages
import org.appdevforall.codeonthego.helper.ensureOnHomeScreenBeforeCreateProject
import org.appdevforall.codeonthego.helper.readExperimentsFile
import org.appdevforall.codeonthego.helper.selectProjectTemplate
import org.appdevforall.codeonthego.helper.setAccessibilityEditText
import org.appdevforall.codeonthego.helper.setExperimentsForTest
import org.appdevforall.codeonthego.helper.waitForMainHomeOrEditorUi
import org.appdevforall.codeonthego.helper.writeExperimentsFile
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.quickbuild.AndroidInstalledPackages
import org.appdevforall.codeonthego.screens.ErrorBannerScreen.assertErrorBannerShown
import org.appdevforall.codeonthego.screens.ErrorBannerScreen.dismissErrorBannerViaButton
import org.appdevforall.codeonthego.screens.ErrorBannerScreen.dismissErrorBannerViaSwipe
import org.appdevforall.codeonthego.screens.ErrorBannerScreen.dismissErrorBannerViaTapOnBar
import org.appdevforall.codeonthego.screens.HomeScreen.clickCreateProjectHomeScreen
import org.appdevforall.codeonthego.screens.ProjectSettingsScreen.clickCreateProjectProjectSettings
import org.appdevforall.codeonthego.screens.ProjectSettingsScreen.setProjectName
import org.appdevforall.codeonthego.screens.QuickBuildScreen.acceptClobberConfirm
import org.appdevforall.codeonthego.screens.QuickBuildScreen.assertClobberConfirmShown
import org.appdevforall.codeonthego.screens.QuickBuildScreen.assertQuickBuildButtonShown
import org.appdevforall.codeonthego.screens.QuickBuildScreen.assertQuickBuildButtonShowsStop
import org.appdevforall.codeonthego.screens.QuickBuildScreen.declineClobberConfirm
import org.appdevforall.codeonthego.screens.QuickBuildScreen.dismissFirstBuildNoticeIfShown
import org.appdevforall.codeonthego.screens.QuickBuildScreen.dismissQuickBuildDropdown
import org.appdevforall.codeonthego.screens.QuickBuildScreen.longPressOpensQuickBuildDropdown
import org.appdevforall.codeonthego.screens.QuickBuildScreen.restartSessionViaDropdown
import org.appdevforall.codeonthego.screens.QuickBuildScreen.tapQuickBuildButton
import org.appdevforall.codeonthego.utils.Experiment
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.cotg.quickbuild.domain.session.QuickBuildStatus
import org.appdevforall.cotg.quickbuild.service.provision.InstalledPackages
import org.appdevforall.cotg.quickbuild.service.provision.QuickBuildClobberCheck
import org.appdevforall.cotg.quickbuild.service.session.QuickBuildSessionManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import java.util.concurrent.atomic.AtomicBoolean

private const val EDITOR_OPEN_TIMEOUT_MS = 60_000L
private const val PACKAGE_FIELD_TIMEOUT_MS = 3_000L

// First sync on a cold daemon has been measured past 5 minutes on CI emulators
// (see InitializationProjectAndCancelingBuildScenario); same ceiling here.
private const val PROJECT_INIT_TIMEOUT_MS = 15 * 60 * 1000L
private const val PROJECT_INIT_POLL_MS = 1_000L

private const val SESSION_START_TIMEOUT_MS = 60_000L
private const val STOP_AFFORDANCE_TIMEOUT_MS = 15_000L
private const val SESSION_TEARDOWN_TIMEOUT_MS = 120_000L
private const val INSTALLER_DIALOG_CHECK_MS = 2_000L

/** How long a teardown gets to land before a restart is judged to have stopped the session. */
private const val RESTART_SETTLE_MS = 8_000L

private const val BANNER_MESSAGE = "Quick Build smoke: injected error banner"

/**
 * Kaspresso smoke for the Quick Build surfaces added by ADFA-4128:
 * - the lightning-bolt toolbar action (via [org.appdevforall.codeonthego.screens.QuickBuildScreen])
 *   and its long-press split-button dropdown;
 * - the indefinite error banner (the surface `userMessages` renders through `flashError`)
 *   and its three dismiss paths: Dismiss button, tap-anywhere, swipe;
 * - the confirm-on-switch ("proxy app rebuild / reinstall") dialog, driven through
 *   [EditorHandlerActivity.awaitQuickBuildClobberConfirmed] with a fake
 *   [InstalledPackages] so it renders deterministically without installing anything;
 * - a real tap on the button: the session leaves Idle (status -> Provisioning) and the
 *   button flips to the stop affordance, then the dropdown's "Restart session" restarts it
 *   rather than stopping it (T15) before the step tears it down for real.
 *
 * Determinism notes: the banner and dialog steps drive state seams directly (no build
 * runs, nothing installs). The tap step starts a REAL provisioning proxy app build; the test
 * only asserts the status flip and then restarts the session, so the build never runs to
 * completion. Residual flakiness risk: if provisioning fails within the assertion window
 * (broken toolchain on the test device), the status lands on Failed instead of
 * Provisioning and the step fails - that is a genuine signal, not noise. The project-sync
 * wait mirrors the 15-minute ceiling the existing init scenario uses.
 *
 * Runs after [EndToEndTest] in [OrderedTestSuite]: assumes onboarding is complete.
 */
@RunWith(AndroidJUnit4::class)
class QuickBuildSmokeTest : TestCase() {
	private val targetContext
		get() = InstrumentationRegistry.getInstrumentation().targetContext

	private var originalExperimentsFile: String? = null

	private val fakePackages = FakeInstalledPackages()
	private var clobberCheckOverridden = false

	@Test
	fun test_quickBuildSurfaces() =
		before {
			// The toolbar action only registers when experiments are enabled. Snapshot
			// the pre-test flag state so the after-block restores it - a dev device may
			// legitimately have experiments enabled outside this test.
			originalExperimentsFile = readExperimentsFile()
			// The error banner step taps and swipes the bar, which is its own experiment.
			setExperimentsForTest(Experiment.QUICK_BUILD, Experiment.ERROR_BAR_TOUCH_DISMISS)
			// On an already-provisioned device, OnboardingActivity skips its async
			// JDK-distribution reload in test mode (onResume), so isSetupCompleted()
			// would stay false and the app would park on the welcome slide forever.
			// Load synchronously up front; harmless when run after EndToEndTest.
			IJdkDistributionProvider.getInstance().loadDistributions()
		}.after {
			writeExperimentsFile(originalExperimentsFile)
			// Leave no live session behind: harmless no-op from Idle.
			runCatching { GlobalContext.get().get<QuickBuildSessionManager>().restartSession() }
			if (clobberCheckOverridden) {
				// Re-bind the real PackageManager-backed check so later tests see
				// production behavior instead of the fake.
				loadKoinModules(
					module {
						single { QuickBuildClobberCheck(AndroidInstalledPackages(targetContext)) }
					},
				)
			}
		}.run {
			step("Launch app") {
				ActivityScenario.launch(LauncherActivity::class.java)
				waitForMainHomeOrEditorUi(device.uiDevice)
			}

			ensureOnHomeScreenBeforeCreateProject()

			step("Create project") {
				clickCreateProjectHomeScreen()
			}
			selectProjectTemplate("Select Empty Activity template", R.string.template_empty)
			// qb- prefix: on-device automation may only create qb-* project dirs.
			setProjectName("qb-smoke")
			step("Fix the auto-derived package name (hyphen is not a valid package char)") {
				// appNameToPackageName derives "com.example.qb-smoke", which fails the
				// PACKAGE constraint and silently blocks the Create button. Overwrite it.
				val d = device.uiDevice
				val derived = d.findObject(UiSelector().text("com.example.qb-smoke"))
				check(derived.waitForExists(PACKAGE_FIELD_TIMEOUT_MS)) { "Auto-derived package field not found" }
				setAccessibilityEditText("com.example.qb-smoke", "com.example.qbsmoke", "package name")
				d.waitForIdle()
			}
			clickCreateProjectProjectSettings()

			dismissFirstBuildNoticeIfShown()
			assertQuickBuildButtonShown(EDITOR_OPEN_TIMEOUT_MS)
			longPressOpensQuickBuildDropdown()
			dismissQuickBuildDropdown()

			step("Indefinite error banner renders and dismisses three ways") {
				// Drives the exact surface QuickBuildSessionManager.userMessages renders
				// through (ProjectHandlerActivity collects it into flashError). Injected
				// directly so the step needs no real build failure.
				val activity = resumedEditorActivity()
				activity.flashError(BANNER_MESSAGE)
				assertErrorBannerShown(BANNER_MESSAGE)
				dismissErrorBannerViaButton(BANNER_MESSAGE)

				activity.flashError(BANNER_MESSAGE)
				assertErrorBannerShown(BANNER_MESSAGE)
				dismissErrorBannerViaTapOnBar(BANNER_MESSAGE)

				activity.flashError(BANNER_MESSAGE)
				assertErrorBannerShown(BANNER_MESSAGE)
				dismissErrorBannerViaSwipe(BANNER_MESSAGE)
			}

			step("Wait for project sync (real applicationId available)") {
				// The clobber gate needs the selected variant's applicationId, which only
				// exists after the project's Gradle sync completes. Same ceiling as the
				// existing init scenario; polls a state seam instead of UI text.
				val deadline = System.currentTimeMillis() + PROJECT_INIT_TIMEOUT_MS
				var appId: String? = null
				while (System.currentTimeMillis() < deadline && appId == null) {
					appId =
						runCatching {
							IProjectManager
								.getInstance()
								.getAndroidAppModules()
								.firstOrNull()
								?.getSelectedVariant()
								?.mainArtifact
								?.applicationId
						}.getOrNull()
							?.takeIf { it.isNotBlank() }
					if (appId == null) {
						Thread.sleep(PROJECT_INIT_POLL_MS)
					}
				}
				check(appId != null) { "Project sync never produced an applicationId" }
			}

			step("Proxy app rebuild / reinstall confirm renders and honors decline then accept") {
				// Override the clobber check with a fake occupant so the dialog is
				// reachable without actually installing anything under the real id.
				loadKoinModules(module { single<QuickBuildClobberCheck> { QuickBuildClobberCheck(fakePackages) } })
				clobberCheckOverridden = true
				fakePackages.installed = true

				val activity = resumedEditorActivity()
				val instrumentation = InstrumentationRegistry.getInstrumentation()
				val confirmed = AtomicBoolean(false)

				instrumentation.runOnMainSync {
					activity.lifecycleScope.launch(Dispatchers.Main.immediate) {
						if (activity.awaitQuickBuildClobberConfirmed()) confirmed.set(true)
					}
				}
				assertClobberConfirmShown()
				declineClobberConfirm()
				assertFalse("Decline must not run the confirmed continuation", confirmed.get())

				instrumentation.runOnMainSync {
					activity.lifecycleScope.launch(Dispatchers.Main.immediate) {
						if (activity.awaitQuickBuildClobberConfirmed()) confirmed.set(true)
					}
				}
				assertClobberConfirmShown()
				acceptClobberConfirm()
				instrumentation.waitForIdleSync()
				assertTrue("Accept must run the confirmed continuation", confirmed.get())
			}

			step("Tap starts a session: status flips and the button becomes stop") {
				// Fake reads "slot empty": the tap must proceed without a confirm.
				fakePackages.installed = false
				val sessionManager = GlobalContext.get().get<QuickBuildSessionManager>()

				tapQuickBuildButton()
				val status =
					runBlocking {
						withTimeout(SESSION_START_TIMEOUT_MS) {
							sessionManager.status.first { it !is QuickBuildStatus.Hidden }
						}
					}
				assertTrue(
					"Tap must start provisioning; status was $status",
					status is QuickBuildStatus.Provisioning,
				)
				assertQuickBuildButtonShowsStop(STOP_AFFORDANCE_TIMEOUT_MS)
			}

			step("Restart session restarts the session rather than stopping it") {
				val sessionManager = GlobalContext.get().get<QuickBuildSessionManager>()
				restartSessionViaDropdown()

				// T15's defect, at the level it actually lived: the menu item was wired to the
				// teardown-only entry point, so the control dropped the session to Hidden - and
				// since Hidden and a settled session share the READY tone, the toolbar icon did
				// not change either. Bryan read the whole thing as a no-op. A restart must leave
				// a build running, so give the teardown time to land and then require one.
				val settled =
					runBlocking {
						withTimeoutOrNull(RESTART_SETTLE_MS) {
							sessionManager.status.first { it is QuickBuildStatus.Hidden }
						}
					}
				assertNull("Restart session stopped the session instead of restarting it", settled)
				assertTrue(
					"Restart session left no build running; status was ${sessionManager.status.value}",
					sessionManager.status.value is QuickBuildStatus.Provisioning,
				)
				assertQuickBuildButtonShowsStop(STOP_AFFORDANCE_TIMEOUT_MS)

				// Now stop it for real, so the scenario does not leave a Gradle build running.
				sessionManager.restartSession()
				runBlocking {
					withTimeout(SESSION_TEARDOWN_TIMEOUT_MS) {
						sessionManager.status.first { it is QuickBuildStatus.Hidden }
					}
				}
				// Defensive: if provisioning raced far enough to fire the proxy-app
				// install confirm (prebuild already warm), dismiss the system dialog.
				val d = device.uiDevice
				val installer =
					d.findObject(
						UiSelector().packageNameMatches(".*packageinstaller.*|.*permissioncontroller.*"),
					)
				if (installer.waitForExists(INSTALLER_DIALOG_CHECK_MS)) {
					val cancel = d.findObject(UiSelector().textMatches("(?i)cancel"))
					if (cancel.exists()) cancel.click() else d.pressBack()
				}
			}
		}

	private fun resumedEditorActivity(): EditorHandlerActivity =
		device.activities.getResumed() as? EditorHandlerActivity
			?: error("Resumed activity is not the editor")
}
