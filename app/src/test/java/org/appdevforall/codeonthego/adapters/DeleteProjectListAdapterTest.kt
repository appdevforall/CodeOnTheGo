package org.appdevforall.codeonthego.adapters

import android.app.Activity
import android.app.Application
import android.content.Context
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import android.widget.TextView
import androidx.cardview.widget.CardView
import com.google.android.material.color.MaterialColors
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.models.Checkable
import org.appdevforall.codeonthego.models.ProjectFile
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A project picked for deletion is marked in red with an X, so the user can see at a glance
 * which projects they are about to delete (ADFA-6317).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class DeleteProjectListAdapterTest {
	private lateinit var context: Context
	private var errorContainer = 0

	@Before
	fun setUp() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		context = ContextThemeWrapper(activity, R.style.Theme_AndroidIDE_Material3)
		errorContainer = MaterialColors.getColor(context, com.google.android.material.R.attr.colorErrorContainer, "")
	}

	private fun row(checked: Boolean): CardView {
		val project = Checkable(checked, ProjectFile("/sdcard/CodeOnTheGoProjects/WeatherNow", "1", "1"))
		val adapter = DeleteProjectListAdapter(listOf(project), {}, { true })
		val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
		adapter.onBindViewHolder(holder, 0)
		return holder.itemView as CardView
	}

	private fun CardView.badge() = findViewById<TextView>(R.id.icon)

	@Test
	fun givenASelectedProject_whenItsRowIsShown_thenTheRowIsRedWithAnX() {
		val row = row(checked = true)

		assertThat(row.cardBackgroundColor.defaultColor).isEqualTo(errorContainer)
		assertThat(row.badge().text.toString()).isEmpty()
	}

	@Test
	fun givenAnUnselectedProject_whenItsRowIsShown_thenTheRowShowsItsInitials() {
		val row = row(checked = false)

		assertThat(row.cardBackgroundColor.defaultColor).isNotEqualTo(errorContainer)
		assertThat(row.badge().text.toString()).isEqualTo("WE")
	}

	@Test
	fun givenAnUnselectedProject_whenTappedTwice_thenItsRowIsMarkedAndThenUnmarked() {
		val row = row(checked = false)

		row.performClick()
		assertThat(row.cardBackgroundColor.defaultColor).isEqualTo(errorContainer)
		assertThat(row.badge().text.toString()).isEmpty()

		row.performClick()
		assertThat(row.cardBackgroundColor.defaultColor).isNotEqualTo(errorContainer)
		assertThat(row.badge().text.toString()).isEqualTo("WE")
	}
}
