package org.appdevforall.codeonthego.fragments

import android.app.Application
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.divider.MaterialDivider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.adapters.RunTasksListAdapter
import org.appdevforall.codeonthego.databinding.LayoutRunTaskItemBinding
import org.appdevforall.codeonthego.models.Checkable
import org.appdevforall.codeonthego.project.GradleModels
import org.appdevforall.codeonthego.resources.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RecentFirstAdapterTest {
	private val tasks =
		listOf(":app:assembleDebug", ":app:clean", ":app:lint", ":core:clean").map {
			Checkable(
				false,
				GradleModels.GradleTask
					.newBuilder()
					.setPath(it)
					.build(),
			)
		}

	private fun shown(
		vararg recent: String,
		onClearRecent: () -> Unit = {},
	): RecyclerView {
		val context =
			ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_AndroidIDE)
		return RecyclerView(context).apply {
			layoutManager = LinearLayoutManager(context)
			adapter = recentFirstAdapter(tasks, recent.toList(), onClearRecent) {}
		}
	}

	/** The rows on screen, top to bottom. */
	private fun RecyclerView.rows(): List<String> {
		measure(exactly(1_000), exactly(5_000))
		layout(0, 0, 1_000, 5_000)
		return (0 until childCount).map { layoutManager!!.findViewByPosition(it)!! }.map {
			when {
				it is MaterialDivider -> {
					LINE
				}

				it.findViewById<View>(CLEAR) != null -> {
					LABEL
				}

				else -> {
					LayoutRunTaskItemBinding
						.bind(it)
						.taskPath.text
						.toString()
				}
			}
		}
	}

	private fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

	/** Filters, then waits for the background diffs to change the rows to [expected]. */
	private fun RecyclerView.assertRowsFor(
		query: String,
		vararg expected: String,
	) {
		(adapter as ConcatAdapter).adapters.filterIsInstance<RunTasksListAdapter>().forEach { it.filter(query) }
		itemAnimator = null
		val deadline = System.currentTimeMillis() + 2_000
		do {
			shadowOf(Looper.getMainLooper()).idle()
		} while (rows() != expected.toList() && System.currentTimeMillis() < deadline)
		assertThat(rows()).containsExactlyElementsIn(expected).inOrder()
	}

	@Test
	fun `recent tasks are a labelled group in recency order above the rest`() {
		// ":gone:task" was run in another project, so this one must not show it.
		assertThat(shown(":core:clean", ":gone:task", ":app:clean").rows())
			.containsExactly(LABEL, ":core:clean", ":app:clean", LINE, ":app:assembleDebug", ":app:lint")
			.inOrder()
	}

	@Test
	fun `with no recent task in this project there is no label or line`() {
		assertThat(shown(":gone:task").rows())
			.containsExactlyElementsIn(tasks.map { it.data.path })
			.inOrder()
	}

	@Test
	fun `searching keeps the label and line only while they separate something`() {
		val list = shown(":core:clean")

		list.assertRowsFor("clean", LABEL, ":core:clean", LINE, ":app:clean")
		list.assertRowsFor("core", LABEL, ":core:clean")
		list.assertRowsFor("lint", ":app:lint")
		list.assertRowsFor("", LABEL, ":core:clean", LINE, ":app:assembleDebug", ":app:clean", ":app:lint")
	}

	@Test
	fun `the clear button asks to clear the recent tasks`() {
		var cleared = 0
		val list = shown(":app:lint", onClearRecent = { cleared++ })
		list.rows()

		list.findViewById<View>(CLEAR).performClick()

		assertThat(cleared).isEqualTo(1)
	}

	private companion object {
		const val LABEL = "<label>"
		const val LINE = "<line>"
		val CLEAR = org.appdevforall.codeonthego.R.id.clear
	}
}
