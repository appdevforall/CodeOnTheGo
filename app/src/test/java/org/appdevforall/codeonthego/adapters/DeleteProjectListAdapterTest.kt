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
import org.robolectric.Shadows.shadowOf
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
	private var onErrorContainer = 0

	@Before
	fun setUp() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		context = ContextThemeWrapper(activity, R.style.Theme_AndroidIDE_Material3)
		errorContainer = MaterialColors.getColor(context, com.google.android.material.R.attr.colorErrorContainer, "")
		onErrorContainer = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnErrorContainer, "")
	}

	private fun row(checked: Boolean): CardView {
		val project = Checkable(checked, ProjectFile("/sdcard/CodeOnTheGoProjects/WeatherNow", "1", "1"))
		val adapter = DeleteProjectListAdapter(listOf(project), {}, { true })
		val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
		adapter.onBindViewHolder(holder, 0)
		return holder.itemView as CardView
	}

	private fun CardView.badge() = findViewById<TextView>(R.id.icon)

	private fun CardView.name() = findViewById<TextView>(R.id.project_name)

	private fun CardView.date() = findViewById<TextView>(R.id.projectDate)

	private fun assertMarked(row: CardView) {
		assertThat(row.cardBackgroundColor.defaultColor).isEqualTo(errorContainer)
		assertThat(row.name().currentTextColor).isEqualTo(onErrorContainer)
		assertThat(row.date().currentTextColor).isEqualTo(onErrorContainer)
		assertThat(row.badge().text.toString()).isEmpty()
		assertThat(shadowOf(row.badge().background).createdFromResId).isEqualTo(R.drawable.bg_project_marked_for_deletion)
	}

	@Test
	fun givenASelectedProject_whenItsRowIsShown_thenTheRowIsRedWithAnX() {
		assertMarked(row(checked = true))
	}

	@Test
	fun givenAnUnselectedProject_whenItsRowIsShown_thenTheRowShowsItsInitials() {
		val row = row(checked = false)

		assertThat(row.cardBackgroundColor.defaultColor).isNotEqualTo(errorContainer)
		assertThat(row.badge().text.toString()).isEqualTo("WE")
		assertThat(shadowOf(row.badge().background).createdFromResId).isNotEqualTo(R.drawable.bg_project_marked_for_deletion)
	}

	@Test
	fun givenAnUnselectedProject_whenTappedTwice_thenItsRowIsMarkedAndThenUnmarked() {
		val row = row(checked = false)
		val cardColor = row.cardBackgroundColor
		val nameColor = row.name().currentTextColor
		val dateColor = row.date().currentTextColor
		val initialsBadge = row.badge().background

		row.performClick()
		assertMarked(row)

		row.performClick()
		assertThat(row.cardBackgroundColor).isEqualTo(cardColor)
		assertThat(row.name().currentTextColor).isEqualTo(nameColor)
		assertThat(row.date().currentTextColor).isEqualTo(dateColor)
		assertThat(row.badge().text.toString()).isEqualTo("WE")
		assertThat(row.badge().background).isSameInstanceAs(initialsBadge)
	}
}
