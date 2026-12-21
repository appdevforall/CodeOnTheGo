package org.appdevforall.codeonthego.targetruntime;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;

/**
 * The one-shot file that arms the debugger for the next start of the app's main process.
 *
 * The app's wrap.sh reads {@code <dataDir>/cotg-jdwp}, and adds the JDWP agent only when the arm time is less than 30 s old, so a launcher start never waits for a debugger that is not listening. 30 s, not 10: in a new secondary user wrap.sh read the marker 8.4 s after arming, the start having waited ~6 s behind its boot broadcasts (ADFA-7719 check (h)). Format: one line, {@code <port> <epochSeconds> <processName>} and a newline, chosen so a plain sh {@code read port time name} parses it. The name is the app's main process, which the manifest can rename: only the process of that name takes (and deletes) the marker. The window and the format live in step with {@code gradle-plugin/src/main/resources/cotg/wrap.sh} (ADFA-7162).
 */
final class JdwpMarker {

	static final String FILE_NAME = "cotg-jdwp";

	private static final Charset ASCII = Charset.forName("US-ASCII");

	/** Writes the marker for {@code port} and the process {@code processName}, armed now. */
	static boolean arm(File dataDir, int port, String processName) {
		return write(dataDir, port, System.currentTimeMillis() / 1000L, processName);
	}

	/** The marker's contents for {@code port} armed at {@code epochSeconds} for {@code processName}. */
	static String contents(int port, long epochSeconds, String processName) {
		return port + " " + epochSeconds + " " + processName + "\n";
	}

	static boolean isValidPort(int port) {
		return port > 0 && port <= 65535;
	}

	/** A process name wrap.sh can read back as one word: printable ASCII, no spaces. */
	static boolean isValidProcessName(String processName) {
		if (processName == null || processName.isEmpty()) {
			return false;
		}
		for (int i = 0; i < processName.length(); i++) {
			char c = processName.charAt(i);
			if (c <= ' ' || c > '~') {
				return false;
			}
		}
		return true;
	}

	/**
	 * Writes the marker, replacing any earlier one, through a temporary file and a rename so wrap.sh never reads half a line.
	 *
	 * @return false when the port or process name is invalid or the file could not be written
	 */
	static boolean write(File dataDir, int port, long epochSeconds, String processName) {
		if (!isValidPort(port) || !isValidProcessName(processName)) {
			return false;
		}
		File marker = new File(dataDir, FILE_NAME);
		File temp = new File(dataDir, FILE_NAME + ".tmp");
		FileOutputStream out = null;
		try {
			out = new FileOutputStream(temp);
			out.write(contents(port, epochSeconds, processName).getBytes(ASCII));
			out.getFD().sync();
			out.close();
			out = null;
			if (!temp.renameTo(marker)) {
				temp.delete();
				return false;
			}
			return true;
		} catch (IOException e) {
			RuntimeLog.w("Could not write the JDWP marker", e);
			temp.delete();
			return false;
		} finally {
			if (out != null) {
				try {
					out.close();
				} catch (IOException ignored) {
					// The write already failed; nothing more to report.
				}
			}
		}
	}

	private JdwpMarker() {}
}
