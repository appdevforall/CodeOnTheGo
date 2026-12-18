package org.appdevforall.codeonthego.targetruntime;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.Charset;

/**
 * Finds this process's name, to keep the runtime to the app's main process. Read from /proc rather than Application.getProcessName(), which needs API 28 while the runtime ships into apps with a lower minSdk.
 */
final class ProcessNames {

	/** The process name in a /proc/self/cmdline buffer: the bytes before the first NUL. */
	static String fromCmdline(byte[] cmdline, int length) {
		int end = 0;
		while (end < length && cmdline[end] != 0) {
			end++;
		}
		return new String(cmdline, 0, end, Charset.forName("UTF-8")).trim();
	}

	/** True when {@code processName} is the main process of {@code packageName}. */
	static boolean isMainProcess(String processName, String packageName) {
		return packageName != null && packageName.equals(processName);
	}

	/** This process's name, or null when /proc cannot be read. */
	static String current() {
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

	private ProcessNames() {
	}
}
