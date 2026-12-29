package org.appdevforall.codeonthego.templates.impl

import android.view.ContextThemeWrapper
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.templates.BooleanParameterBuilder
import org.appdevforall.codeonthego.templates.CheckBoxWidget
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.lang.reflect.Modifier
import org.appdevforall.codeonthego.resources.R as ResR

/** ADFA-7765: the process-wide provider must not keep a screen's tooltip callback. */
@RunWith(RobolectricTestRunner::class)
class TemplateWidgetViewProviderImplTest {
	private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), ResR.style.Theme_AndroidIDE)
	private val provider = TemplateWidgetViewProviderImpl()
	private val shown = mutableListOf<String>()

	private fun checkBox(tag: String) =
		CheckBoxWidget(
			BooleanParameterBuilder()
				.apply {
					name = android.R.string.ok
					nameStr = tag
					default = false
					tooltipTag = tag
				}.build(),
		)

	private fun showsOn(row: String): (String) -> Unit = { tag -> shown += "$row:$tag" }

	@Test
	fun `a long-press shows the tooltip through the callback its own view was created with`() {
		val first = provider.createView(context, checkBox("first"), showsOn("row1"))
		val second = provider.createView(context, checkBox("second"), showsOn("row2"))

		first.performLongClick()
		second.performLongClick()

		assertThat(shown).containsExactly("row1:first", "row2:second").inOrder()
	}

	@Test
	fun `the provider keeps no reference to a tooltip callback`() {
		val callback = showsOn("row1")
		provider.createView(context, checkBox("first"), callback)

		val held =
			generateSequence<Class<*>>(provider.javaClass) { it.superclass }
				.flatMap { it.declaredFields.asSequence() }
				.filterNot { Modifier.isStatic(it.modifiers) }
				.map {
					it.isAccessible = true
					it.get(provider)
				}.toList()

		assertThat(held.none { it === callback }).isTrue()
	}
}
