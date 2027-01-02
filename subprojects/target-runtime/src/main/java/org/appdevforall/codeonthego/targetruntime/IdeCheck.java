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
 * Decides whether the installed CoGo is the one that built this app: its package must be signed with the certificate whose SHA-256 the build baked into the provider's meta-data ({@code cotg.ide.cert}, ADFA-7162). The package name alone is not enough: on a phone without CoGo any app can take that name, and whoever listens on the debugger's port can run code in this app.
 */
final class IdeCheck {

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

	/** The digest in a meta-data value, or null when it is missing or not "sha256:" plus a digest. */
	static String fromMetaData(String value) {
		if (value == null || !value.startsWith(META_IDE_CERT_PREFIX)) {
			return null;
		}
		return normalizeCert(value.substring(META_IDE_CERT_PREFIX.length()));
	}

	/** Reads the certificates from PackageManager. Not for a normal start, which should not pay for that. */
	static boolean isTrusted(Context context) {
		return new IdeCheck(new PackageManagerCertificates(context.getPackageManager()), bakedCert(context)).isTrusted();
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

	private final Certificates certificates;

	IdeCheck(Certificates certificates, String bakedCert) {
		this.certificates = certificates;
		this.ideCert = normalizeCert(bakedCert);
	}

	/** True only when CoGo's package is signed with the baked certificate. A build with no baked certificate trusts nobody. */
	boolean isTrusted() {
		return ideCert != null && ideCert.equals(certificates.signingCertSha256(IDE_PACKAGE));
	}

	/** What the check needs from PackageManager; a seam so tests need no installed packages. */
	interface Certificates {

		/** Lowercase hex SHA-256 of the package's current signing certificate, or null when unreadable or ambiguous. */
		String signingCertSha256(String packageName);
	}

	/** Computes the digest the way CoGo computes its own. */
	static final class PackageManagerCertificates implements Certificates {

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

		PackageManagerCertificates(PackageManager packageManager) {
			this.packageManager = packageManager;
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
