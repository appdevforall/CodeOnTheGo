package com.itsaky.androidide.plugins.manager.core

import android.content.Context
import com.itsaky.androidide.resources.R

/** [AddonFailureTexts] from the app's string resources, in the language the app shows. */
fun Context.addonFailureTexts(): AddonFailureTexts =
	object : AddonFailureTexts {
		override fun missingAppClass(name: String) = getString(R.string.msg_addon_may_need_newer_app, name)

		override fun missingClass(name: String) = getString(R.string.msg_addon_class_missing, name)
	}

/** [addonFailureReason] with the sentences in the app's language. */
fun addonFailureReason(
	error: Throwable,
	context: Context,
): String = addonFailureReason(error, context.addonFailureTexts())
