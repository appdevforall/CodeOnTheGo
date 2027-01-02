package org.appdevforall.codeonthego.logsender.utils;

import android.content.Context;
import android.content.pm.PackageManager;
import org.appdevforall.codeonthego.logsender.LogSender;

/**
 * The IDE's name for log lines and messages, read from the installed IDE: a custom copy keeps the package name but has its own label (ADFA-7886).
 */
public final class IdeName {

	static final String UNKNOWN = "the IDE";

	/** Never throws: "the IDE" when it is not installed or there is no context yet. */
	public static String of(Context context) {
		try {
			PackageManager pm = context.getPackageManager();
			return pm.getApplicationLabel(pm.getApplicationInfo(LogSender.PACKAGE_ANDROIDIDE, 0)).toString();
		} catch (Throwable ignored) {
			return UNKNOWN;
		}
	}

	private IdeName() {}
}
