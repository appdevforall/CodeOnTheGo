package org.appdevforall.codeonthego.preferences

import android.app.Dialog
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.CredentialProtectedApplicationLoader
import org.appdevforall.codeonthego.app.OutsideDeletes
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.preferences.internal.StatPreferences
import org.appdevforall.codeonthego.preferences.internal.TelemetryConsent
import org.appdevforall.codeonthego.security.DisguiseLink
import org.appdevforall.codeonthego.security.WiperLink
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.viewmodel.RunningClones
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** What turning Instant Wipe on in Settings does once the user confirms it (ADFA-6510). */
@RunWith(RobolectricTestRunner::class)
@Config(application = InstantWipeArmingTest.TestApp::class)
class InstantWipeArmingTest {
	open class TestApp : BaseApplication()

	class Screen : AppCompatActivity() {
		override fun onCreate(savedInstanceState: Bundle?) {
			setTheme(com.google.android.material.R.style.Theme_Material3_DayNight)
			super.onCreate(savedInstanceState)
		}
	}

	@get:Rule
	val tmp = TemporaryFolder()

	private val savedProjectsDir = Environment.PROJECTS_DIR
	private lateinit var savedFindOutside: suspend (android.content.Context) -> List<File>

	@Before
	fun setUp() {
		System.setProperty("androidide.test.mode", "true")
		Environment.PROJECTS_DIR = tmp.newFolder("Projects")
		savedFindOutside = OutsideProjectsOffer.findOutside
		OutsideProjectsOffer.findOutside = { emptyList() }
		StatPreferences.telemetryConsent = TelemetryConsent.GRANTED
	}

	@After
	fun tearDown() {
		Environment.PROJECTS_DIR = savedProjectsDir
		OutsideProjectsOffer.findOutside = savedFindOutside
		OutsideProjectsOffer.settle()
		WiperLink.unbind(ApplicationProvider.getApplicationContext())
		androidx.preference.PreferenceManager
			.getDefaultSharedPreferences(ApplicationProvider.getApplicationContext())
			.edit()
			.clear()
			.commit()
		DisguiseLink.update(ApplicationProvider.getApplicationContext())
	}

	private fun arm(): Screen {
		val screen = Robolectric.buildActivity(Screen::class.java).setup().get()
		InstantWipe().onCreateView(screen).callChangeListener(true)
		val warning = awaitDialog(null)
		(warning as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()
		return screen
	}

	private fun armingWarning(screenReader: Boolean): Dialog {
		val screen = Robolectric.buildActivity(Screen::class.java).setup().get()
		shadowOf(screen.getSystemService(AccessibilityManager::class.java)).setTouchExplorationEnabled(screenReader)
		val before = ShadowDialog.getShownDialogs().size
		assertThat(InstantWipe().onCreateView(screen).callChangeListener(true)).isFalse()
		val warning = awaitDialog(null)
		assertThat(ShadowDialog.getShownDialogs()).hasSize(before + 1)
		assertThat(SecurityPreferences.instantWipeEnabled).isFalse()
		return warning
	}

	@Test
	fun `with a screen reader on, the one warning before Instant Wipe turns on says the circle may not work`() {
		val warning = armingWarning(screenReader = true)

		assertThat(warning.message()).contains("the circle may not work")
		assertThat(warning.message()).contains("There is no confirmation and no undo")

		(warning as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()
		assertThat(SecurityPreferences.instantWipeEnabled).isTrue()
	}

	@Test
	fun `with no screen reader, the warning before Instant Wipe turns on does not mention one`() {
		assertThat(armingWarning(screenReader = false).message()).doesNotContain("screen reader")
	}

	@Test
	fun `turning Instant Wipe on turns telemetry off`() {
		arm()

		assertThat(SecurityPreferences.instantWipeEnabled).isTrue()
		assertThat(StatPreferences.telemetryConsent).isEqualTo(TelemetryConsent.DECLINED)
	}

	@Test
	fun `turning Instant Wipe on erases the crash log`() {
		val log = CredentialProtectedApplicationLoader.crashLog().apply { writeText("/sdcard/Work/App/Secret.kt") }

		arm()

		val deadline = System.currentTimeMillis() + 5_000
		while (log.exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
		assertThat(log.exists()).isFalse()
	}

	@Test
	fun `turning Instant Wipe on stops a clone outside the projects folder, and says which and why at once`() {
		val outside = RunningClones.start("https://example.com/secret.git", tmp.newFolder("Work"), allowed = { true })
		val inside = RunningClones.start("https://example.com/app.git", File(Environment.PROJECTS_DIR, "App"), allowed = { true })
		try {
			val before = ShadowDialog.getLatestDialog()

			arm()

			assertThat(outside.stopped).isTrue()
			assertThat(inside.stopped).isFalse()
			// The notice does not wait for the clone's delete to end: Settings may be gone by then.
			assertThat(outside.ended.isCompleted).isFalse()
			val notice = awaitDialog(before) { it.message().contains("secret.git") }
			assertThat(notice.message()).contains(outside.dir.path)
			assertThat(notice.message()).contains("is deleting the files that the clone wrote")
		} finally {
			RunningClones.end(outside)
			RunningClones.end(inside)
		}
	}

	@Test
	fun `turning Instant Wipe on leaves a clone into the terminal's home, which the wipe empties, running`() {
		val app = ApplicationProvider.getApplicationContext<android.content.Context>()
		val clone = RunningClones.start("https://example.com/app.git", File(app.filesDir, "home/App"), allowed = { true })
		try {
			arm()

			assertThat(clone.stopped).isFalse()
		} finally {
			RunningClones.end(clone)
		}
	}

	@Test
	fun `turning Instant Wipe on loads the wiper, and turning it off lets it go`() {
		val screen = arm()
		assertThat(WiperLink.bound).isTrue()

		InstantWipe().onCreateView(screen).callChangeListener(false)

		assertThat(WiperLink.bound).isFalse()
	}

	@Test
	fun `the game's process stays loaded while either feature is on`() {
		// Without it Instant Hide won't turn on.
		shadowOf(ApplicationProvider.getApplicationContext<android.content.Context>().packageManager)
			.setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND, true)
		val screen = Robolectric.buildActivity(Screen::class.java).setup().get()
		InstantHide().onCreateView(screen).callChangeListener(true)
		assertThat(DisguiseLink.bound).isTrue()
		InstantHide().onCreateView(screen).callChangeListener(false)
		assertThat(DisguiseLink.bound).isFalse()

		arm()
		assertThat(DisguiseLink.bound).isTrue()
		InstantHide().onCreateView(screen).callChangeListener(true)
		InstantHide().onCreateView(screen).callChangeListener(false)
		assertThat(DisguiseLink.bound).isTrue()

		InstantWipe().onCreateView(screen).callChangeListener(false)

		assertThat(DisguiseLink.bound).isFalse()
	}

	@Test
	fun `turning Instant Wipe off clears the list of deletes for the wipe to finish`() {
		val context = ApplicationProvider.getApplicationContext<android.content.Context>()
		val screen = arm()

		OutsideDeletes.during(context, listOf(File("/sdcard/Work/App"))) {
			InstantWipe().onCreateView(screen).callChangeListener(false)
		}
		runCatching { OutsideDeletes.during(context, listOf(File("/sdcard/Work/Other"))) { error("cut short") } }
		InstantWipe().onCreateView(screen).callChangeListener(false)

		assertThat(SecurityPreferences.instantWipeEnabled).isFalse()
		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}

	private fun Dialog.message(): String = findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()

	private fun awaitDialog(
		previous: Dialog?,
		matches: (Dialog) -> Boolean = { true },
	): Dialog {
		repeat(500) {
			shadowOf(Looper.getMainLooper()).idle()
			ShadowDialog
				.getShownDialogs()
				.lastOrNull { it !== previous && it.isShowing && matches(it) }
				?.let { return it }
			Thread.sleep(10)
		}
		error("No dialog was shown")
	}
}
