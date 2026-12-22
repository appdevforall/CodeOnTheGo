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
import android.content.ContextWrapper
import android.content.pm.PackageManager
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.security.LauncherAliasManager.AliasOp
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLog

/**
 * Verification for the ADFA-6507 launcher-alias hardening folded into the ADFA-6510 stack:
 *  - [LauncherAliasManager.stealthSwapOps]: the fail-hidden ORDERING of the alias swap.
 *  - [LauncherAliasManager.reconcile]: the self-healing reconcile, from each state a partial swap leaves.
 *  - [LauncherAliasManager.isStealthAliasEnabled] and [LauncherAliasManager.isRealIconEnabled]: what the
 *    tamper check reads, including after a partial swap.
 *
 * [setStealthMode] applies [stealthSwapOps] in list order inside one try/catch, so "the real icon is
 * disabled first" is exactly what makes a mid-sequence PackageManager failure fail hidden. The
 * fault-injection on a device could not exercise that, so it is pinned here.
 */
@RunWith(RobolectricTestRunner::class)
class LauncherAliasReconcileTest {
	private val defaultAlias = "org.appdevforall.codeonthego.activities.SplashActivity"
	private val activeStealth = "org.appdevforall.codeonthego.StealthAliasActivity3"
	private val stealthAliases = (1..5).map { "org.appdevforall.codeonthego.StealthAliasActivity$it" }
	private val context: Context = RuntimeEnvironment.getApplication()

	@Test
	fun `enabling stealth disables the real icon FIRST (fail-hidden ordering)`() {
		val ops = LauncherAliasManager.stealthSwapOps(activeStealth, enableStealth = true)
		assertThat(ops.first()).isEqualTo(AliasOp(defaultAlias, enabled = false))
	}

	@Test
	fun `enabling stealth enables only the active alias, after the real icon is disabled`() {
		val ops = LauncherAliasManager.stealthSwapOps(activeStealth, enableStealth = true)

		// Exactly the active stealth alias ends enabled; the real icon and the other stealth aliases
		// end disabled. (6 ops: the default + 5 stealth aliases -- a 6th would trip this deliberately.)
		assertThat(ops).hasSize(6)
		assertThat(ops.filter { it.enabled }).containsExactly(AliasOp(activeStealth, enabled = true))

		val realDisabledAt = ops.indexOf(AliasOp(defaultAlias, enabled = false))
		val stealthEnabledAt = ops.indexOf(AliasOp(activeStealth, enabled = true))
		assertThat(realDisabledAt).isAtLeast(0)
		assertThat(realDisabledAt).isLessThan(stealthEnabledAt)
	}

	@Test
	fun `restoring the default enables the real icon FIRST and disables every stealth alias`() {
		val ops = LauncherAliasManager.stealthSwapOps(activeStealth, enableStealth = false)
		assertThat(ops.first()).isEqualTo(AliasOp(defaultAlias, enabled = true))
		assertThat(ops.hasRealIconThenAllStealthDisabled()).isTrue()
	}

	private fun List<AliasOp>.hasRealIconThenAllStealthDisabled(): Boolean = size == 6 && drop(1).none { it.enabled }

	private fun setAlias(
		name: String,
		enabled: Boolean,
	) = context.packageManager.setComponentEnabledSetting(
		ComponentName(context, name),
		if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
		PackageManager.DONT_KILL_APP,
	)

	private fun aliasState(name: String) = context.packageManager.getComponentEnabledSetting(ComponentName(context, name))

	/** The aliases the launcher shows; the manifest enables only the default one. */
	private fun shownAliases(): List<String> =
		(listOf(defaultAlias) + stealthAliases).filter { name ->
			when (aliasState(name)) {
				PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
				PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> name == defaultAlias
				else -> false
			}
		}

	/** What a completed swap, or one that threw midway, can leave the launcher showing. */
	private val launcherStates: Map<String, () -> Unit> =
		mapOf(
			"only the real icon" to { LauncherAliasManager.setStealthMode(context, false) },
			"only the stealth icon" to { LauncherAliasManager.setStealthMode(context, true) },
			"both icons" to {
				LauncherAliasManager.setStealthMode(context, true)
				setAlias(defaultAlias, enabled = true)
			},
			"no icon" to {
				LauncherAliasManager.setStealthMode(context, true)
				stealthAliases.forEach { setAlias(it, enabled = false) }
			},
		)

	@Test
	fun `the disguise leaves only a stealth icon, whatever the launcher showed`() {
		for ((start, setUp) in launcherStates) {
			setUp()
			LauncherAliasManager.reconcile(context, disguiseActive = true)
			val shown = shownAliases()
			assertWithMessage(start).that(shown).hasSize(1)
			assertWithMessage(start).that(shown).doesNotContain(defaultAlias)
		}
	}

	private val noAnswer: () -> Boolean = { throw IllegalStateException("no answer") }

	private fun stateOf(
		hidden: Boolean = false,
		neutralized: () -> Boolean = { false },
		readHidden: () -> Boolean = { hidden },
		armed: Boolean = false,
	): HideState =
		object : HideState {
			override val armed = armed
			override val wipeArmed = false
			override var hidden: Boolean
				get() = readHidden()
				set(_) {}

			override fun neutralized(context: Context) = neutralized()
		}

	@Test
	fun `the disguise leaves a stealth icon beside the real one unless hidden, neutralized or armed and unreadable`() {
		// A restore that failed halfway, then both features disarmed, then a tap on the stealth icon.
		val states =
			mapOf(
				"neither" to stateOf(hidden = false),
				"hidden unreadable, nothing armed" to stateOf(readHidden = noAnswer),
				"neutralized unreadable, nothing armed" to stateOf(hidden = false, neutralized = noAnswer),
			)
		for ((name, state) in states) {
			launcherStates.getValue("both icons")()
			CryptogramActivity.healLauncherIcons(context, state)

			val stealth = LauncherAliasManager.isStealthAliasEnabled(context)
			val real = LauncherAliasManager.isRealIconEnabled(context)
			assertWithMessage(name).that(stealth).isTrue()
			assertWithMessage(name).that(real).isTrue()
			// So the next start does not read the install as tampered and lock it in the disguise.
			val tampered =
				NeutralizationMarker.isTamperSignature(
					wiped = false,
					hideArmed = false,
					wipeArmed = false,
					stealthAliasEnabled = stealth,
					realIconEnabled = real,
				)
			assertWithMessage(name).that(tampered).isFalse()
		}
	}

	@Test
	fun `the disguise heals the icons while hidden or neutralized, or armed and unreadable`() {
		val states =
			mapOf(
				"hidden" to stateOf(hidden = true),
				"neutralized" to stateOf(hidden = false, neutralized = { true }),
				"hidden unreadable, armed" to stateOf(readHidden = noAnswer, armed = true),
				"neutralized unreadable, armed" to stateOf(hidden = false, neutralized = noAnswer, armed = true),
			)
		for ((name, state) in states) {
			launcherStates.getValue("both icons")()
			CryptogramActivity.healLauncherIcons(context, state)
			assertWithMessage(name).that(LauncherAliasManager.isStealthAliasEnabled(context)).isTrue()
			assertWithMessage(name).that(LauncherAliasManager.isRealIconEnabled(context)).isFalse()
		}
	}

	@Test
	fun `the disguise heals the icons as it starts only while engaged`() {
		val saved = InstantHide.state
		try {
			launcherStates.getValue("both icons")()
			InstantHide.state = stateOf(hidden = false)
			Robolectric.buildActivity(CryptogramActivity::class.java).create()
			assertWithMessage("not engaged").that(LauncherAliasManager.isRealIconEnabled(context)).isTrue()

			InstantHide.state = stateOf(hidden = true)
			Robolectric.buildActivity(CryptogramActivity::class.java).create()
			assertWithMessage("hidden").that(LauncherAliasManager.isRealIconEnabled(context)).isFalse()
		} finally {
			InstantHide.state = saved
		}
	}

	@Test
	fun `the IDE leaves only the real icon, whatever the launcher showed`() {
		for ((start, setUp) in launcherStates) {
			setUp()
			LauncherAliasManager.reconcile(context, disguiseActive = false)
			assertWithMessage(start).that(shownAliases()).containsExactly(defaultAlias)
		}
	}

	@Test
	fun `a fresh install's launcher is left untouched`() {
		LauncherAliasManager.reconcile(context, disguiseActive = false)
		for (name in listOf(defaultAlias) + stealthAliases) {
			assertWithMessage(name).that(aliasState(name)).isEqualTo(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
		}
	}

	@Test
	fun `a fresh install has no stealth alias enabled, and the real icon`() {
		assertThat(LauncherAliasManager.isStealthAliasEnabled(context)).isFalse()
		assertThat(LauncherAliasManager.isRealIconEnabled(context)).isTrue()
	}

	@Test
	fun `a stealth alias enabled beside the real icon is found, and so is the real icon`() {
		setAlias(defaultAlias, enabled = true)
		setAlias(activeStealth, enabled = true)
		assertThat(LauncherAliasManager.isStealthAliasEnabled(context)).isTrue()
		assertThat(LauncherAliasManager.isRealIconEnabled(context)).isTrue()
	}

	@Test
	fun `the disguise leaves the real icon disabled`() {
		LauncherAliasManager.setStealthMode(context, enableStealth = true)
		assertThat(LauncherAliasManager.isStealthAliasEnabled(context)).isTrue()
		assertThat(LauncherAliasManager.isRealIconEnabled(context)).isFalse()
	}

	@Test
	fun `any stealth alias counts, not only this device's`() {
		// The alias this device would pick comes from its build fields and ANDROID_ID, so ask for it
		// rather than assume one: the test must enable a different one.
		val thisDevices = stealthAliases[LauncherAliasManager.getStealthVariationIndex(context)]
		setAlias(defaultAlias, enabled = false)
		setAlias(stealthAliases.first { it != thisDevices }, enabled = true)
		assertThat(LauncherAliasManager.isStealthAliasEnabled(context)).isTrue()
	}

	@Test
	fun `a quiet alias update that fails logs nothing, as a real wipe needs`() {
		val broken =
			object : ContextWrapper(context) {
				override fun getPackageManager(): PackageManager = throw IllegalStateException("no package manager")
			}

		fun failureLogs() = ShadowLog.getLogsForTag("LauncherAliasManager").filter { it.msg == "Failed to update launcher aliases" }

		LauncherAliasManager.setStealthMode(broken, enableStealth = true, quiet = true)
		assertThat(failureLogs()).isEmpty()
		// The same failure, not quiet, is logged: the update above did fail.
		LauncherAliasManager.setStealthMode(broken, enableStealth = true)
		assertThat(failureLogs()).hasSize(1)
	}
}
