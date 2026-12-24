package org.appdevforall.codeonthego.targetruntime;

import android.annotation.TargetApi;
import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.Process;

/**
 * Ends this process for CoGo's debug launch, closing the app's tasks first.
 *
 * CoGo must call exitProcess (and armJdwp) through acquireUnstableContentProviderClient(authority) and ContentProviderClient.call, never ContentResolver.call: a stable provider reference makes ActivityManager kill CoGo when this process dies.
 *
 * Killed with an activity on screen, the process leaves Android to clean that activity up after the death: it either starts the process again for it, unarmed, or removes its task, taking with it the activity CoGo has just started there (ADFA-7162). With no task left there is nothing to restart or remove.
 */
final class ProcessExit {

	static void exit(Context context) {
		if (Build.VERSION.SDK_INT >= 21) {
			try {
				finishTasks(context);
			} catch (Throwable e) {
				// The kill below must happen whatever this throws.
				RuntimeLog.w("Could not close the app's tasks before exiting", e);
			}
		}
		Process.killProcess(Process.myPid());
	}

	@TargetApi(21)
	private static void finishTasks(Context context) {
		ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
		if (am == null) {
			return;
		}
		for (ActivityManager.AppTask task : am.getAppTasks()) {
			task.finishAndRemoveTask();
		}
	}

	private ProcessExit() {}
}
