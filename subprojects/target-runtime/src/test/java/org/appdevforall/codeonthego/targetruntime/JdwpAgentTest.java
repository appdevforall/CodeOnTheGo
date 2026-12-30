package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class JdwpAgentTest {

	private static final String ART = "/apex/com.android.art/lib64/libjdwp.so";
	private static final String RUNTIME = "/apex/com.android.runtime/lib64/libjdwp.so";
	private static final String SYSTEM = "/system/lib64/libjdwp.so";

	private static String find(String... existing) {
		return JdwpAgent.libjdwpPath(true, Arrays.asList(existing)::contains);
	}

	@Test
	void a32BitProcessLooksInLib() {
		List<String> asked = new ArrayList<>();

		JdwpAgent.libjdwpPath(false, path -> {
			asked.add(path);
			return false;
		});

		assertThat(asked).containsExactly("/apex/com.android.art/lib/libjdwp.so", "/apex/com.android.runtime/lib/libjdwp.so", "/system/lib/libjdwp.so").inOrder();
	}

	@Test
	void noLibraryIsNull() {
		assertThat(find()).isNull();
	}

	@Test
	void optionsConnectOutToLoopbackWithoutSuspending() {
		assertThat(JdwpAgent.options(41234)).isEqualTo("transport=dt_socket,server=n,suspend=n,address=127.0.0.1:41234");
	}

	@Test
	void theNewestLocationThatExistsWins() {
		assertThat(find(ART, RUNTIME, SYSTEM)).isEqualTo(ART);
		assertThat(find(RUNTIME, SYSTEM)).isEqualTo(RUNTIME);
		assertThat(find(SYSTEM)).isEqualTo(SYSTEM);
	}
}
