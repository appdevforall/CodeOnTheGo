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
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.launchershortcuts

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.appdevforall.codeonthego.deeplink.PendingDeepLinkOpen
import org.appdevforall.codeonthego.logging.provider.IdeLogRouter
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class LauncherShortcutHooksTest {
	private val publisher = mockk<AppShortcutPublisher>(relaxed = true)
	private val pendingOpen = mockk<PendingDeepLinkOpen>(relaxed = true)
	private val hooks = LauncherShortcutHooks({ publisher }, { pendingOpen })

	@Test
	fun `a conceal drops the pending project switch and conceals the shortcuts`() {
		hooks.conceal()
		verifyOrder {
			pendingOpen.supersede()
			publisher.conceal()
		}
		verify(exactly = 0) { publisher.reveal() }
	}

	@Test
	fun `a reveal restores the shortcuts and nothing else`() {
		hooks.reveal()
		verify { publisher.reveal() }
		verify(exactly = 0) { publisher.conceal() }
		verify(exactly = 0) { pendingOpen.supersede() }
	}

	@Test
	fun `a failure to drop the pending switch still conceals`() {
		every { pendingOpen.supersede() } throws IllegalStateException("no Koin")
		hooks.conceal()
		verify { publisher.conceal() }
	}

	@Test
	fun `a quiet conceal passes quiet on and logs nothing when its steps fail`() {
		every { pendingOpen.supersede() } throws IllegalStateException("no Koin")
		every { publisher.conceal(any()) } throws IllegalStateException("no launcher")
		val lines = CopyOnWriteArrayList<String>()
		val sink =
			IdeLogRouter.ExternalSink { _, loggerName, message, _ ->
				if (loggerName == LauncherShortcutHooks::class.java.name) lines += message
			}
		IdeLogRouter.addSink(sink)
		try {
			hooks.conceal(quiet = true)
			assertThat(lines).isEmpty()
			// The same failures, not quiet, are logged: both steps above did fail.
			hooks.conceal()
			assertThat(lines)
				.containsExactly("Could not drop the pending project switch", "Could not conceal the launcher shortcuts")
				.inOrder()
		} finally {
			IdeLogRouter.removeSink(sink)
		}
		verifyOrder {
			publisher.conceal(true)
			publisher.conceal(false)
		}
	}
}
