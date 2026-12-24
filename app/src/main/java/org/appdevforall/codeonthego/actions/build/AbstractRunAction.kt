package org.appdevforall.codeonthego.actions.build

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import org.appdevforall.codeonthego.app.IDEApplication
import org.appdevforall.codeonthego.utils.TargetRuntimeArgs

/**
 * @author Akash Yadav
 */
abstract class AbstractRunAction(
	context: Context,
	@StringRes labelRes: Int,
	@DrawableRes iconRes: Int,
) : AbstractModuleAssemblerAction(context, labelRes, iconRes) {
	// Run and Debug install the same APK, so switching between them needs no rebuild (ADFA-7162).
	override val gradleArgs: List<String>
		get() = TargetRuntimeArgs.forRunAndDebug(IDEApplication.instance)
}
