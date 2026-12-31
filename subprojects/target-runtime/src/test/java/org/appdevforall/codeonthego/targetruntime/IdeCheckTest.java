package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class IdeCheckTest {

	/** SHA-256 of the bytes "ide". */
	static final String IDE_CERT = IdeCheck.sha256Hex("ide".getBytes(StandardCharsets.US_ASCII));

	private static IdeCheck installed(String installedCert, String bakedCert) {
		return new IdeCheck(packageName -> IdeCheck.IDE_PACKAGE.equals(packageName) ? installedCert : null, bakedCert);
	}

	@Test
	void anotherCertificateIsRejected() {
		assertThat(installed(IdeCheck.sha256Hex(new byte[]{1}), IDE_CERT).isTrusted()).isFalse();
	}

	@Test
	void lastCertificateOfAHistoryIsTheCurrentOne() {
		byte[] old = {1};
		byte[] current = {2};

		assertThat(IdeCheck.lastCertSha256(new byte[][]{old, current})).isEqualTo(IdeCheck.sha256Hex(current));
		assertThat(IdeCheck.lastCertSha256(new byte[0][])).isNull();
		assertThat(IdeCheck.lastCertSha256(null)).isNull();
	}

	@Test
	void metaDataNeedsThePrefixAndADigest() {
		assertThat(IdeCheck.fromMetaData("sha256:" + IDE_CERT)).isEqualTo(IDE_CERT);
		assertThat(IdeCheck.fromMetaData(IDE_CERT)).isNull();
		assertThat(IdeCheck.fromMetaData("sha256:")).isNull();
		assertThat(IdeCheck.fromMetaData(null)).isNull();
	}

	@Test
	void missingBakedCertificateTrustsNobody() {
		assertThat(installed(IDE_CERT, null).isTrusted()).isFalse();
		assertThat(installed(IDE_CERT, "").isTrusted()).isFalse();
		// Neither side has one: two missing certificates are not a match.
		assertThat(installed(null, null).isTrusted()).isFalse();
	}

	@Test
	void normalizeAcceptsOnlySixtyFourHexDigits() {
		assertThat(IdeCheck.normalizeCert(" " + IDE_CERT.toUpperCase() + "\n")).isEqualTo(IDE_CERT);
		assertThat(IdeCheck.normalizeCert(IDE_CERT.substring(1))).isNull();
		assertThat(IdeCheck.normalizeCert(IDE_CERT.substring(1) + "g")).isNull();
	}

	@Test
	void sha256IsLowercaseHex() {
		// SHA-256("abc"), FIPS 180-2 test vector.
		assertThat(IdeCheck.sha256Hex("abc".getBytes(StandardCharsets.US_ASCII))).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
	}

	@Test
	void singleSignerOnlyBelowApi28() {
		byte[] one = {1};

		assertThat(IdeCheck.onlyCertSha256(new byte[][]{one})).isEqualTo(IdeCheck.sha256Hex(one));
		assertThat(IdeCheck.onlyCertSha256(new byte[][]{one, {2}})).isNull();
		assertThat(IdeCheck.onlyCertSha256(new byte[0][])).isNull();
	}

	@Test
	void theBakedCertificateIsAccepted() {
		assertThat(installed(IDE_CERT, IDE_CERT.toUpperCase()).isTrusted()).isTrue();
	}

	@Test
	void withoutCoGoNobodyIsTrusted() {
		assertThat(installed(null, IDE_CERT).isTrusted()).isFalse();
	}
}
