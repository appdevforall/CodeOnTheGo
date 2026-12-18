/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.editor.ui

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.resources.ImeInput
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Soft-keyboard typing in the editor reaches Instant Hide's inactivity timer (ADFA-7656). */
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class IDEEditorImeInputTest {
	// The editor hands the keyboard no connection unless it is editable and enabled, as it is while the user types.
	private val editor =
		IDEEditor(ApplicationProvider.getApplicationContext<Context>()).apply {
			isEnabled = true
			setEditable(true)
		}

	@After
	fun tearDown() {
		ImeInput.setListener(null)
		editor.release()
		shadowOf(Looper.getMainLooper()).idle()
	}

	@Test
	fun `typing on the soft keyboard is reported`() {
		val reported = mutableListOf<View>()
		ImeInput.setListener { reported += it }

		// A new editor reports itself not editable until its first layout, which finishes on the main looper.
		shadowOf(Looper.getMainLooper()).idle()
		assertThat(editor.isEditable).isTrue()
		val connection = editor.onCreateInputConnection(EditorInfo())
		assertThat(connection).isNotNull()
		connection!!.commitText("a", 1)

		assertThat(reported).containsExactly(editor)
		assertThat(ImeInput.isWatched(editor)).isTrue()
	}
}
