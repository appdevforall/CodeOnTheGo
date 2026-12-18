package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CallerCheckTest {

	/** SHA-256 of the bytes "ide". */
	static final String IDE_CERT = CallerCheck.sha256Hex("ide".getBytes(StandardCharsets.US_ASCII));

	static final int IDE_UID = 10100;

	/** A fake PackageManager view: uid -> packages, package -> certificate digest. */
	static final class FakeIdentity implements CallerCheck.Identity {

		final Map<String, String> certs = new HashMap<>();
		final Map<Integer, String[]> uids = new HashMap<>();

		@Override
		public String[] packagesForUid(int uid) {
			return uids.get(uid);
		}

		@Override
		public String signingCertSha256(String packageName) {
			return certs.get(packageName);
		}

		FakeIdentity with(int uid, String packageName, String cert) {
			uids.put(uid, new String[]{packageName});
			certs.put(packageName, cert);
			return this;
		}
	}

	@Test
	void foreignUidIsRejected() {
		assertThat(CallerCheck.isIde(new String[]{"com.example.attacker"})).isFalse();
	}

	@Test
	void ideNameWithAnotherCertificateIsRejected() {
		FakeIdentity identity = new FakeIdentity().with(IDE_UID, CallerCheck.IDE_PACKAGE, CallerCheck.sha256Hex(new byte[]{1}));

		assertThat(new CallerCheck(identity, IDE_CERT).isIde(IDE_UID)).isFalse();
	}

	@Test
	void ideNameWithTheBakedCertificateIsAccepted() {
		FakeIdentity identity = new FakeIdentity().with(IDE_UID, CallerCheck.IDE_PACKAGE, IDE_CERT);

		assertThat(new CallerCheck(identity, IDE_CERT.toUpperCase()).isIde(IDE_UID)).isTrue();
	}

	@Test
	void ideUidIsAccepted() {
		assertThat(CallerCheck.isIde(new String[]{"com.example.shared", "org.appdevforall.codeonthego"})).isTrue();
	}

	@Test
	void lastCertificateOfAHistoryIsTheCurrentOne() {
		byte[] old = {1};
		byte[] current = {2};

		assertThat(CallerCheck.lastCertSha256(new byte[][]{old, current})).isEqualTo(CallerCheck.sha256Hex(current));
		assertThat(CallerCheck.lastCertSha256(new byte[0][])).isNull();
		assertThat(CallerCheck.lastCertSha256(null)).isNull();
	}

	@Test
	void lookalikePackageIsRejected() {
		assertThat(CallerCheck.isIde(new String[]{"org.appdevforall.codeonthego.evil"})).isFalse();
	}

	@Test
	void metaDataNeedsThePrefixAndADigest() {
		assertThat(CallerCheck.fromMetaData("sha256:" + IDE_CERT)).isEqualTo(IDE_CERT);
		assertThat(CallerCheck.fromMetaData(IDE_CERT)).isNull();
		assertThat(CallerCheck.fromMetaData("sha256:")).isNull();
		assertThat(CallerCheck.fromMetaData(null)).isNull();
	}

	@Test
	void missingBakedCertificateTrustsNobody() {
		FakeIdentity identity = new FakeIdentity().with(IDE_UID, CallerCheck.IDE_PACKAGE, IDE_CERT);

		assertThat(new CallerCheck(identity, null).isIde(IDE_UID)).isFalse();
		assertThat(new CallerCheck(identity, "").isIde(IDE_UID)).isFalse();
	}

	@Test
	void normalizeAcceptsOnlySixtyFourHexDigits() {
		assertThat(CallerCheck.normalizeCert(" " + IDE_CERT.toUpperCase() + "\n")).isEqualTo(IDE_CERT);
		assertThat(CallerCheck.normalizeCert(IDE_CERT.substring(1))).isNull();
		assertThat(CallerCheck.normalizeCert(IDE_CERT.substring(1) + "g")).isNull();
	}

	@Test
	void sha256IsLowercaseHex() {
		// SHA-256("abc"), FIPS 180-2 test vector.
		assertThat(CallerCheck.sha256Hex("abc".getBytes(StandardCharsets.US_ASCII))).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
	}

	@Test
	void singleSignerOnlyBelowApi28() {
		byte[] one = {1};

		assertThat(CallerCheck.onlyCertSha256(new byte[][]{one})).isEqualTo(CallerCheck.sha256Hex(one));
		assertThat(CallerCheck.onlyCertSha256(new byte[][]{one, {2}})).isNull();
		assertThat(CallerCheck.onlyCertSha256(new byte[0][])).isNull();
	}

	@Test
	void unknownUidIsRejected() {
		assertThat(CallerCheck.isIde(null)).isFalse();
		assertThat(CallerCheck.isIde(new String[0])).isFalse();
		assertThat(new CallerCheck(new FakeIdentity(), IDE_CERT).isIde(IDE_UID)).isFalse();
	}
}
