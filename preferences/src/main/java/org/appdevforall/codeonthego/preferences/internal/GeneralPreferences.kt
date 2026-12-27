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

package org.appdevforall.codeonthego.preferences.internal

import androidx.appcompat.app.AppCompatDelegate
import org.appdevforall.codeonthego.resources.localization.LocaleProvider

/**
 * @author Akash Yadav
 */
@Suppress("MemberVisibilityCanBePrivate")
object GeneralPreferences {
	const val IS_FIRST_PROJECT_BUILD = "project_isFirstBuild"
	const val TRANSFORM_NOTICE_UPDATE_TIME = "ide_transformNoticeUpdateTime"
	const val UI_MODE = "idepref_general_uiMode"
	const val SELECTED_THEME = "idpref_general_theme"
	const val SELECTED_LOCALE = "idpref_general_locale"
	const val OPEN_PROJECTS = "idepref_general_autoOpenProjects"
	const val CONFIRM_PROJECT_OPEN = "idepref_general_confirmProjectOpen"
	const val LAST_OPENED_PROJECT = "ide_last_project"
	const val LOGCAT_CAPTURE_ALL = "idepref_general_logcatCaptureAll"
	const val PACKAGE_NAME_CHANGE_NOTICE_DISMISSED_AT = "ide_packageNameChangeNoticeDismissedAt"

	const val NO_OPENED_PROJECT = "<NO_OPENED_PROJECT>"

	var uiMode: Int
		get() = prefManager.getInt(UI_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
		set(value) {
			prefManager.putInt(UI_MODE, value)
		}

	var selectedTheme: String?
		get() = prefManager.getString(SELECTED_THEME, null)
		set(value) {
			prefManager.putString(SELECTED_THEME, value)
		}

	var selectedLocale: String?
		get() =
			prefManager.getString(SELECTED_LOCALE, null).let { locale ->

				// if the locale is set to a locale key that is not supported,
				// fall back to 'System default'
				if (LocaleProvider.getLocale(locale) == null) {
					null
				} else {
					locale
				}
			}
		set(value) {
			prefManager.putString(SELECTED_LOCALE, value)
		}

	var isFirstBuild: Boolean
		get() = prefManager.getBoolean(IS_FIRST_PROJECT_BUILD, true)
		set(value) {
			prefManager.putBoolean(IS_FIRST_PROJECT_BUILD, value)
		}

	/** The IDE's PackageInfo.lastUpdateTime when the transform notice last ran (ADFA-7442). */
	var transformNoticeUpdateTime: Long
		get() = prefManager.getLong(TRANSFORM_NOTICE_UPDATE_TIME, 0L)
		set(value) {
			prefManager.putLong(TRANSFORM_NOTICE_UPDATE_TIME, value)
		}

	var autoOpenProjects: Boolean
		get() = prefManager.getBoolean(OPEN_PROJECTS, true)
		set(value) {
			prefManager.putBoolean(OPEN_PROJECTS, value)
		}

	var confirmProjectOpen: Boolean
		get() = prefManager.getBoolean(CONFIRM_PROJECT_OPEN, false)
		set(value) {
			prefManager.putBoolean(CONFIRM_PROJECT_OPEN, value)
		}

	var lastOpenedProject: String
		get() = prefManager.getString(LAST_OPENED_PROJECT, NO_OPENED_PROJECT)!!
		set(value) {
			prefManager.putString(LAST_OPENED_PROJECT, value)
		}

	var logcatCaptureAll: Boolean
		get() = prefManager.getBoolean(LOGCAT_CAPTURE_ALL, false)
		set(value) {
			prefManager.putBoolean(LOGCAT_CAPTURE_ALL, value)
		}

	var packageNameChangeNoticeDismissedAt: Long
		get() = prefManager.getLong(PACKAGE_NAME_CHANGE_NOTICE_DISMISSED_AT, 0L)
		set(value) {
			prefManager.putLong(PACKAGE_NAME_CHANGE_NOTICE_DISMISSED_AT, value)
		}
}
