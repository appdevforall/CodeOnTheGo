package org.appdevforall.codeonthego.plugins.manager.core

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import org.appdevforall.codeonthego.resources.R

/** [AddonFailureTexts] from the app's string resources, in this context's language. */
fun Context.addonFailureTexts(): AddonFailureTexts =
	object : AddonFailureTexts {
		override fun missingAppClass(name: String) = getString(R.string.msg_addon_may_need_newer_app, name, getString(R.string.app_name))

		override fun missingOldAppClass(name: String) = getString(R.string.msg_addon_needs_update, name, getString(R.string.app_name))

		override fun missingClass(name: String) = getString(R.string.msg_addon_class_missing, name)
	}

/**
 * A reason stored by [addonFailureReason], in this context's language. Call it on the screen that
 * shows the reason, whose context has the in-app language, or on [inAppLanguage].
 */
fun Context.addonFailureText(reason: String): String = addonFailureText(reason, addonFailureTexts())

/**
 * This context with the in-app language. Below Android 13 AppCompat applies that language to
 * activities only, so the application context still has the system's.
 */
fun Context.inAppLanguage(): Context {
	val locales = AppCompatDelegate.getApplicationLocales()
	if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || locales.isEmpty) return this
	val configuration = Configuration(resources.configuration)
	configuration.setLocales(LocaleList.forLanguageTags(locales.toLanguageTags()))
	return createConfigurationContext(configuration)
}
