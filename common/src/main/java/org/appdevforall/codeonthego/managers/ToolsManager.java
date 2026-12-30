/*
 * This file is part of AndroidIDE.
 *
 * AndroidIDE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidIDE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 *
 */
package org.appdevforall.codeonthego.managers;

import static org.adfa.constants.ConstantsKt.V7_KEY;
import static org.adfa.constants.ConstantsKt.V8_KEY;

import android.content.Context;
import android.os.Build;
import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import com.aayushatharva.brotli4j.Brotli4jLoader;
import com.aayushatharva.brotli4j.decoder.BrotliInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Date;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import org.appdevforall.codeonthego.app.BaseApplication;
import org.appdevforall.codeonthego.app.configuration.IDEBuildConfigProvider;
import org.appdevforall.codeonthego.app.configuration.IJdkDistributionProvider;
import org.appdevforall.codeonthego.utils.Environment;
import org.appdevforall.codeonthego.utils.FileIOUtils;
import org.appdevforall.codeonthego.utils.FileUtils;
import org.appdevforall.codeonthego.utils.IoUtilsKt;
import org.appdevforall.codeonthego.utils.ResourceUtils;
import org.appdevforall.codeonthego.utils.SelfSignedCertUtils;
import org.jetbrains.annotations.Contract;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ToolsManager {

	private static final Logger LOG = LoggerFactory.getLogger(ToolsManager.class);

	public static String COMMON_ASSET_DATA_DIR = "data/common";

	public static String DATABASE_ASSET_DATA_DIR = "database";

	private static final String CHAR_POOL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

	/** Serializes the app-init extraction pass against the tooling server's own pre-launch check. */
	private static final Object TOOLING_JAR_LOCK = new Object();

	/**
	 * Makes the jar at {@link Environment#TOOLING_API_JAR} this install's, extracting it if it is not, and reports whether that succeeded. Idempotent and serialized: {@link #init} extracts asynchronously while the tooling server launches `java -jar` against the same path from the project-open path, so whichever arrives second blocks on the monitor and then finds the stamp already current.
	 *
	 * The tooling server must call this before launching. On an APK update the previous install's jar sits at the final path until the rename below completes, and a server that opens it first runs the prior APK's tooling jar for the whole session.
	 *
	 * @param context
	 *            any context; used for its assets and package info
	 * @return true when the jar at the final path is this install's
	 */
	@WorkerThread
	public static boolean ensureToolingJar(Context context) {
		synchronized (TOOLING_JAR_LOCK) {
			return updateToolingJar(context);
		}
	}

	public static String generateIssuerDN() {
		SecureRandom random = new SecureRandom();
		String country = Environment.KEYSTORE_EU_COUNTRY_CODES[random.nextInt(Environment.KEYSTORE_EU_COUNTRY_CODES.length)];
		return String.format("C=%s, O=, CN=", country);
	}

	/**
	 * Keywords: [assets, gradle, gradleWrapper, localJars, Jars, Jar, ProjectTemplate, postRecipe ] ~/AndroidIDE/app/build/intermediates/assets/debug/mergeDebugAssets/data/common Why do we need build/intermediates/*** folder when we can just use assets? I don't know. During my short search I wasn't able to find anything meaningful in regards to that folder. The fact is that app copies assets from data/common folder. And to add any new libs using existing mechanisms
	 *
	 * @param name
	 *            - asset name
	 * @return Full path to debug/compressed_assets/name
	 * @see ToolsManager getCommonAsset(String name)
	 * @see ResourceUtils copyFileFromAssets We have to put our files under data/common folder. And add new postRecipe entry to templates
	 */

	@NonNull
	@Contract(pure = true)
	public static String getCommonAsset(String name) {
		return COMMON_ASSET_DATA_DIR + "/" + name;
	}

	@NonNull
	@Contract(pure = true)
	public static String getDatabaseAsset(String name) {
		return DATABASE_ASSET_DATA_DIR + "/" + name;
	}

	public static void init(@NonNull BaseApplication app, Runnable onFinish) {

		if (!IDEBuildConfigProvider.getInstance().supportsCpuAbi()) {
			LOG.error("Device not supported");
			return;
		}

		CompletableFuture.runAsync(() -> {
			// Load installed JDK distributions
			IJdkDistributionProvider.getInstance().loadDistributions();

			ensureToolingJar(app);
			extractLogSender(app);
			extractSqliteDebugger();
			extractSqliteRewriteRuntime();
			extractTargetRuntime();

			writeNoMediaFile();
			extractCogoPlugin();
			extractColorScheme(app);
			writeInitScript();
			generateKeystore();
			deleteIdeenv();

			LOG.info("Tools extraction completed");
		}).whenComplete((__, error) -> {
			if (error != null) {
				LOG.error("Error extracting tools", error);
			}

			if (onFinish != null) {
				onFinish.run();
			}
		});
	}

	/**
	 * The extraction decision, split from asset lookup so a test can supply the bytes. Opens the source only when the jar on disk is not this install's, which is what makes this cheap enough to call again on the tooling server's launch path.
	 *
	 * @return true when the jar at the final path is this install's once this returns
	 */
	@VisibleForTesting
	static boolean ensureToolingJar(File toolingJarFile, File stampFile, String stamp, ToolingJarSource source) {
		if (isToolingJarCurrent(toolingJarFile, stampFile, stamp)) {
			return true;
		}
		final InputStream stream;
		try {
			stream = source.open();
		} catch (IOException err) {
			LOG.error("Tooling jar not found in assets", err);
			return false;
		}
		extractToolingJar(stream, toolingJarFile, stampFile, stamp);
		return isToolingJarCurrent(toolingJarFile, stampFile, stamp);
	}

	/**
	 * Replaces aar with the asset, and logs any failure instead of throwing it. {@link #init} runs the steps after this one (the cogo plugin, the init script, the keystore) only when it returns, so a RuntimeException is caught too, not only an IOException. A failed extraction leaves the previous AAR, or none, which {@link #init} replaces on the next start.
	 */
	@VisibleForTesting
	static void extractSqliteAar(String asset, File aar, SqliteAarSource source) {
		try (InputStream stream = source.open()) {
			if (!replaceAtomically(stream, aar)) {
				LOG.error("Failed to move {} into place", aar);
			}
		} catch (Exception err) {
			LOG.error("Failed to extract {} to {}", asset, aar, err);
		}
	}

	/**
	 * Copies the stream to a temp sibling of toolingJarFile, renames it into place, then writes the stamp. This runs asynchronously from app init while the tooling server launches `java -jar` against the same path on project open, and launching against a half-written jar kills project init ("An unexpected error occurred while trying to open file ..."), so a partial jar must never be visible at the final path. rename(2) within one directory atomically replaces the target on Linux. The stamp is written only after a successful rename, so a failure at any step leaves the stamp absent and the next launch retries. The stale-jar half of the same race - the server reaching the final path before this rename and running the previous install's jar - is closed by {@link #ensureToolingJar(Context)}, which the server calls before launching. Always closes the stream.
	 */
	@VisibleForTesting
	static void extractToolingJar(InputStream toolingJarStream, File toolingJarFile, File stampFile, String stamp) {
		try {
			if (!replaceAtomically(toolingJarStream, toolingJarFile)) {
				LOG.error("Failed to move extracted tooling API jar into place");
				return;
			}
			if (stamp != null && !FileIOUtils.writeFileFromString(stampFile, stamp)) {
				// Fail-safe: a lost stamp just re-extracts next launch, but say so.
				LOG.warn("Failed to write tooling jar stamp file {}", stampFile);
			}
		} catch (Throwable err) {
			LOG.error("Failed to copy tooling API jar", err);
		} finally {
			try {
				toolingJarStream.close();
			} catch (IOException e) {
				LOG.error("Failed to close tooling API jar stream", e);
			}
		}
	}

	/**
	 * Whether the jar at the final path was extracted from this exact APK install. True only when the jar exists AND the stamp file holds this install's stamp. The stamp is written only after a complete extraction, so a partial copy from a killed process can never satisfy this check. A null stamp (package lookup failed) always re-extracts.
	 */
	@VisibleForTesting
	static boolean isToolingJarCurrent(File toolingJarFile, File stampFile, String stamp) {
		return toolingJarFile.isFile() && stamp != null && stamp.equals(readStampFile(stampFile));
	}

	/**
	 * Copies the stream to a temp sibling of the target, syncs it, then renames it over the target. Another process can read the target meanwhile (a Gradle build reads the cogo plugin, the init script and the SQLite AARs; the tooling server runs the tooling API jar), so it must find the previous complete file or the new one, never a missing or partly written one. rename(2) within one directory atomically replaces the target on Linux; syncing first means a power loss after the rename cannot leave the target empty. When any step fails the target keeps its previous contents and the temp file is deleted. Its name is fixed, not unique: init runs once per process, and the next run overwrites what a killed process left. Does not close the stream.
	 *
	 * @return true when the rename succeeded
	 */
	@VisibleForTesting
	static boolean replaceAtomically(InputStream source, File target) throws IOException {
		final var dir = Objects.requireNonNull(target.getParentFile());
		dir.mkdirs();
		final var tempFile = new File(dir, target.getName() + ".part");
		try {
			try (final var fos = new FileOutputStream(tempFile)) {
				IoUtilsKt.transferToStream(source, fos);
				fos.getFD().sync();
			}
			return tempFile.renameTo(target);
		} finally {
			// gone after a successful rename; a leftover of a failed copy or rename is what this removes
			tempFile.delete();
		}
	}

	private static void deleteIdeenv() {
		final var file = new File(Environment.BIN_DIR, "ideenv");
		if (file.exists() && !file.delete()) {
			LOG.warn("Unable to delete file: {}", file);
		}
	}

	private static void extractCogoPlugin() {
		replaceFromAsset(getCommonAsset("cogo-plugin.jar"), Environment.COGO_PLUGIN_JAR);
	}

	private static void extractColorScheme(final BaseApplication app) {
		final var defPath = "editor/schemes";
		final var dir = new File(Environment.ANDROIDIDE_UI, defPath);
		try {
			for (final String asset : app.getAssets().list(defPath)) {

				final var prop = new File(dir, asset + "/" + "scheme.prop");
				if (prop.exists() && !shouldExtractScheme(app, new File(dir, asset),
						defPath + "/" + asset)) {
					continue;
				}

				final File schemeDir = new File(dir, asset);
				if (schemeDir.exists()) {
					schemeDir.delete();
				}

				ResourceUtils.copyFileFromAssets(defPath + "/" + asset, schemeDir.getAbsolutePath());
			}
		} catch (IOException e) {
			LOG.error("Failed to extract color schemes", e);
		}
	}

	@WorkerThread
	private static void extractLogSender(BaseApplication app) {
		if (Environment.LOGSENDER_AAR.exists()) {
			FileUtils.delete(Environment.LOGSENDER_AAR);
		}

		Environment.mkdirIfNotExists(Environment.LOGSENDER_DIR);

		final var variant = Build.SUPPORTED_ABIS[0].contains(V8_KEY) ? V8_KEY : V7_KEY;
		ResourceUtils.copyFileFromAssets(getCommonAsset("logsender-" + variant + "-release.aar"),
				Environment.LOGSENDER_AAR.getAbsolutePath());
	}

	private static void extractSqliteAar(String asset, File aar) {
		extractSqliteAar(asset, aar, () -> BaseApplication.getBaseInstance().getAssets().open(asset));
	}

	@WorkerThread
	private static void extractSqliteDebugger() {
		// One AAR with both ABIs, unlike logsender's per-flavor AARs
		extractSqliteAar(getCommonAsset("sqlite-debugger-release.aar"), Environment.SQLITE_DEBUGGER_AAR);
	}

	@WorkerThread
	private static void extractSqliteRewriteRuntime() {
		// Java only, so one AAR for both ABIs
		extractSqliteAar(getCommonAsset("sqlite-rewrite-runtime-release.aar"), Environment.SQLITE_REWRITE_RUNTIME_AAR);
	}

	@WorkerThread
	private static void extractTargetRuntime() {
		// Java only, so one AAR for both ABIs. extractSqliteAar is the atomic AAR copy.
		extractSqliteAar(getCommonAsset("target-runtime-release.aar"), Environment.TARGET_RUNTIME_AAR);
	}

	private static void generateKeystore() {
		try {
			String keystorePath = Environment.KEYSTORE_RELEASE.getPath();
			String alias = generateRandomPassword(Environment.KEYSTORE_ALIAS_LEN);

			LOG.debug("Generating keystore at: {}", keystorePath);

			String storePassword = generateRandomPassword(Environment.KEYSTORE_PWD_LEN);

			KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
			keyGen.initialize(Environment.KEYSTORE_KEY_SIZE);
			KeyPair keyPair = keyGen.generateKeyPair();

			Date now = new Date();
			Date expiry = new Date(now.getTime() + Environment.KEYSTORE_EXPIRY_5YRS);

			X509Certificate certificate = SelfSignedCertUtils.generateSelfSignedCert(
					keyPair,
					generateIssuerDN(),
					BigInteger.valueOf(System.currentTimeMillis()),
					now,
					expiry);

			KeyStore keyStore = KeyStore.getInstance("PKCS12");
			keyStore.load(null, null);
			keyStore.setKeyEntry(alias, keyPair.getPrivate(), storePassword.toCharArray(), new java.security.cert.Certificate[]{certificate});

			File keystoreFile = new File(keystorePath);
			keystoreFile.getParentFile().mkdirs();

			try (FileOutputStream fos = new FileOutputStream(keystoreFile)) {
				keyStore.store(fos, storePassword.toCharArray());
			}

			// Write to keystore.properties
			File propsFile = Environment.KEYSTORE_PROPERTIES;
			Properties props = new Properties();
			props.setProperty(Environment.KEYSTORE_PROP_STOREFILE, keystoreFile.getName());
			props.setProperty(Environment.KEYSTORE_PROP_STOREPWD, storePassword);
			props.setProperty(Environment.KEYSTORE_PROP_KEYALIAS, alias);
			props.setProperty(Environment.KEYSTORE_PROP_KEYPWD, storePassword);

			try (FileWriter writer = new FileWriter(propsFile)) {
				props.store(writer, "Generated keystore credentials");
			}

			LOG.debug("Keystore generated at: {}", keystoreFile.getAbsolutePath());
			LOG.debug("Passwords saved to: {}", propsFile.getAbsolutePath());
		} catch (Exception e) {
			LOG.error("Failed to generate keystore!! ", e);
		}
	}

	private static String generateRandomPassword(int length) {
		SecureRandom random = new SecureRandom();
		StringBuilder sb = new StringBuilder(length);
		for (int i = 0; i < length; i++) {
			sb.append(CHAR_POOL.charAt(random.nextInt(CHAR_POOL.length())));
		}
		return sb.toString();
	}

	/**
	 * Identity of the installed APK for the extraction stamp: versionName plus the package's lastUpdateTime, which changes on every (re)install - exactly when the bundled jar can change. Null (extract unconditionally) if the lookup fails.
	 */
	private static String installedApkStamp(Context context) {
		try {
			final var info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
			return info.versionName + ":" + info.lastUpdateTime;
		} catch (Throwable err) {
			LOG.warn("Could not read package info for tooling jar stamp", err);
			return null;
		}
	}

	/** The bundled tooling jar, plain or brotli-compressed depending on the build. */
	private static InputStream openToolingJarAsset(Context context) throws IOException {
		final var assets = context.getAssets();
		final var toolingJarName = getCommonAsset("tooling-api-all.jar");
		try {
			return assets.open(toolingJarName);
		} catch (IOException err) {
			return new BrotliInputStream(assets.open(toolingJarName + ".br"));
		}
	}

	private static String readStampFile(File stampFile) {
		try {
			return stampFile.isFile() ? FileIOUtils.readFile2String(stampFile) : null;
		} catch (Throwable err) {
			return null;
		}
	}

	private static void replaceFromAsset(String assetPath, File target) {
		try (final var in = BaseApplication.getBaseInstance().getAssets().open(assetPath)) {
			if (!replaceAtomically(in, target)) {
				LOG.error("Failed to move {} into place", target);
			}
		} catch (IOException err) {
			LOG.error("Failed to extract {}", target, err);
		}
	}

	private static boolean shouldExtractScheme(final BaseApplication app, final File dir,
			final String path) throws IOException {

		final var schemePropFile = new File(dir, "scheme.prop");
		if (!schemePropFile.exists()) {
			return true;
		}

		final var files = app.getAssets().list(path);
		if (Arrays.stream(files).noneMatch("scheme.prop"::equals)) {
			// no scheme.prop file
			return true;
		}

		try {
			final var props = new Properties();
			Reader reader = new InputStreamReader(app.getAssets().open(path + "/scheme.prop"));
			props.load(reader);
			reader.close();

			final var version = Integer.parseInt(props.getProperty("scheme.version", "0"));
			if (version == 0) {
				return true;
			}

			props.clear();

			reader = new FileReader(schemePropFile);
			props.load(reader);
			reader.close();

			final var fileVersion = Integer.parseInt(props.getProperty("scheme.version", "0"));
			if (fileVersion < 0) {
				return true;
			}

			return version > fileVersion;
		} catch (Throwable err) {
			LOG.error("Failed to read color scheme version for scheme '{}'", path, err);
			return false;
		}
	}

	@WorkerThread
	private static boolean updateToolingJar(Context context) {
		// Ensure relevant shared libraries are loaded
		Brotli4jLoader.ensureAvailability();

		// Deliberately NOT gated on FeatureFlags.isExperimentsEnabled: a torn jar kills
		// project init for every user, Quick Build or not, so gating would leave flag-off users exposed.
		final var toolingJarFile = Environment.TOOLING_API_JAR;
		final var stampFile = new File(toolingJarFile.getParentFile(), toolingJarFile.getName() + ".stamp");
		return ensureToolingJar(toolingJarFile, stampFile, installedApkStamp(context),
				() -> openToolingJarAsset(context));
	}

	private static void writeInitScript() {
		replaceFromAsset(getCommonAsset("androidide.init.gradle"), Environment.INIT_SCRIPT);
	}

	private static void writeNoMediaFile() {
		final var noMedia = new File(Environment.PROJECTS_DIR, ".nomedia");
		if (!noMedia.exists()) {
			try {
				if (!noMedia.createNewFile()) {
					LOG.error("Failed to create .nomedia file in projects directory");
				}
			} catch (IOException e) {
				LOG.error("Failed to create .nomedia file in projects directory");
			}
		}
	}

	/** Opens a bundled SQLite AAR asset. */
	@VisibleForTesting
	interface SqliteAarSource {

		InputStream open() throws IOException;
	}

	/** Opens the bundled tooling jar asset. Called only when the jar on disk is not this install's. */
	@VisibleForTesting
	interface ToolingJarSource {

		InputStream open() throws IOException;
	}

}
