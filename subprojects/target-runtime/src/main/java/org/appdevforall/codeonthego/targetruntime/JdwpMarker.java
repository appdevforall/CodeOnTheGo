package org.appdevforall.codeonthego.targetruntime;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;

/**
 * The one-shot file that arms the debugger for the next start of the app's main process: {@code <port> <epochMillis>}. The next start takes and deletes it, and attaches only when it is under {@link TargetRuntimeInstaller#MARKER_MAX_AGE_MS} old, so a later launcher start never attaches to a port nobody listens on (ADFA-7162).
 */
final class JdwpMarker {

	/** No port to attach to. */
	static final int NONE = -1;

	private static final Charset ASCII = Charset.forName("US-ASCII");

	/**
	 * Takes the marker: reads it, deletes it, and returns its port.
	 *
	 * @return {@link #NONE} when there is no marker, or it is stale or malformed
	 */
	static int consume(File dataDir, long nowMillis) {
		File marker = new File(dataDir, TargetRuntimeInstaller.MARKER_NAME);
		if (!marker.exists()) {
			return NONE;
		}
		String text;
		try {
			text = read(marker);
		} catch (IOException e) {
			RuntimeLog.w("Could not read the JDWP marker", e);
			return NONE;
		} finally {
			// One shot: a marker must never survive into a later start, whatever it holds.
			if (!marker.delete()) {
				RuntimeLog.i("Could not delete the JDWP marker");
			}
		}
		return parse(text, nowMillis);
	}

	static boolean isValidPort(int port) {
		return port > 0 && port <= 65535;
	}

	/**
	 * Writes and syncs the marker, replacing any earlier one, through a temporary file and a rename so a start never reads half of it.
	 *
	 * @return false when the port is invalid or the file could not be written
	 */
	static boolean write(File dataDir, int port, long nowMillis) {
		if (!isValidPort(port)) {
			return false;
		}
		File temp = new File(dataDir, TargetRuntimeInstaller.MARKER_NAME + ".tmp");
		try {
			try (FileOutputStream out = new FileOutputStream(temp)) {
				out.write((port + " " + nowMillis).getBytes(ASCII));
				out.getFD().sync();
			}
			if (temp.renameTo(new File(dataDir, TargetRuntimeInstaller.MARKER_NAME))) {
				return true;
			}
		} catch (IOException e) {
			RuntimeLog.w("Could not write the JDWP marker", e);
		}
		temp.delete();
		return false;
	}

	private static int parse(String text, long nowMillis) {
		String[] parts = text.trim().split("\\s+");
		if (parts.length != 2) {
			return NONE;
		}
		try {
			int port = Integer.parseInt(parts[0]);
			long age = nowMillis - Long.parseLong(parts[1]);
			// A clock set back after arming gives a negative age; the same window bounds it.
			boolean fresh = Math.abs(age) < TargetRuntimeInstaller.MARKER_MAX_AGE_MS;
			return fresh && isValidPort(port) ? port : NONE;
		} catch (NumberFormatException e) {
			return NONE;
		}
	}

	private static String read(File file) throws IOException {
		try (InputStream in = new FileInputStream(file)) {
			byte[] buffer = new byte[64];
			int length = Math.max(in.read(buffer), 0);
			return new String(buffer, 0, length, ASCII);
		}
	}

	private JdwpMarker() {}
}
