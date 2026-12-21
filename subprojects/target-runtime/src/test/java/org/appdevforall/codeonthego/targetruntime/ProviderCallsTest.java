package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import android.net.Uri;
import android.os.Bundle;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** The provider CoGo arms the debugger through (ADFA-7162): who it answers, and what it writes. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class ProviderCallsTest {

	private static final int FOREIGN_UID = 10200;

	private static CallerCheckTest.FakeIdentity ide() {
		return new CallerCheckTest.FakeIdentity().with(CallerCheckTest.IDE_UID, CallerCheck.IDE_PACKAGE, CallerCheckTest.IDE_CERT);
	}

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private int exits;

	@Test
	public void armJdwpWritesOneMarker() throws IOException {
		File dataDir = folder.getRoot();
		ProviderCalls calls = calls(ide(), true);

		Bundle first = calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234");
		Bundle second = calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "50000");

		assertThat(first.getBoolean(TargetRuntimeInstaller.KEY_ARMED)).isTrue();
		assertThat(second.getBoolean(TargetRuntimeInstaller.KEY_ARMED)).isTrue();
		assertThat(dataDir.list()).asList().containsExactly(JdwpMarker.FILE_NAME);
		String marker = new String(Files.readAllBytes(new File(dataDir, JdwpMarker.FILE_NAME).toPath()), StandardCharsets.US_ASCII);
		assertThat(marker).startsWith("50000 ");
		assertThat(marker).endsWith(" com.example.app:main\n");
	}

	@Test
	public void badPortIsAnsweredNotArmed() {
		Bundle reply = calls(ide(), true).call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "not-a-port");

		assertThat(reply.getBoolean(TargetRuntimeInstaller.KEY_ARMED, true)).isFalse();
		assertThat(folder.getRoot().list()).isEmpty();
	}

	@Test
	public void dataMethodsThrow() {
		TargetRuntimeInstaller provider = new TargetRuntimeInstaller();
		Uri uri = Uri.parse("content://com.example.app.cotg-target-runtime/x");

		assertThrows(SecurityException.class, () -> provider.query(uri, null, null, null, null));
		assertThrows(SecurityException.class, () -> provider.insert(uri, null));
		assertThrows(SecurityException.class, () -> provider.update(uri, null, null, null));
		assertThrows(SecurityException.class, () -> provider.delete(uri, null, null));
		assertThrows(SecurityException.class, () -> provider.getType(uri));
		assertThrows(SecurityException.class, () -> provider.openFile(uri, "r"));
	}

	@Test
	public void exitProcessEndsTheProcessForCoGo() {
		calls(ide(), true).call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_EXIT_PROCESS, null);

		assertThat(exits).isEqualTo(1);
	}

	@Test
	public void foreignUidIsRefused() {
		CallerCheckTest.FakeIdentity identity = ide().with(FOREIGN_UID, "com.example.attacker", CallerCheckTest.IDE_CERT);
		ProviderCalls calls = calls(identity, true);

		assertThrows(SecurityException.class, () -> calls.call(FOREIGN_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234"));
		assertThrows(SecurityException.class, () -> calls.call(FOREIGN_UID, TargetRuntimeInstaller.METHOD_EXIT_PROCESS, null));
		assertThrows(SecurityException.class, () -> calls.call(FOREIGN_UID, TargetRuntimeInstaller.METHOD_PING, null));
		assertThat(folder.getRoot().list()).isEmpty();
		assertThat(exits).isEqualTo(0);
	}

	@Test
	public void ideNameWithTheWrongCertificateIsRefused() {
		CallerCheckTest.FakeIdentity identity = new CallerCheckTest.FakeIdentity().with(CallerCheckTest.IDE_UID, CallerCheck.IDE_PACKAGE, CallerCheck.sha256Hex(new byte[]{7}));
		ProviderCalls calls = calls(identity, true);

		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234"));
		assertThat(folder.getRoot().list()).isEmpty();
	}

	@Test
	public void notEligibleIsRefusedEvenForCoGo() {
		ProviderCalls calls = calls(ide(), false);

		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234"));
		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_PING, null));
		assertThat(folder.getRoot().list()).isEmpty();
	}

	@Test
	public void pingAnswersCoGo() {
		Bundle reply = calls(ide(), true).call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_PING, null);

		assertThat(reply).isNotNull();
		assertThat(reply.containsKey(TargetRuntimeInstaller.KEY_PID)).isTrue();
	}

	@Test
	public void providerWithNoBakedCertificateRefusesItsCaller() {
		// The real wiring: Binder.getCallingUid(), PackageManager and the provider's own meta-data,
		// which this test build does not carry, so nobody is trusted.
		TargetRuntimeInstaller provider = Robolectric.setupContentProvider(TargetRuntimeInstaller.class, "com.example.app" + TargetRuntimeInstaller.AUTHORITY_SUFFIX);

		assertThrows(SecurityException.class, () -> provider.call(TargetRuntimeInstaller.METHOD_PING, null, null));
	}

	@Test
	public void unknownMethodThrowsForCoGo() {
		ProviderCalls calls = calls(ide(), true);

		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, "dumpEverything", null));
		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, null, null));
	}

	private ProviderCalls calls(CallerCheck.Identity identity, boolean eligible) {
		return new ProviderCalls(new CallerCheck(identity, CallerCheckTest.IDE_CERT), eligible, folder.getRoot(), "com.example.app:main", new Runnable() {

			@Override
			public void run() {
				exits++;
			}
		});
	}
}
