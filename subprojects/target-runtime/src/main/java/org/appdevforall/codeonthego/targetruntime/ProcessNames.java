package org.appdevforall.codeonthego.targetruntime;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.os.Build;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.Charset;

/**
 * Finds this process's name, to keep the runtime to the app's main process. It runs on the main thread at startup, so it asks Application.getProcessName() where it exists (API 28) and reads /proc only below that.
 */
final class ProcessNames {

	/** This process's name, or null when it cannot be read. */
	static String current() {
		if (Build.VERSION.SDK_INT >= 28) {
			return Application.getProcessName();
		}
		return fromProc();
	}

	/** The process name in a /proc/self/cmdline buffer: the bytes before the first NUL. */
	static String fromCmdline(byte[] cmdline, int length) {
		int end = 0;
		while (end < length && cmdline[end] != 0) {
			end++;
		}
		return new String(cmdline, 0, end, Charset.forName("UTF-8")).trim();
	}

	/** True when {@code processName} is {@code mainProcess}, the application's process name. */
	static boolean isMainProcess(String processName, String mainProcess) {
		return mainProcess != null && mainProcess.equals(processName);
	}

	/** The name the app's main process runs under: the manifest's application process, the package by default. */
	static String mainProcess(ApplicationInfo info) {
		return info.processName != null ? info.processName : info.packageName;
	}

	private static String fromProc() {
		FileInputStream in = null;
		try {
			in = new FileInputStream("/proc/self/cmdline");
			byte[] buffer = new byte[512];
			int read = in.read(buffer);
			return read <= 0 ? null : fromCmdline(buffer, read);
		} catch (IOException e) {
			RuntimeLog.w("Could not read the process name", e);
			return null;
		} finally {
			Streams.closeQuietly(in);
		}
	}

	private ProcessNames() {}
}
