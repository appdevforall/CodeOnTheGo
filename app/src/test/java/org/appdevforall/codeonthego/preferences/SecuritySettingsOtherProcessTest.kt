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

package org.appdevforall.codeonthego.preferences

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The security settings another process changed while this one ran: the IDE's, as the game's ran (ADFA-6510). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = SecuritySettingsOtherProcessTest.TestApp::class)
class SecuritySettingsOtherProcessTest {
	open class TestApp : BaseApplication()

	private val app = RuntimeEnvironment.getApplication() as BaseApplication
	private val file get() = File(app.dataDir, "shared_prefs/${app.packageName}_preferences.xml")

	/** The IDE's process turns Instant Wipe on, then hides, while this one (the game's) runs. */
	private fun writtenByOtherProcess() =
		file.writeText(
			"<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>" +
				"<boolean name=\"${SecurityPreferences.INSTANT_WIPE}\" value=\"true\" />" +
				"<boolean name=\"${SecurityPreferences.IS_HIDDEN_STATE}\" value=\"true\" /></map>",
		)

	@Test
	fun `what another process wrote is read once the file is read again, and reads in between stay in memory`() {
		SecurityPreferences.isHiddenStateActive = false
		writtenByOtherProcess()

		// As on every touch event: no read of the file.
		assertThat(SecurityPreferences.instantWipeEnabled).isFalse()

		SecurityPreferences.reread()

		assertThat(SecurityPreferences.isHiddenStateActive).isTrue()
		assertThat(SecurityPreferences.instantWipeEnabled).isTrue()
	}

	@Test
	fun `the exit's write lands, and keeps what another process wrote, though this process read the flag clear`() {
		SecurityPreferences.isHiddenStateActive = false
		writtenByOtherProcess()

		// The exit gesture, in the game's process. Without a read first, clearing a flag this process holds
		// clear is no change, and nothing is written.
		SecurityPreferences.isHiddenStateActive = false

		assertThat(file.readText()).contains("name=\"${SecurityPreferences.IS_HIDDEN_STATE}\" value=\"false\"")
		assertThat(file.readText()).contains("name=\"${SecurityPreferences.INSTANT_WIPE}\" value=\"true\"")
	}
}
