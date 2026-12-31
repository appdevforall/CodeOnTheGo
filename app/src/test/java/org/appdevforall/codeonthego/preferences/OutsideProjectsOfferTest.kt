package org.appdevforall.codeonthego.preferences

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.app.OutsideDeletes
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.security.SecureShredder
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
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The offer to delete the projects outside the projects folder lives in dialogs, which a recreated
 * screen loses. It must come back until the user answers it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = OutsideProjectsOfferTest.TestApp::class)
class OutsideProjectsOfferTest {
	open class TestApp : BaseApplication()

	class Screen : AppCompatActivity() {
		override fun onCreate(savedInstanceState: Bundle?) {
			setTheme(com.google.android.material.R.style.Theme_Material3_DayNight)
			super.onCreate(savedInstanceState)
		}
	}

	@get:Rule
	val tmp = TemporaryFolder()

	private lateinit var saved: suspend (Context) -> List<File>
	private var queries = 0
	private var answers = 0

	@Before
	fun setUp() {
		saved = OutsideProjectsOffer.findOutside
		OutsideProjectsOffer.findOutside = {
			queries++
			listOf(File("/sdcard/Work/App"))
		}
		SecurityPreferences.instantWipeEnabled = true
	}

	@After
	fun tearDown() {
		OutsideProjectsOffer.findOutside = saved
		// Each test leaves its screens alive; the next starts with no offer up.
		OutsideProjectsOffer.settle()
		androidx.preference.PreferenceManager
			.getDefaultSharedPreferences(ApplicationProvider.getApplicationContext())
			.edit()
			.clear()
			.commit()
	}

	@Test
	fun `an offer the screen lost before it was answered is shown again`() {
		val first = Robolectric.buildActivity(Screen::class.java).setup()
		OutsideProjectsOffer.show(first.get()) { answers++ }
		val lost = awaitOffer(previous = null)
		// A dark-mode change recreates the screen; its dialog goes with it, unanswered.
		first.pause().stop().destroy()

		OutsideProjectsOffer.showIfPending(screen()) { answers++ }

		assertThat(awaitOffer(previous = lost).isShowing).isTrue()
		assertThat(answers).isEqualTo(0)
	}

	@Test
	fun `an answered offer is not shown again`() {
		OutsideProjectsOffer.show(screen()) { answers++ }
		(awaitOffer(previous = null) as AlertDialog).getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()

		OutsideProjectsOffer.showIfPending(screen()) { answers++ }
		drain()

		assertThat(answers).isEqualTo(1)
		assertThat(queries).isEqualTo(1)
	}

	@Test
	fun `a screen that builds its preferences twice shows one offer`() {
		val screen = screen()
		OutsideProjectsOffer.show(screen) { answers++ }
		OutsideProjectsOffer.showIfPending(screen) { answers++ }
		awaitOffer(previous = null)
		drain()

		assertThat(queries).isEqualTo(1)
	}

	@Test
	fun `another Settings screen takes the offer over`() {
		OutsideProjectsOffer.show(screen()) { answers++ }
		val first = awaitOffer(previous = null)

		// The first screen may be out of sight in another task.
		OutsideProjectsOffer.showIfPending(screen()) { answers++ }
		val second = awaitOffer(previous = first)

		assertThat(first.isShowing).isFalse()
		assertThat(second.isShowing).isTrue()
		assertThat(answers).isEqualTo(0)
	}

	@Test
	fun `a screen whose query ends after another took the offer over shows nothing`() {
		val slow = CountDownLatch(1)
		val first = screen()
		// Keyed on the screen, not the call order: the two queries run on IO threads in either order.
		OutsideProjectsOffer.findOutside = { context ->
			if (context === first) slow.await(5, TimeUnit.SECONDS)
			listOf(File("/sdcard/Work/App"))
		}
		OutsideProjectsOffer.show(first) { answers++ }
		OutsideProjectsOffer.showIfPending(screen()) { answers++ }
		val second = awaitOffer(previous = null)

		slow.countDown()
		drain()

		assertThat(ShadowDialog.getShownDialogs().filter { it.isShowing }).containsExactly(second)
		assertThat(answers).isEqualTo(0)
	}

	@Test
	fun `an offer with no screen to show on is not left pending`() {
		val app = ApplicationProvider.getApplicationContext<Context>()
		OutsideProjectsOffer.show(app) { answers++ }

		OutsideProjectsOffer.showIfPending(app) { answers++ }

		assertThat(answers).isEqualTo(1)
	}

	@Test
	fun `projects the user deletes are listed for the wipe while they go`() {
		val work = tmp.newFolder("Work").also { File(it, "App.kt").writeText("secret") }
		OutsideProjectsOffer.findOutside = { listOf(work) }
		val context = ApplicationProvider.getApplicationContext<Context>()
		val listed = CopyOnWriteArrayList<File>()
		mockkObject(SecureShredder)
		every { SecureShredder.shredTree(any(), any(), any()) } answers {
			listed += OutsideDeletes.pending(context)
			callOriginal()
		}
		try {
			OutsideProjectsOffer.show(screen()) { answers++ }
			val offer = awaitOffer(previous = null) as AlertDialog
			offer.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
			(awaitOffer(previous = offer) as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
			repeat(500) {
				shadowOf(Looper.getMainLooper()).idle()
				if (answers > 0) return@repeat
				Thread.sleep(10)
			}
		} finally {
			unmockkObject(SecureShredder)
		}

		assertThat(answers).isEqualTo(1)
		assertThat(listed).contains(work)
		assertThat(work.exists()).isFalse()
		assertThat(OutsideDeletes.pending(context)).isEmpty()
	}

	@Test
	fun `a project that is a link goes with the folder it names, which the offer shows`() {
		val folder = tmp.newFolder("Documents", "Foo").also { File(it, "App.kt").writeText("secret") }
		val link = Files.createSymbolicLink(File(tmp.root, "Foo").toPath(), folder.toPath()).toFile()
		OutsideProjectsOffer.findOutside = { listOf(link) }

		OutsideProjectsOffer.show(screen()) { answers++ }
		val offer = awaitOffer(previous = null) as AlertDialog
		val shown = offer.findViewById<TextView>(android.R.id.message)?.text.toString()
		offer.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		(awaitOffer(previous = offer) as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		repeat(500) {
			shadowOf(Looper.getMainLooper()).idle()
			if (answers > 0) return@repeat
			Thread.sleep(10)
		}

		assertThat(shown).contains(folder.canonicalPath)
		assertThat(folder.exists()).isFalse()
		assertThat(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS)).isFalse()
	}

	@Test
	fun `a link changed between the dialogs and the delete deletes the folder shown, not its new one`() {
		val shown = tmp.newFolder("Documents", "Foo").also { File(it, "App.kt").writeText("secret") }
		val other = tmp.newFolder("Keep").also { File(it, "Notes.txt").writeText("mine") }
		val link = Files.createSymbolicLink(File(tmp.root, "Foo").toPath(), shown.toPath()).toFile()
		OutsideProjectsOffer.findOutside = { listOf(link) }

		OutsideProjectsOffer.show(screen()) { answers++ }
		val offer = awaitOffer(previous = null) as AlertDialog
		Files.delete(link.toPath())
		Files.createSymbolicLink(link.toPath(), other.toPath())
		offer.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		(awaitOffer(previous = offer) as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		repeat(500) {
			shadowOf(Looper.getMainLooper()).idle()
			if (answers > 0) return@repeat
			Thread.sleep(10)
		}

		assertThat(answers).isEqualTo(1)
		assertThat(shown.exists()).isFalse()
		assertThat(File(other, "Notes.txt").exists()).isTrue()
	}

	@Test
	fun `a project outside the projects folder counts as open in its first sync, and not once closed`() {
		val saved = OutsideProjectsOffer.editorUp
		val manager = mockk<IProjectManager>(relaxed = true)
		every { manager.projectDirPath } returns "/sdcard/Work/App"
		// No workspace until the first sync ends, and none once the project closes (F2133).
		every { manager.workspace } returns null
		mockkObject(IProjectManager.Companion)
		every { IProjectManager.getInstance() } returns manager
		try {
			OutsideProjectsOffer.editorUp = { true }
			assertThat(OutsideProjectsOffer.openProjectOutside()).isEqualTo(File("/sdcard/Work/App"))

			// The terminal's home is the wipe's to empty.
			every { manager.projectDirPath } returns File(ApplicationProvider.getApplicationContext<Context>().filesDir, "home/App").path
			assertThat(OutsideProjectsOffer.openProjectOutside()).isNull()
			every { manager.projectDirPath } returns "/sdcard/Work/App"

			OutsideProjectsOffer.editorUp = { false }
			assertThat(OutsideProjectsOffer.openProjectOutside()).isNull()
		} finally {
			OutsideProjectsOffer.editorUp = saved
			unmockkObject(IProjectManager.Companion)
		}
	}

	@Test
	fun `a pending offer is not shown once Instant Wipe is off`() {
		SecurityPreferences.instantWipeOfferPending = true
		SecurityPreferences.instantWipeEnabled = false

		OutsideProjectsOffer.showIfPending(screen()) { answers++ }
		drain()

		assertThat(queries).isEqualTo(0)
	}

	private fun screen(): Screen = Robolectric.buildActivity(Screen::class.java).setup().get()

	// Gives a query that should not have started time to run, so a negative check can fail.
	private fun drain() {
		repeat(30) {
			shadowOf(Looper.getMainLooper()).idle()
			Thread.sleep(10)
		}
	}

	// The Recents query runs off the main thread; the dialog shows once its answer reaches the main looper.
	private fun awaitOffer(previous: Dialog?): Dialog {
		repeat(500) {
			shadowOf(Looper.getMainLooper()).idle()
			ShadowDialog.getLatestDialog()?.takeIf { it !== previous && it.isShowing }?.let { return it }
			Thread.sleep(10)
		}
		error("The offer was not shown")
	}
}
