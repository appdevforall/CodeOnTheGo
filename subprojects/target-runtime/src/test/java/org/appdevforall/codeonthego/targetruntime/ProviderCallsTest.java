package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Bundle;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.shadows.ShadowPackageManager;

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
		ProviderCalls calls = debuggable(ide());

		Bundle first = calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234");
		Bundle second = calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "50000");

		assertThat(first.getBoolean(TargetRuntimeInstaller.KEY_ARMED)).isTrue();
		assertThat(second.getBoolean(TargetRuntimeInstaller.KEY_ARMED)).isTrue();
		assertThat(dataDir.list()).asList().containsExactly(TargetRuntimeInstaller.MARKER_NAME);
		String marker = new String(Files.readAllBytes(new File(dataDir, TargetRuntimeInstaller.MARKER_NAME).toPath()), StandardCharsets.US_ASCII);
		assertThat(marker).startsWith("50000 ");
	}

	@Test
	public void badPortIsAnsweredNotArmed() {
		Bundle reply = debuggable(ide()).call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "not-a-port");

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
		debuggable(ide()).call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_EXIT_PROCESS, null);

		assertThat(exits).isEqualTo(1);
	}

	@Test
	public void foreignUidIsRefused() {
		CallerCheckTest.FakeIdentity identity = ide().with(FOREIGN_UID, "com.example.attacker", CallerCheckTest.IDE_CERT);
		ProviderCalls calls = debuggable(identity);

		assertThrows(SecurityException.class, () -> calls.call(FOREIGN_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234"));
		assertThrows(SecurityException.class, () -> calls.call(FOREIGN_UID, TargetRuntimeInstaller.METHOD_EXIT_PROCESS, null));
		assertThat(folder.getRoot().list()).isEmpty();
		assertThat(exits).isEqualTo(0);
	}

	@Test
	public void ideNameWithTheWrongCertificateIsRefused() {
		CallerCheckTest.FakeIdentity identity = new CallerCheckTest.FakeIdentity().with(CallerCheckTest.IDE_UID, CallerCheck.IDE_PACKAGE, CallerCheck.sha256Hex(new byte[]{7}));
		ProviderCalls calls = debuggable(identity);

		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234"));
		assertThat(folder.getRoot().list()).isEmpty();
	}

	@Test
	public void notDebuggableIsRefusedEvenForCoGo() {
		ProviderCalls calls = calls(ide(), 0);

		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234"));
		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, TargetRuntimeInstaller.METHOD_EXIT_PROCESS, null));
		assertThat(folder.getRoot().list()).isEmpty();
		assertThat(exits).isEqualTo(0);
	}

	@Test
	public void onCreateNeverThrows() {
		// A provider that was never attached has no context, so the start-up path throws inside.
		assertThat(new TargetRuntimeInstaller().onCreate()).isTrue();
	}

	@Test
	public void onlyADebuggableAppHoldsCrashes() {
		Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
		ApplicationInfo app = RuntimeEnvironment.getApplication().getApplicationInfo();
		try {
			app.flags &= ~ApplicationInfo.FLAG_DEBUGGABLE;
			Robolectric.setupContentProvider(TargetRuntimeInstaller.class);
			assertThat(Thread.getDefaultUncaughtExceptionHandler()).isSameInstanceAs(before);

			app.flags |= ApplicationInfo.FLAG_DEBUGGABLE;
			Robolectric.setupContentProvider(TargetRuntimeInstaller.class);
			assertThat(Thread.getDefaultUncaughtExceptionHandler()).isInstanceOf(HiddenStartCrash.class);
		} finally {
			Thread.setDefaultUncaughtExceptionHandler(before);
		}
	}

	@Test
	public void providerWithNoBakedCertificateRefusesItsCaller() {
		// The real wiring: Binder.getCallingUid(), PackageManager and the provider's own meta-data,
		// which this test build does not carry, so nobody is trusted.
		TargetRuntimeInstaller provider = Robolectric.setupContentProvider(TargetRuntimeInstaller.class, "com.example.app" + TargetRuntimeInstaller.AUTHORITY_SUFFIX);

		assertThrows(SecurityException.class, () -> provider.call(TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234", null));
		// Or any app could hold back this one's crashes
		assertThat(provider.called.getCount()).isEqualTo(1);
	}

	@Test
	public void realWiringAcceptsCoGoSignedWithTheBakedCertificate() {
		TargetRuntimeInstaller provider = providerTrusting(CallerCheckTest.IDE_CERT);

		Bundle reply = provider.call(TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234", null);
		assertThat(provider.called.getCount()).isEqualTo(0);

		assertThat(reply.getBoolean(TargetRuntimeInstaller.KEY_ARMED)).isTrue();
	}

	@Test
	public void realWiringRefusesCoGoSignedWithAnotherCertificate() {
		TargetRuntimeInstaller provider = providerTrusting(CallerCheck.sha256Hex(new byte[]{7}));

		assertThrows(SecurityException.class, () -> provider.call(TargetRuntimeInstaller.METHOD_ARM_JDWP, "41234", null));
	}

	@After
	public void resetCaller() {
		ShadowBinder.reset();
	}

	@Test
	public void unknownMethodThrowsForCoGo() {
		ProviderCalls calls = debuggable(ide());

		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, "ping", null));
		assertThrows(SecurityException.class, () -> calls.call(CallerCheckTest.IDE_UID, null, null));
	}

	private ProviderCalls calls(CallerCheck.Identity identity, int applicationFlags) {
		return new ProviderCalls(new CallerCheck(identity, CallerCheckTest.IDE_CERT), applicationFlags, folder.getRoot(), () -> exits++);
	}

	private ProviderCalls debuggable(CallerCheck.Identity identity) {
		return calls(identity, ApplicationInfo.FLAG_DEBUGGABLE);
	}

	/**
	 * The real provider in a debuggable app that bakes {@code bakedCert}, called by the uid of an installed CoGo signed with the bytes "ide".
	 */
	private TargetRuntimeInstaller providerTrusting(String bakedCert) {
		Context context = RuntimeEnvironment.getApplication();
		context.getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
		ShadowPackageManager packageManager = shadowOf(context.getPackageManager());

		SigningInfo signingInfo = Shadow.newInstanceOf(SigningInfo.class);
		shadowOf(signingInfo).setSignatures(new Signature[]{new Signature("ide".getBytes(StandardCharsets.US_ASCII))});
		PackageInfo ide = new PackageInfo();
		ide.packageName = CallerCheck.IDE_PACKAGE;
		ide.applicationInfo = new ApplicationInfo();
		ide.applicationInfo.packageName = CallerCheck.IDE_PACKAGE;
		ide.applicationInfo.uid = CallerCheckTest.IDE_UID;
		ide.signingInfo = signingInfo;
		packageManager.installPackage(ide);
		packageManager.setPackagesForUid(CallerCheckTest.IDE_UID, CallerCheck.IDE_PACKAGE);

		ProviderInfo info = new ProviderInfo();
		info.packageName = context.getPackageName();
		info.name = TargetRuntimeInstaller.class.getName();
		info.authority = context.getPackageName() + TargetRuntimeInstaller.AUTHORITY_SUFFIX;
		info.applicationInfo = context.getApplicationInfo();
		info.metaData = new Bundle();
		info.metaData.putString(CallerCheck.META_IDE_CERT, CallerCheck.META_IDE_CERT_PREFIX + bakedCert);
		packageManager.addOrUpdateProvider(info);

		TargetRuntimeInstaller provider = Robolectric.setupContentProvider(TargetRuntimeInstaller.class, info.authority);
		ShadowBinder.setCallingUid(CallerCheckTest.IDE_UID);
		return provider;
	}
}
