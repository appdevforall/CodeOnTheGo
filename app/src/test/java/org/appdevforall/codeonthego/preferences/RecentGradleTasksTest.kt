package org.appdevforall.codeonthego.preferences

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.preferences.internal.BuildPreferences
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RecentGradleTasksTest {
	@Before
	fun setUp() {
		System.setProperty("androidide.test.mode", "true")
		BaseApplication.baseInstance.prefManager.remove(BuildPreferences.RECENT_GRADLE_TASKS)
	}

	@Test
	fun `nothing is recent before the first run`() {
		assertThat(BuildPreferences.recentGradleTasks).isEmpty()
	}

	@Test
	fun `running a task again moves it to the front instead of listing it twice`() {
		BuildPreferences.addRecentGradleTasks(listOf(":app:clean", ":app:assembleDebug"))
		BuildPreferences.addRecentGradleTasks(listOf(":app:lint"))
		BuildPreferences.addRecentGradleTasks(listOf(":app:assembleDebug"))

		assertThat(BuildPreferences.recentGradleTasks)
			.containsExactly(":app:assembleDebug", ":app:lint", ":app:clean")
			.inOrder()
	}

	@Test
	fun `clearing forgets every recent task`() {
		BuildPreferences.addRecentGradleTasks(listOf(":app:clean", ":app:lint"))
		BuildPreferences.clearRecentGradleTasks()

		assertThat(BuildPreferences.recentGradleTasks).isEmpty()
	}

	@Test
	fun `the oldest tasks are forgotten beyond ten`() {
		(1..12).forEach { BuildPreferences.addRecentGradleTasks(listOf(":app:task$it")) }

		assertThat(BuildPreferences.recentGradleTasks)
			.containsExactlyElementsIn((12 downTo 3).map { ":app:task$it" })
			.inOrder()
	}
}
