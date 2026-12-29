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

package org.appdevforall.codeonthego.security

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.pm.ServiceInfo
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class IdeComponentsTest {
	private class FakeState(
		override var armed: Boolean = true,
		override var wipeArmed: Boolean = false,
		override var hidden: Boolean = true,
		var wiped: Boolean = false,
	) : HideState {
		var onReread: () -> Unit = {}

		override fun neutralized(context: Context): Boolean = wiped

		override fun reread() = onReread()
	}

	private val context: Context = RuntimeEnvironment.getApplication()
	private val pm = context.packageManager
	private val ideProcess = context.packageName
	private val disguiseProcess = context.packageName + ":disguise"

	// The IDE's process: what the system or another app could start it with.
	private val bootReceiver = ComponentName(context, "org.example.BootReceiver")
	private val filesProvider = ComponentName(context, "org.example.FilesProvider")
	private val ideService = ComponentName(context, "org.example.IdeService")
	private val openWith = ComponentName(context, "org.example.OpenWithActivity")
	private val launcher = ComponentName(context, "org.example.LauncherActivity")

	// Left alone: the disguise's process, the activity the disguise's icon opens among them, the wiper's,
	// and the launcher aliases.
	private val disguiseService = ComponentName(context, "org.example.DisguiseService")
	private val wiperService = ComponentName(context, "org.example.WiperService")
	private val alias = ComponentName(context, "org.example.LauncherAlias")
	private val stealthAlias = ComponentName(context, "org.example.StealthAlias")
	private val stealthSplash = ComponentName(context, "org.example.StealthSplashActivity")
	private val disguise = ComponentName(context, CryptogramActivity::class.java)

	private val ide = listOf(bootReceiver, filesProvider, ideService, openWith, launcher)
	private val kept = listOf(disguiseService, wiperService, alias, stealthAlias, stealthSplash, disguise)

	private val state = FakeState()
	private val realCheck = Neutralization.check

	private fun <T : ComponentInfo> T.at(
		component: ComponentName,
		process: String,
	): T =
		apply {
			name = component.className
			packageName = context.packageName
			processName = process
			applicationInfo = context.applicationInfo
		}

	@Before
	fun install() {
		val shadow = shadowOf(pm)
		shadow.addOrUpdateReceiver(ActivityInfo().at(bootReceiver, ideProcess))
		shadow.addOrUpdateProvider(ProviderInfo().at(filesProvider, ideProcess).apply { authority = "org.example.files" })
		shadow.addOrUpdateService(ServiceInfo().at(ideService, ideProcess))
		shadow.addOrUpdateActivity(ActivityInfo().at(openWith, ideProcess))
		shadow.addOrUpdateService(ServiceInfo().at(disguiseService, disguiseProcess))
		shadow.addOrUpdateService(ServiceInfo().at(wiperService, context.packageName + ":wiper"))
		shadow.addOrUpdateActivity(ActivityInfo().at(launcher, ideProcess))
		shadow.addOrUpdateActivity(ActivityInfo().at(alias, ideProcess).apply { targetActivity = launcher.className })
		shadow.addOrUpdateActivity(ActivityInfo().at(stealthSplash, disguiseProcess))
		shadow.addOrUpdateActivity(ActivityInfo().at(stealthAlias, disguiseProcess).apply { targetActivity = stealthSplash.className })
		InstantHide.state = state
		// Not wiped: the exit refuses on a wiped install.
		Neutralization.check = { false }
	}

	private val realLauncher = IdeComponents.launcher
	private val realComponents = IdeComponents.components

	@After
	fun restore() {
		IdeComponents.launcher = realLauncher
		IdeComponents.components = realComponents
		InstantHide.state = PreferencesHideState
		Neutralization.check = realCheck
	}

	private fun stateOf(component: ComponentName) = pm.getComponentEnabledSetting(component)

	@Test
	fun `a hide switches off what runs in the IDE's process, the real icon's activity too, and nothing else`() {
		IdeComponents.switchOff(context) { true }

		ide.forEach { assertThat(stateOf(it)).isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DISABLED) }
		kept.forEach { assertThat(stateOf(it)).isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) }
	}

	@Test
	fun `switching back on gives each component what its manifest says`() {
		IdeComponents.switchOff(context) { true }

		IdeComponents.switchOn(context)

		(ide + kept).forEach { assertThat(stateOf(it)).isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) }
	}

	@Test
	fun `switching back on turns the real icon's activity on though the components can't be listed`() {
		IdeComponents.launcher = { launcher }
		IdeComponents.switchOff(context) { true }
		IdeComponents.components = { error("package manager died") }

		IdeComponents.switchOn(context)

		assertThat(stateOf(launcher)).isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
	}

	@Test
	fun `a switch-off that comes after the exit leaves the IDE's components on`() {
		IdeComponents.switchOff(context) { false }

		ide.forEach { assertThat(stateOf(it)).isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) }
	}

	@Test
	fun `a wiped install, whose hidden flag the wipe deleted, still counts as hidden for the switch-off`() {
		state.hidden = false
		state.wiped = true
		assertThat(DisguiseProcess.hidden(context)).isTrue()

		state.wiped = false
		assertThat(DisguiseProcess.hidden(context)).isFalse()
	}

	@Test
	fun `the game reads the settings again itself as it opens and as it resumes`() {
		// As in its own process, nothing here registers InstantHide's callbacks, which reread for the IDE's screens.
		var rereads = 0
		state.onReread = { rereads++ }

		val game = Robolectric.buildActivity(CryptogramActivity::class.java).create()
		assertThat(rereads).isEqualTo(1)

		game.start().resume()
		assertThat(rereads).isEqualTo(2)
	}

	@Test
	fun `the exit switches the IDE's components back on`() {
		IdeComponents.switchOff(context) { true }
		val game = Robolectric.buildActivity(CryptogramActivity::class.java).setup().get()

		CryptogramActivity::class.java
			.getDeclaredMethod("exitDisguiseMode")
			.apply { isAccessible = true }
			.invoke(game)

		assertThat(state.hidden).isFalse()
		ide.forEach { assertThat(stateOf(it)).isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) }
	}
}
