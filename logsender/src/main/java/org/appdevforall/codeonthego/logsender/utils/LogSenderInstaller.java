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

package org.appdevforall.codeonthego.logsender.utils;

import static org.appdevforall.codeonthego.logsender.LogSender.PACKAGE_ANDROIDIDE;

import android.app.Application;
import android.app.BackgroundServiceStartNotAllowedException;
import android.app.ForegroundServiceStartNotAllowedException;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import org.appdevforall.codeonthego.logsender.LogSender;
import org.appdevforall.codeonthego.logsender.LogSenderService;

/**
 * Content providers are loaded before the application class is created. {@link LogSenderInstaller} is used to install {@link LogSender} on application start.
 * <p>
 * {@link LogSenderInstaller} automatically sets up the LogSender code that runs in the main app process.
 *
 * @author Akash Yadav
 * @see <a href="https://github.com/square/leakcanary/blob/main/leakcanary-object-watcher-android/src/main/java/leakcanary/internal/MainProcessAppWatcherInstaller.kt">MainProcessAppWatcherInstaller</a>
 */
public class LogSenderInstaller extends ContentProvider {

	/** Set by CoGo's wrap.sh (gradle-plugin cotg/wrap.sh) when it starts the app with a JDWP agent. */
	static final String ENV_JDWP = "COTG_JDWP";

	/**
	 * True when CoGo's wrap.sh started this process with a JDWP agent (ADFA-7162). Only that path keeps the app alive without the service (DebuggeeKeepAlive); a Shizuku debug start keeps the service, as before.
	 */
	private static boolean isHeldByDebugger() {
		return "1".equals(System.getenv(ENV_JDWP));
	}

	@Override
	public int delete(Uri uri, String selection, String[] selectionArgs) {
		return 0;
	}

	@Override
	public String getType(Uri uri) {
		return null;
	}

	@Override
	public Uri insert(Uri uri, ContentValues values) {
		return null;
	}

	@Override
	public boolean onCreate() {
		final Application application = ((Application) getContext());
		if (PACKAGE_ANDROIDIDE.equals(application.getPackageName())) {
			// do not send logs to self
			return true;
		}

		if (isHeldByDebugger()) {
			// A paused main thread never reaches the service's startForeground(), and the system
			// kills the app 10 s after a foreground start that does not. Bind without the service.
			// The service path catches a failed bind in actionStartService(); match it here.
			try {
				LogSender.bindWithoutService(application);
			} catch (Exception e) {
				Logger.warn("Log sender bind failed; App Logs are unavailable for this process", e);
			}
			return true;
		}

		try {
			final Intent intent = new Intent(application, LogSenderService.class);
			intent.setAction(LogSenderService.ACTION_START_SERVICE);

			if (VERSION.SDK_INT >= VERSION_CODES.O) {
				application.startForegroundService(intent);
			} else {
				application.startService(intent);
			}
		} catch (Exception e) {

			// Android 12+ refuses a service start from the background, such as a process that a
			// content provider call started (ADFA-7162 arms the debugger that way). No logs then.
			if (VERSION.SDK_INT < VERSION_CODES.S
					|| !(e instanceof BackgroundServiceStartNotAllowedException
							|| e instanceof ForegroundServiceStartNotAllowedException)) {
				throw new RuntimeException(e);
			}
			Logger.warn("LogSenderService not started; App Logs are unavailable for this process", e);
		}
		return true;
	}

	@Override
	public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
			String sortOrder) {
		return null;
	}

	@Override
	public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
		return 0;
	}
}
