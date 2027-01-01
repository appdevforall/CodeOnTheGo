import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import org.appdevforall.sqlitedebugger.engine.JavaScriptBridge;

/** Host test of sqlitedbg_js.c (ADFA-7872), run by test.sh. */
public class JavaScriptTest {
	private static final Object[] NONE = {};
	private static int checks;
	private static int failures;
	private static final AtomicLong RUN = new AtomicLong();

	private static volatile String logged;

	public static void main(String[] a) throws Exception {
		System.loadLibrary("sqlitedbgjs");
		Object[] args = {5L, 99.5, "caf\u00e9 \ud83d\ude00\u0000x", null, new byte[]{1, (byte) 255}, Long.MAX_VALUE};
		met("args[0] === 5 && args[1] === 99.5 && args[3] === null && args.length === 6", args);
		met("args[2] === 'caf\u00e9 \ud83d\ude00\\0x'", args);
		met("args[4] instanceof Uint8Array && args[4][1] === 255", args);
		met("args[5] === 9223372036854775807n && args[5] > 5", args);
		met("args.some(v => v === 99.5) && args.indexOf(5) === 0 && [...args].length === 6", args);
		met("/^caf/.test(args[2]) // a comment", args);
		unmet("args[0] > 5", args);
		unmet("0", args);

		Object[] names = {"price", "name"};
		Object[] stored = {150.0, "abc"};
		is(run("values.price > 100 && values.NAME.length == 3", args, names, stored, 1000), "1");
		is(run("'price' in values && !('foo' in values)", args, names, stored, 1000), "1");
		// A value the statement does not have: not met, whatever the condition makes of it.
		is(run("values.foo === undefined", args, names, stored, 1000), "0");
		is(run("!values.foo", args, names, stored, 1000), "0");
		is(run("!args[6]", args, names, stored, 1000), "0");
		is(run("values.toString", args, names, stored, 1000), "0");

		is(check("args[0] >"), "ESyntaxError: ");
		is(check("args[0] > 5; 1"), "ESyntaxError: ");
		is(check("args[0] > 5"), "1");
		is(run("foo > 5", args, names, stored, 1000), "EReferenceError: foo is not defined");
		is(run("(() => { throw 'mine' })()", args, names, stored, 1000), "Emine");
		is(run("typeof require + typeof std + typeof os + typeof fetch == 'undefined'.repeat(4)", args, names, stored, 1000), "1");

		met("(globalThis.n = (globalThis.n || 0) + 1) == 1", args);
		met("(globalThis.n = (globalThis.n || 0) + 1) == 2", args);
		for (String endless : new String[]{"(() => { for (;;); })()", "(() => { for (;;) try { for (;;); } catch (e) { } })()",
				"(() => { throw { toString() { for (;;); } } })()", "/(a+)+$/.test('a'.repeat(50) + 'b')",
				// Each round is slow.
				"(() => { for (;;) 'a'.repeat(5e6).indexOf('b'); })()"}) {
			long t = System.nanoTime();
			is(run(endless, args, names, stored, 200), "T");
			long ms = (System.nanoTime() - t) / 1000000;
			check(ms >= 190 && ms < 1500, endless + " ended after " + ms + " ms");
			met("args[0] == 5", args);
		}
		check(run("(() => { const a = []; for (;;) a.push('x'.repeat(100000) + a.length); })()", args, names, stored, 5000).startsWith("E"),
				"memory has a limit");
		met("args[0] == 5", args);

		// Without a limit it runs on, until it is stopped; also one that waited for another to end.
		String forever = "(() => { for (;;); })()";
		String[] ended = new String[2];
		Thread[] stopped = new Thread[2];
		long first = RUN.get() + 1;
		for (int i = 0; i < 2; i++) {
			int n = i;
			stopped[i] = new Thread(() -> ended[n] = run(forever, args, names, stored, 0));
			stopped[i].start();
			Thread.sleep(100);
		}
		JavaScriptBridge.stop(first + 7);
		Thread.sleep(1500);
		check(stopped[0].isAlive() && stopped[1].isAlive(), "no limit");
		// The debugger repeats it too.
		for (int i = 0; i < 2; i++)
			for (int n = 0; n < 100 && stopped[i].isAlive(); n++) {
				JavaScriptBridge.stop(first + i);
				stopped[i].join(50);
			}
		is(ended[0], "T");
		is(ended[1], "T");
		met("args[0] == 5", args);

		met("statement.sql === 'the sql' && statement.database === 'the database' && statement.thread === 'the thread' && statement.mainThread === true", args);
		met("statement.tables[0].verb === 'UPDATE' && statement.tables[1].column === null && statement.tables.length === 2", args);
		met("statement.transaction.open && !statement.transaction.writes", args);
		met("stack()[0].class === 'a.B' && stack()[0].line === 7 && stack()[1].file === null && stack().length === 2", args);
		// What goes to Java comes back the same.
		for (String v : new String[]{"5", "2.5", "-0.25", "'caf\u00e9 \ud83d\ude00\\0x'", "null", "9007199254740993n", "true", "''"})
			met("db.query('x', " + v + ")[0].v === " + v, args);
		met("db.query('x', new Uint8Array([1, 255]))[0].v[1] === 255 && db.query('x', undefined)[0].v === null", args);
		met("db.query('x')[1].n === 2 && db.query('x')[1].v === 2.5", args);
		is(run("db.query('bad')", args, names, stored, 1000), "EError: no such table: caf\u00e9 \ud83d\ude00");
		met("(() => { try { db.query('bad'); } catch (e) { return e instanceof Error && /no such/.test(e.message); } })()", args);
		is(run("db.query('x', values.foo).length", args, names, stored, 1000), "0");
		is(run("db.query('x', { toString() { throw new TypeError('mine'); } })", args, names, stored, 1000), "ETypeError: mine");
		met("log('a', 5, 7n, [1, { b: null }], undefined)", args);
		check("a 5 7 [1,{\"b\":null}] undefined".equals(logged), "logged " + logged);
		met("http.post('u', { a: 1 }, { headers: { X: 'y' }, timeoutMs: 50 }).text === '[POST, u, {\"a\":1}, 50, Content-Type, application/json, X, y]'", args);
		met("http.post('u', 'a').text === '[POST, u, a, 0, Content-Type, text/plain; charset=utf-8]'", args);
		// The function behind all of them
		is(run("(() => { Error.prepareStackTrace = (e, s) => s; let f; try { db.query({ toString() { f = new Error().stack.map(c => c.getFunction())"
				+ ".find(f => f && f.name === 'host'); return 'x'; } }); } finally { Error.prepareStackTrace = undefined; } return f(); })()", args, names,
				stored, 1000), "ETypeError: no function");
		met("http.get('u').status === 200 && http.get('u').headers['content-type'] === 'text/plain' && http.get('u').text === '[GET, u, null, 0]'", args);
		met("file.exists('f') === false && file.list('.').length === 2 && file.write('f', 'x') === 'x' && file.write('f', args[4]) === 'bytes 2'", args);
		is(run("file.read('f')", args, names, stored, 1000), "EError: no function file.read");
		is(run("(async () => false)()", args, names, stored, 1000), "EError: it gives a Promise");
		check(run("db.query('big').length", args, names, stored, 5000).startsWith("E"), "a large result");
		// The limit passes during the call, and the script cannot go on.
		is(run("(() => { try { db.query('slow'); } catch (e) { } return true; })()", args, names, stored, 100), "T");
		is(run("(() => { try { db.query('slow'); } finally { log('went on'); } })()", args, names, stored, 100), "T");
		check(!"went on".equals(logged), "a stopped script went on");
		// Kept from one statement to the next, it is for the one that runs.
		met("globalThis.q = db.query", args);
		met("q('x').length === 2", args);

		// Threads with small stacks, one after the other and at once.
		Thread[] threads = new Thread[8];
		for (int i = 0; i < threads.length; i++) {
			threads[i] = new Thread(null, () -> {
				check(run("(function f() { return f() + 1 })()", args, names, stored, 1000).startsWith("ERangeError"), "deep recursion");
				for (int n = 0; n < 2000; n++) {
					long v = n;
					if (!run("args[0] % 2 == 0", new Object[]{v}, NONE, NONE, 5000).equals(n % 2 == 0 ? "1" : "0"))
						check(false, "threads");
				}
			}, "t" + i, 1 << 20);
			threads[i].start();
		}
		for (Thread t : threads)
			t.join();

		// Little stack left.
		for (int kb : new int[]{96, 160, 200, 256, 320}) {
			Thread small = new Thread(null, () -> {
				String got = run("(function f(n) { return n ? f(n - 1) + 1 : 0 })(1e6)", args, names, stored, 1000);
				check(got.startsWith("ERangeError") || got.equals("Ethis thread has too little stack left"), kb + " KB of stack: " + got);
			}, "small", kb << 10);
			small.start();
			small.join();
		}
		for (int kb : new int[]{160, 200, 256, 320, 512}) {
			Thread small = new Thread(null, () -> {
				String got = run("(function f(n) { return db.query('x').length + (n ? f(n - 1) : 0) })(1e6)", args, names, stored, 1000);
				check(got.startsWith("ERangeError") || got.equals("Ethis thread has too little stack left"), kb + " KB of stack for calls: " + got);
			}, "small", kb << 10);
			small.start();
			small.join();
		}
		met("args[0] == 5", args);

		long t = System.nanoTime();
		for (int i = 0; i < 20000; i++)
			run("values.price > 1000", args, names, stored, 1000);
		System.out.println("each takes " + (System.nanoTime() - t) / 20000 / 1000 + " us");
		System.out.println(checks + " checks, " + failures + " failures");
		System.exit(failures == 0 ? 0 : 1);
	}

	private static synchronized void check(boolean ok, String what) {
		checks++;
		if (ok)
			return;
		failures++;
		System.out.println("FAIL " + what);
	}

	private static String check(String source) {
		return new String(JavaScriptBridge.check(source.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
	}

	private static Object host(String name, Object[] a) throws Exception {
		switch (name) {
		case "statement":
			switch ((String) a[0]) {
			case "tables":
				return new Object[]{new Object[]{"UPDATE", "items", "price"}, new Object[]{"READ", "items", null}};
			case "transaction":
				return new Object[]{true, false};
			case "mainThread":
				return true;
			default:
				return "the " + a[0];
			}
		case "stack":
			return new Object[]{new Object[]{"a.B", "c", "B.java", 7L}, new Object[]{"a.D", "e", null, null}};
		case "query":
			if (a[0].equals("bad"))
				throw new Exception("no such table: caf\u00e9 \ud83d\ude00");
			if (a[0].equals("slow"))
				Thread.sleep(300);
			if (a[0].equals("big"))
				return new Object[]{new Object[]{"n"}, new Object[20][1000000]};
			return new Object[]{new Object[]{"n", "v"}, new Object[]{new Object[]{1L, a.length > 1 ? a[1] : null}, new Object[]{2L, 2.5}}};
		case "log":
			logged = (String) a[0];
			return null;
		case "http":
			return new Object[]{200L, new Object[]{"content-type", "text/plain"}, Arrays.deepToString(a)};
		case "file.exists":
			return false;
		case "file.list":
			return new Object[]{"a", "b"};
		case "file.write":
			return a[1] instanceof byte[] ? "bytes " + ((byte[]) a[1]).length : a[1];
		default:
			throw new Exception("no function " + name);
		}
	}

	/** An expected "E..." is only the beginning. */
	private static void is(String got, String want) {
		check(want.startsWith("E") ? got.startsWith(want) : got.equals(want), "got " + got + ", not " + want + Arrays.toString(new Throwable().getStackTrace()));
	}

	private static void met(String source, Object[] args) {
		is(run(source, args, NONE, NONE, 1000), "1");
	}

	private static String run(String source, Object[] args, Object[] names, Object[] stored, int ms) {
		return new String(JavaScriptBridge.evaluate(source.getBytes(StandardCharsets.UTF_8), args, names, stored, JavaScriptTest::host, ms, RUN.incrementAndGet()), StandardCharsets.UTF_8);
	}

	private static void unmet(String source, Object[] args) {
		is(run(source, args, NONE, NONE, 1000), "0");
	}
}
