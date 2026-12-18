package org.appdevforall.codeonthego.managers;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import org.appdevforall.codeonthego.utils.IoUtilsKt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps a file on disk equal to an APK asset without rewriting it when nothing changed. A write goes through a temp sibling, fsync and an atomic rename, so a build that reads the file at the same moment sees the old complete file or the new one, never a missing or partial one. Pure Java: the asset comes in through {@link AssetSource}, so JVM tests can supply bytes.
 */
final class ExtractedFile {

	private static final Logger LOG = LoggerFactory.getLogger(ExtractedFile.class);

	/** Serializes every write and comparison made through this class. Cheap insurance. The callers today are ToolsManager.init (cogo-plugin.jar, init.gradle) and the tooling jar extraction, which already holds ToolsManager's TOOLING_JAR_LOCK and takes this lock second; nothing takes them in the other order. */
	private static final Object LOCK = new Object();

	private static final int BUFFER_SIZE = 16 * 1024;

	/**
	 * Copies the stream to a temp sibling of target ({@code <name>.part}), syncs it, then renames it over target. rename(2) within one directory atomically replaces the target on Linux; syncing first means a power loss after the rename cannot leave the target empty. The temp file is deleted when any step fails. Its name is fixed: the next run overwrites what a killed process left. Does not close the stream.
	 *
	 * @throws IOException
	 *             when the copy or the rename fails; target is then unchanged
	 */
	static void replaceAtomically(InputStream source, File target) throws IOException {
		synchronized (LOCK) {
			final File dir = target.getAbsoluteFile().getParentFile();
			if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
				throw new IOException("Could not create " + dir);
			}
			final File tempFile = new File(dir, target.getName() + ".part");
			try {
				try (FileOutputStream fos = new FileOutputStream(tempFile)) {
					IoUtilsKt.transferToStream(source, fos);
					fos.getFD().sync();
				}
				if (!tempFile.renameTo(target)) {
					throw new IOException("Could not move " + tempFile + " to " + target);
				}
			} finally {
				// Gone after a successful rename; a leftover of a failed copy is what this removes.
				if (tempFile.exists() && !tempFile.delete()) {
					LOG.warn("Could not delete {}", tempFile);
				}
			}
		}
	}

	/**
	 * Makes target hold exactly the asset's bytes. Reads the file and the asset and stops at the first difference; writes only when they differ or the file is missing. Logs a failure instead of throwing it, so one failed file does not stop the rest of app init.
	 *
	 * @return true when target holds the asset's bytes once this returns
	 */
	static boolean syncIfChanged(AssetSource source, File target) {
		synchronized (LOCK) {
			try {
				if (target.isFile() && hasSameContent(source, target)) {
					return true;
				}
				try (InputStream stream = source.open()) {
					replaceAtomically(stream, target);
				}
				return true;
			} catch (Exception err) {
				LOG.error("Failed to sync {}", target, err);
				return false;
			}
		}
	}

	/** True when the file and the asset have the same length and bytes. A read error on either counts as a difference. */
	private static boolean hasSameContent(AssetSource source, File target) {
		final byte[] fileBuf = new byte[BUFFER_SIZE];
		final byte[] assetBuf = new byte[BUFFER_SIZE];
		try (InputStream fileIn = new FileInputStream(target); InputStream assetIn = source.open()) {
			while (true) {
				final int fileRead = readFully(fileIn, fileBuf);
				final int assetRead = readFully(assetIn, assetBuf);
				if (fileRead != assetRead) {
					return false;
				}
				if (fileRead == 0) {
					return true;
				}
				for (int i = 0; i < fileRead; i++) {
					if (fileBuf[i] != assetBuf[i]) {
						return false;
					}
				}
			}
		} catch (IOException err) {
			LOG.warn("Could not compare {} with its asset; rewriting it", target, err);
			return false;
		}
	}

	/** Reads until buf is full or the stream ends; returns the number of bytes read. */
	private static int readFully(InputStream in, byte[] buf) throws IOException {
		int total = 0;
		while (total < buf.length) {
			final int read = in.read(buf, total, buf.length - total);
			if (read < 0) {
				break;
			}
			total += read;
		}
		return total;
	}

	private ExtractedFile() {}

	/** Opens the bundled asset. Each call must return a new stream; the caller closes it. */
	interface AssetSource {

		InputStream open() throws IOException;
	}
}
