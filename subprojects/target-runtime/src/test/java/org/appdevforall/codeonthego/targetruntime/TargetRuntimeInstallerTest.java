package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Bundle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TargetRuntimeInstallerTest {

	private final Application app = RuntimeEnvironment.getApplication();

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
	@Config(sdk = 27)
	public void nothingHappensBeforeAndroid9() {
		start(true);

		assertThat(questions()).isEmpty();
	}

	@Test
	public void onCreateNeverThrows() {
		// A provider that was never attached has no context, so the start-up path throws inside.
		assertThat(new TargetRuntimeInstaller().onCreate()).isTrue();
	}

	@Test
	public void onlyADebuggableAppTalksToCoGo() {
		start(false);
		assertThat(questions()).isEmpty();
		assertThat(shadowOf(app).hasReceiverForIntent(new Intent(ExitReceiver.ACTION))).isFalse();

		start(true);
		assertThat(questions()).containsExactly(PortQuestion.ACTION);
		assertThat(shadowOf(app).hasReceiverForIntent(new Intent(ExitReceiver.ACTION))).isTrue();
	}

	@Test
	public void realWiringTrustsOnlyCoGoSignedWithTheBakedCertificate() {
		installCoGo();

		bake(IdeCheckTest.IDE_CERT);
		assertThat(IdeCheck.isTrusted(app)).isTrue();

		bake(IdeCheck.sha256Hex(new byte[]{7}));
		assertThat(IdeCheck.isTrusted(app)).isFalse();
	}

	@Test
	public void withoutABakedCertificateNobodyIsTrusted() {
		installCoGo();

		assertThat(IdeCheck.isTrusted(app)).isFalse();
	}

	/** Bakes {@code cert} into this app's provider, as TargetRuntimePlugin does. */
	private void bake(String cert) {
		ProviderInfo info = new ProviderInfo();
		info.packageName = app.getPackageName();
		info.name = TargetRuntimeInstaller.class.getName();
		info.authority = app.getPackageName() + TargetRuntimeInstaller.AUTHORITY_SUFFIX;
		info.applicationInfo = app.getApplicationInfo();
		info.metaData = new Bundle();
		info.metaData.putString(IdeCheck.META_IDE_CERT, IdeCheck.META_IDE_CERT_PREFIX + cert);
		shadowOf(app.getPackageManager()).addOrUpdateProvider(info);
	}

	/** Installs a CoGo signed with the bytes "ide". */
	private void installCoGo() {
		SigningInfo signingInfo = Shadow.newInstanceOf(SigningInfo.class);
		shadowOf(signingInfo).setSignatures(new Signature[]{new Signature("ide".getBytes(StandardCharsets.US_ASCII))});
		PackageInfo ide = new PackageInfo();
		ide.packageName = IdeCheck.IDE_PACKAGE;
		ide.applicationInfo = new ApplicationInfo();
		ide.applicationInfo.packageName = IdeCheck.IDE_PACKAGE;
		ide.signingInfo = signingInfo;
		shadowOf(app.getPackageManager()).installPackage(ide);
	}

	private List<String> questions() {
		List<String> actions = new ArrayList<>();
		for (Intent intent : shadowOf(app).getBroadcastIntents()) {
			actions.add(intent.getAction());
		}
		return actions;
	}

	private void start(boolean debuggable) {
		ApplicationInfo info = app.getApplicationInfo();
		info.flags = debuggable ? info.flags | ApplicationInfo.FLAG_DEBUGGABLE : info.flags & ~ApplicationInfo.FLAG_DEBUGGABLE;
		Robolectric.setupContentProvider(TargetRuntimeInstaller.class);
	}
}
