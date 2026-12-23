package org.appdevforall.codeonthego.preferences

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.CredentialProtectedApplicationLoader
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.preferences.internal.StatPreferences
import org.appdevforall.codeonthego.preferences.internal.TelemetryConsent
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
		androidx.preference.PreferenceManager
			.getDefaultSharedPreferences(ApplicationProvider.getApplicationContext())
			.edit()
			.clear()
			.commit()
	}

	private fun arm(): Screen {
		val screen = Robolectric.buildActivity(Screen::class.java).setup().get()
		InstantWipe().onCreateView(screen).callChangeListener(true)
		val warning = awaitDialog(null)
		(warning as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()
		return screen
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
	fun `turning Instant Wipe on stops a clone outside the projects folder, and says which and why once it has ended`() {
		val outside = RunningClones.start("https://example.com/secret.git", tmp.newFolder("Work"), allowed = { true })
		val inside = RunningClones.start("https://example.com/app.git", File(Environment.PROJECTS_DIR, "App"), allowed = { true })
		try {
			val before = ShadowDialog.getLatestDialog()

			arm()

			assertThat(outside.stopped).isTrue()
			assertThat(inside.stopped).isFalse()
			// The notice waits for the clone to have deleted what it wrote.
			val early = ShadowDialog.getShownDialogs().filter { it !== before && it.isShowing && it.message().contains("secret.git") }
			assertThat(early).isEmpty()

			outside.ended.complete(Unit)
			val notice = awaitDialog(before) { it.message().contains("secret.git") }
			assertThat(notice.message()).contains(outside.dir.path)
		} finally {
			RunningClones.end(outside)
			RunningClones.end(inside)
		}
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
