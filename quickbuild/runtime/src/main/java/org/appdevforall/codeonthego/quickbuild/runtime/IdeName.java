package org.appdevforall.codeonthego.quickbuild.runtime;

import android.content.Context;
import android.content.pm.PackageManager;

/**
 * The IDE's name for log lines, read from the installed IDE: a custom copy keeps the package name but has its own label (ADFA-7886).
 */
final class IdeName {

	static final String UNKNOWN = "the IDE";

	/** Never throws: "the IDE" when it is not installed or there is no context yet. */
	static String of(Context context) {
		try {
			PackageManager pm = context.getPackageManager();
			return pm.getApplicationLabel(pm.getApplicationInfo(QuickBuildClient.IDE_PACKAGE, 0)).toString();
		} catch (Throwable ignored) {
			return UNKNOWN;
		}
	}

	private IdeName() {}
}
