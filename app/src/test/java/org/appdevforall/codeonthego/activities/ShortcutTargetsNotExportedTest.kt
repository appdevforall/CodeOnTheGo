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

package org.appdevforall.codeonthego.activities

import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * ShortcutActivity checks a launcher shortcut's request and hands it on in an Intent extra
 * (ADFA-3010). If it were exported, another app could start it, and a request that only the launcher
 * should be able to send would be reachable by anyone. See DeepLinkTargetsNotExportedTest for the
 * same reasoning applied to the activities behind a deep link.
 */
@RunWith(RobolectricTestRunner::class)
class ShortcutTargetsNotExportedTest {
	@Test
	fun `ShortcutActivity is not exported`() {
		val context = ApplicationProvider.getApplicationContext<Context>()
		val info =
			context.packageManager.getActivityInfo(
				ComponentName(context, ShortcutActivity::class.java),
				0,
			)
		assertThat(info.exported).isFalse()
	}
}
