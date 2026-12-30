package org.appdevforall.codeonthego.targetruntime;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.Range;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.Test;

/** A crash in the start CoGo makes to arm the app is held; any other is reported (ADFA-7162). */
public class HiddenStartCrashTest {

	private static final long HOLD_MS = 3000;
	private static final long CALL_WAIT_MS = 1000;

	private final List<Throwable> reported = new CopyOnWriteArrayList<>();
	private final Throwable crash = new IllegalStateException("startForegroundService refused");
	private final CountDownLatch called = new CountDownLatch(1);
	private final HiddenStartCrash handler = new HiddenStartCrash((thread, error) -> reported.add(error), called, HOLD_MS, CALL_WAIT_MS);

	@Test
	public void aCrashAfterCoGoCalledIsHeldAndReportedIfNobodyEndsTheApp() {
		called.countDown();
		assertThat(crash()).isAtLeast(HOLD_MS * 3 / 4);
		assertThat(reported).containsExactly(crash);
	}

	@Test
	public void aCrashInANormalStartIsReportedAfterTheShortWait() {
		assertThat(crash()).isIn(Range.closedOpen(CALL_WAIT_MS * 3 / 4, HOLD_MS * 3 / 4));
		assertThat(reported).containsExactly(crash);
	}

	@Test
	public void aCrashJustBeforeCoGoCallsIsHeldOnAnyThread() throws InterruptedException {
		Thread worker = new Thread(() -> {
			throw new IllegalStateException(crash);
		});
		worker.setUncaughtExceptionHandler(handler);
		worker.start();
		Thread.sleep(CALL_WAIT_MS / 4);
		called.countDown();
		worker.join(CALL_WAIT_MS * 2);
		assertThat(reported).isEmpty();

		worker.join(HOLD_MS * 5);
		assertThat(reported).hasSize(1);
	}

	@Test
	public void aCrashLongAfterTheStartIsReportedAtOnce() throws InterruptedException {
		called.countDown();
		Thread.sleep(HOLD_MS + 50);
		assertThat(crash()).isLessThan(CALL_WAIT_MS);
		assertThat(reported).containsExactly(crash);
	}

	/** How long the report took, in ms. */
	private long crash() {
		long start = System.nanoTime();
		handler.uncaughtException(Thread.currentThread(), crash);
		return (System.nanoTime() - start) / 1_000_000;
	}
}
