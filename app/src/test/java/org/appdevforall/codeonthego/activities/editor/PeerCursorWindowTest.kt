package org.appdevforall.codeonthego.activities.editor

import android.app.Activity
import com.google.common.truth.Truth.assertThat
import io.github.rosemoe.sora.widget.CodeEditor
import org.appdevforall.codeonthego.app.BaseApplication
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class PeerCursorWindowTest {
	// A popup is a window of its own, whose touches Instant Hide and Instant Wipe do not see (ADFA-6510).
	@Test
	fun `a peer's name badge leaves touches to the editor's window`() {
		val editor = CodeEditor(Robolectric.buildActivity(Activity::class.java).setup().get())

		assertThat(PeerCursorWindow(editor).popup.isTouchable).isFalse()
	}
}
