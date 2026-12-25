package org.appdevforall.codeonthego.fragments

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.PopupWindow
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.roomData.recentproject.RecentProject
import org.appdevforall.codeonthego.roomData.recentproject.RecentProjectRoomDatabase
import org.appdevforall.codeonthego.ui.ProjectInfoBottomSheet
import org.appdevforall.codeonthego.utils.canonicalProjectLocation
import org.appdevforall.codeonthego.viewmodel.MainViewModel
import org.appdevforall.codeonthego.viewmodel.RecentProjectsViewModel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.GlobalContext.startKoin
import org.koin.core.context.GlobalContext.stopKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/**
 * "Info" in a project's menu reads the database in the background and shows the sheet afterwards, so
 * another tap, or the app going to the background, can land between the two. [holdReads] keeps that
 * gap open, so the order of events does not depend on timing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = RecentProjectsInfoSheetTest.TestApp::class)
class RecentProjectsInfoSheetTest {
	open class TestApp : BaseApplication()

	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var controller: ActivityController<AppCompatActivity>
	private lateinit var fragment: RecentProjectsFragment
	private lateinit var database: RecentProjectRoomDatabase
	private val readsReleased = CountDownLatch(1)
	private val uncaught = mutableListOf<Throwable>()
	private var previousHandler: Thread.UncaughtExceptionHandler? = null
	private var startedKoin = false

	@Before
	fun setUp() {
		val binding = module { viewModel { MainViewModel() } }
		val existing = GlobalContext.getOrNull()
		if (existing == null) {
			startedKoin = true
			startKoin { modules(binding) }
		} else {
			existing.loadModules(listOf(binding))
		}

		controller = Robolectric.buildActivity(AppCompatActivity::class.java)
		val activity = controller.get()
		activity.setTheme(R.style.Theme_AndroidIDE)
		controller.setup()

		val viewModel = ViewModelProvider(activity)[RecentProjectsViewModel::class.java]
		// Skip the scan of the device's projects folder.
		viewModel.didBootstrap = true
		insertProject(viewModel)

		fragment = RecentProjectsFragment()
		activity.supportFragmentManager
			.beginTransaction()
			.add(android.R.id.content, fragment)
			.commitNow()
		viewModel.loadProjects()
		waitUntil { menuButton() != null }

		// What the app's main thread would crash with.
		previousHandler = Thread.currentThread().uncaughtExceptionHandler
		Thread.currentThread().setUncaughtExceptionHandler { _, e -> uncaught += e }
	}

	@After
	fun tearDown() {
		readsReleased.countDown()
		Thread.currentThread().uncaughtExceptionHandler = previousHandler
		if (startedKoin) stopKoin()
	}

	@Test
	fun `one tap on Info opens one sheet`() {
		openMenu().infoItem().tap()
		settle()

		assertThat(uncaught).isEmpty()
		assertThat(sheets()).hasSize(1)
	}

	@Test
	fun `a double tap on Info opens one sheet`() {
		val menu = openMenu()
		val info = menu.infoItem()

		// Both taps are queued before the first click is handled, the worst case for the menu.
		info.tap()
		info.tap()
		settle()

		assertThat(menu.isShowing).isFalse()
		assertThat(uncaught).isEmpty()
		assertThat(sheets()).hasSize(1)
	}

	@Test
	fun `choosing Info again before the first sheet is shown opens one sheet`() {
		holdReads()
		openMenu().infoItem().performClick()
		openMenu().infoItem().performClick()
		assertThat(sheets()).isEmpty()

		readsReleased.countDown()
		settle()

		assertThat(uncaught).isEmpty()
		assertThat(sheets()).hasSize(1)
	}

	@Test
	fun `leaving the app before the sheet is shown does not crash`() {
		holdReads()
		openMenu().infoItem().performClick()
		controller.pause().stop().saveInstanceState(Bundle())
		assertThat(sheets()).isEmpty()

		readsReleased.countDown()
		settle(expectSheet = false)

		uncaught.firstOrNull()?.let { throw AssertionError("The main thread crashed", it) }
	}

	private fun insertProject(viewModel: RecentProjectsViewModel) {
		val application = ApplicationProvider.getApplicationContext<Application>()
		database = RecentProjectRoomDatabase.getDatabase(application, viewModel.viewModelScope)
		val dao = database.recentProjectDao()
		runBlocking {
			dao.deleteAll()
			dao.insert(
				RecentProject(
					location = tempFolder.newFolder("App").canonicalProjectLocation(),
					name = "App",
					createdAt = "0",
					lastModified = "0",
				),
			)
		}
	}

	/** Fills the database's threads until [readsReleased]. */
	private fun holdReads() = repeat(16) { database.queryExecutor.execute { readsReleased.await() } }

	private fun menuButton(): View? = fragment.view?.findViewById(R.id.menu)

	private fun openMenu(): PopupWindow {
		assertWithMessage("menu button click").that(menuButton()!!.performClick()).isTrue()
		return shadowOf(ApplicationProvider.getApplicationContext<Application>()).latestPopupWindow
	}

	private fun PopupWindow.infoItem(): View = contentView.findViewById(R.id.menu_info)

	/** Sends the touch through the menu's window, as the system does. */
	private fun View.tap() {
		val root = rootView
		val spec = View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST)
		if (!isLaidOut) {
			root.measure(spec, spec)
			root.layout(0, 0, root.measuredWidth, root.measuredHeight)
		}
		val position = IntArray(2).also { getLocationInWindow(it) }
		val x = position[0] + width / 2f
		val y = position[1] + height / 2f
		val now = SystemClock.uptimeMillis()
		for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
			val event = MotionEvent.obtain(now, now, action, x, y, 0)
			assertWithMessage("touch handled").that(root.dispatchTouchEvent(event)).isTrue()
			event.recycle()
		}
	}

	private fun sheets() =
		controller
			.get()
			.supportFragmentManager
			.fragments
			.filterIsInstance<ProjectInfoBottomSheet>()

	/** Lets the reads finish and their results be delivered. */
	private fun settle(expectSheet: Boolean = true) {
		if (expectSheet) waitUntil { sheets().isNotEmpty() || uncaught.isNotEmpty() }
		repeat(20) {
			Thread.sleep(30)
			shadowOf(Looper.getMainLooper()).idle()
		}
	}

	private fun waitUntil(condition: () -> Boolean) {
		val deadline = System.nanoTime() + 10_000_000_000
		do {
			shadowOf(Looper.getMainLooper()).idle()
			if (condition()) return
			Thread.sleep(10)
		} while (System.nanoTime() < deadline)
		throw AssertionError("Timed out")
	}
}
