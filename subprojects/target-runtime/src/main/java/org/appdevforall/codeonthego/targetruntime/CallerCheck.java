package org.appdevforall.codeonthego.targetruntime;

import android.annotation.TargetApi;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.os.Bundle;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Decides whether a Binder caller is the CoGo that built this app: the calling uid must own CoGo's package, and that package must be signed with the certificate whose SHA-256 the build baked into the provider's meta-data ({@code cotg.ide.cert}, ADFA-7162). The package name alone is not enough: on a phone without CoGo any app can take that name, and arming JDWP lets whoever listens on the port run code in this app.
 */
final class CallerCheck {

	/** CoGo's package name. */
	static final String IDE_PACKAGE = "org.appdevforall.codeonthego";

	/** The provider meta-data that carries the baked certificate digest. */
	static final String META_IDE_CERT = "org.appdevforall.codeonthego.targetruntime.IDE_CERT";

	/** Prefixed so aapt2 always stores the value as a string, never as a number. */
	static final String META_IDE_CERT_PREFIX = "sha256:";

	/** Reads the digest the build baked into this app's provider meta-data; null when absent. */
	@SuppressWarnings("deprecation")
	static String bakedCert(Context context) {
		try {
			ProviderInfo info = context.getPackageManager().getProviderInfo(new ComponentName(context, TargetRuntimeInstaller.class), PackageManager.GET_META_DATA);
			Bundle metaData = info.metaData;
			return fromMetaData(metaData == null ? null : metaData.getString(META_IDE_CERT));
		} catch (PackageManager.NameNotFoundException e) {
			return null;
		} catch (RuntimeException e) {
			RuntimeLog.w("Could not read the baked CoGo certificate", e);
			return null;
		}
	}

	static CallerCheck forApp(Context context) {
		return new CallerCheck(new PackageManagerIdentity(context.getPackageManager()), bakedCert(context));
	}

	/** The digest in a meta-data value, or null when it is missing or not "sha256:" plus a digest. */
	static String fromMetaData(String value) {
		if (value == null || !value.startsWith(META_IDE_CERT_PREFIX)) {
			return null;
		}
		return normalizeCert(value.substring(META_IDE_CERT_PREFIX.length()));
	}

	/**
	 * @param packagesForUid
	 *            what PackageManager.getPackagesForUid returned for the calling uid; may be null
	 * @return true only when the calling uid owns CoGo's package
	 */
	static boolean isIde(String[] packagesForUid) {
		if (packagesForUid == null) {
			return false;
		}
		for (String name : packagesForUid) {
			if (IDE_PACKAGE.equals(name)) {
				return true;
			}
		}
		return false;
	}

	/** SHA-256 of the last certificate, the newest in a rotation history; null when there is none. */
	static String lastCertSha256(byte[][] certs) {
		if (certs == null || certs.length == 0) {
			return null;
		}
		return sha256Hex(certs[certs.length - 1]);
	}

	/** The digest as 64 lowercase hex digits, or null when it is not one. */
	static String normalizeCert(String cert) {
		if (cert == null) {
			return null;
		}
		String lower = cert.trim().toLowerCase(Locale.ROOT);
		if (lower.length() != 64) {
			return null;
		}
		for (int i = 0; i < lower.length(); i++) {
			char c = lower.charAt(i);
			if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
				return null;
			}
		}
		return lower;
	}

	/** SHA-256 of the one certificate; null when there are none or several. */
	static String onlyCertSha256(byte[][] certs) {
		if (certs == null || certs.length != 1) {
			return null;
		}
		return sha256Hex(certs[0]);
	}

	static String sha256Hex(byte[] bytes) {
		if (bytes == null) {
			return null;
		}
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
			StringBuilder hex = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
			}
			return hex.toString();
		} catch (NoSuchAlgorithmException e) {
			return null;
		}
	}

	private final String ideCert;

	private final Identity identity;

	CallerCheck(Identity identity, String bakedCert) {
		this.identity = identity;
		this.ideCert = normalizeCert(bakedCert);
	}

	/** Throws SecurityException unless {@link #isIde(int)}. */
	void enforce(int uid, String op) {
		if (!isIde(uid)) {
			SecurityException error = new SecurityException("Rejected " + op + " from uid " + uid);
			RuntimeLog.w("Rejected a call that did not come from CoGo", error);
			throw error;
		}
	}

	/** True only when {@code uid} owns CoGo's package and that package is signed with the baked certificate. A build with no baked certificate trusts nobody. */
	boolean isIde(int uid) {
		if (ideCert == null || !isIde(identity.packagesForUid(uid))) {
			return false;
		}
		return ideCert.equals(identity.signingCertSha256(IDE_PACKAGE));
	}

	/** What the check needs from PackageManager; a seam so tests need no installed packages. */
	interface Identity {

		/** PackageManager.getPackagesForUid; may be null. */
		String[] packagesForUid(int uid);

		/** Lowercase hex SHA-256 of the package's current signing certificate, or null when unreadable or ambiguous. */
		String signingCertSha256(String packageName);
	}

	/** Reads the caller's identity from PackageManager, computing the digest the way CoGo computes its own. */
	static final class PackageManagerIdentity implements Identity {

		/** Mirrors CoGo's currentSigningCertSha256 (QuickBuildInstallAdapters.kt), so both sides digest the same certificate. */
		@TargetApi(28)
		private static String currentCertSha256(PackageInfo info) {
			SigningInfo signingInfo = info.signingInfo;
			if (signingInfo == null) {
				return null;
			}
			Signature[] signers = signingInfo.hasMultipleSigners() ? signingInfo.getApkContentsSigners() : signingInfo.getSigningCertificateHistory();
			return lastCertSha256(toBytes(signers));
		}

		/** Below API 28 there is no rotation history: accept exactly one signature. */
		@SuppressWarnings("deprecation")
		private static String singleCertSha256(PackageInfo info) {
			return onlyCertSha256(toBytes(info.signatures));
		}

		private static byte[][] toBytes(Signature[] signatures) {
			if (signatures == null) {
				return null;
			}
			byte[][] bytes = new byte[signatures.length][];
			for (int i = 0; i < signatures.length; i++) {
				bytes[i] = signatures[i] == null ? null : signatures[i].toByteArray();
			}
			return bytes;
		}

		private final PackageManager packageManager;

		PackageManagerIdentity(PackageManager packageManager) {
			this.packageManager = packageManager;
		}

		@Override
		public String[] packagesForUid(int uid) {
			return packageManager.getPackagesForUid(uid);
		}

		@Override
		@SuppressWarnings("deprecation")
		public String signingCertSha256(String packageName) {
			try {
				if (Build.VERSION.SDK_INT >= 28) {
					return currentCertSha256(packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES));
				}
				return singleCertSha256(packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES));
			} catch (PackageManager.NameNotFoundException e) {
				return null;
			} catch (RuntimeException e) {
				RuntimeLog.w("Could not read the signing certificate of " + packageName, e);
				return null;
			}
		}
	}
}
