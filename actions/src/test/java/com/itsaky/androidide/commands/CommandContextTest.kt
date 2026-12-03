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
package com.itsaky.androidide.commands

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.actions.ActionData
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CommandContextTest {

	private interface FakeCapability

	private interface UnrelatedCapability

	private class FirstFake : FakeCapability

	private class SecondFake : FakeCapability

	private fun contextOf(vararg capabilities: Any): CommandContext {
		val androidContext = ApplicationProvider.getApplicationContext<Context>()
		return CommandContext(ActionData.create(androidContext), capabilities.toList())
	}

	@Test
	fun contextFindsCapabilityByInterface() {
		val fake = FirstFake()
		val context = contextOf(fake)

		assertThat(context.capability<FakeCapability>()).isSameInstanceAs(fake)
		assertThat(context.capability<UnrelatedCapability>()).isNull()
	}

	@Test
	fun capabilitiesKeepListOrder() {
		val first = FirstFake()
		val second = SecondFake()
		val context = contextOf(first, second)

		assertThat(context.capabilities<FakeCapability>()).containsExactly(first, second).inOrder()
	}
}
