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

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import org.appdevforall.codeonthego.app.configuration.CpuArch
import org.appdevforall.codeonthego.app.configuration.IDEBuildConfigProvider
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.ui.showLowStorageDialog
import org.appdevforall.codeonthego.utils.FeatureFlags
import org.appdevforall.codeonthego.utils.hasEnoughStorageAvailable
import kotlin.system.exitProcess

/**
 * @author Akash Yadav
 */
class LauncherActivity : Activity() {
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		// Instant Hide (ADFA-40): if the disguise is engaged, go straight to it before any IDE UI
		// is shown. The state persists across restarts/reboots until the user performs the exit gesture.
		if (InstantHide.redirectIfHidden(this)) return

		if (!hasEnoughStorageAvailable()) {
			showLowStorageDialog()
			return
		}

		val isX86 = Build.SUPPORTED_ABIS.firstOrNull() in listOf(CpuArch.X86_64.abi, CpuArch.X86.abi)

		if (isX86 && (!IDEBuildConfigProvider.getInstance().supportsCpuAbi() || !FeatureFlags.isEmulatorUseEnabled)) {
			finishAffinity()
			exitProcess(0)
		}

		startActivity(Intent(this, OnboardingActivity::class.java))
		finish()
	}
}
