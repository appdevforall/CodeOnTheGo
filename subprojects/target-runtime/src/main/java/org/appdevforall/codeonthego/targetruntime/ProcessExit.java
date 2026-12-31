package org.appdevforall.codeonthego.targetruntime;

import android.annotation.TargetApi;
import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;

/**
 * Ends all processes of this app for CoGo's debug launch, closing the app's tasks first.
 *
 * Killed with an activity on screen, the process leaves Android to clean that activity up after the death: it either starts the process again for it, or removes its task, taking with it the activity CoGo has just started there (ADFA-7162). With no task left there is nothing to restart or remove.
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
			killGroup();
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

	/** Pid 0 is the process group. All apps are in the same one, but the signal reaches only processes of this app's user. So the app's other processes end too, and the next run starts fresh. */
	@TargetApi(21)
	private static void killGroup() {
		try {
			Os.kill(0, OsConstants.SIGKILL);
		} catch (Throwable e) {
			RuntimeLog.w("Could not kill the app's process group", e);
		}
	}

	private ProcessExit() {}
}
