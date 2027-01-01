package org.appdevforall.codeonthego.targetruntime;

import android.os.Build;
import android.os.Debug;
import android.os.Process;
import java.io.File;

/** Attaches ART's own JDWP agent to this process, connecting out to CoGo's listener on loopback (ADFA-7162). */
final class JdwpAgent {

	/**
	 * @return whether the agent attached; a failure is logged and the app starts undebugged
	 */
	static boolean attach(int port) {
		if (Build.VERSION.SDK_INT < 28) {
			RuntimeLog.i("Debugging needs Android 9 or later");
			return false;
		}
		String path = libjdwpPath(Process.is64Bit(), candidate -> new File(candidate).exists());
		if (path == null) {
			RuntimeLog.i("No libjdwp.so on this phone; the debugger cannot attach");
			return false;
		}
		try {
			// The class loader must be null: the app's linker namespace refuses the system library.
			Debug.attachJvmtiAgent(path, options(port), null);
			return true;
		} catch (Throwable e) {
			RuntimeLog.w("Could not attach the debugger from " + path, e);
			return false;
		}
	}

	/** The first libjdwp that exists: the ART module (API 30+), the runtime module (API 29), then /system (API 28). Null when none does. */
	static String libjdwpPath(boolean is64Bit, FileExists files) {
		String lib = is64Bit ? "lib64" : "lib";
		String[] candidates = {
				"/apex/com.android.art/" + lib + "/libjdwp.so",
				"/apex/com.android.runtime/" + lib + "/libjdwp.so",
				"/system/" + lib + "/libjdwp.so",
		};
		for (String candidate : candidates) {
			if (files.test(candidate)) {
				return candidate;
			}
		}
		return null;
	}

	static String options(int port) {
		return "transport=dt_socket,server=n,suspend=n,address=127.0.0.1:" + port;
	}

	private JdwpAgent() {}

	/** A seam for {@link File#exists()}, so tests can lay out any Android version's libraries. */
	interface FileExists {
		boolean test(String path);
	}
}
