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

package com.itsaky.androidide.build.config

import org.gradle.api.JavaVersion

/**
 * Build configuration for the IDE.
 *
 * @author Akash Yadav
 */
object BuildConfig {
	/** The internal name for the IDE */
	const val INTERNAL_NAME = "CodeOnTheGo"

	/** AndroidIDE's package name. */
	const val PACKAGE_NAME = "org.appdevforall.codeonthego"

	/** The compile SDK version. */
	const val COMPILE_SDK = 36

	/** The minimum SDK version. */
	const val MIN_SDK = 28

	/** The minimum SDK version for apps built in Code On the Go. */
	const val MIN_SDK_FOR_APPS_BUILT_WITH_COGO = 16

	/** The target SDK version. */
	const val TARGET_SDK = 28

	/** The Android SDK build-tools version, matching the one CoGo ships to users. */
	const val BUILD_TOOLS_VERSION = "36.0.0"

	/** The NDK version. */
	const val NDK_VERSION = "29.0.14206865"

	/** The source and target Java compatibility. */
	val JAVA_VERSION = JavaVersion.VERSION_21
}
