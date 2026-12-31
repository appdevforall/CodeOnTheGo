package org.appdevforall.codeonthego.gradle.sqlite

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.utils.FileProvider
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import java.net.URLClassLoader

/**
 * Rewrites content providers and runs them with the real `ContentArrays` of the debugger. The JVM verifies the rewritten
 * classes as it loads them. android.jar has only stubs, so the test has the few classes of Android that take part.
 */
class ContentArrayRewriterTest {
	private fun android(
		name: String,
		code: String,
	) = JavaSource("android.content.$name", "package android.content; import java.util.*; import android.net.Uri; $code")

	private val android =
		listOf(
			android(
				"ContentValues",
				"""
				public final class ContentValues {
					public Object id;
					public ContentValues() {}
					public ContentValues(ContentValues v) { id = v.id; }
					public void putNull(String k) {}
					public void put(String k, Long v) {}
					public void put(String k, Double v) {}
					public void put(String k, byte[] v) {}
					public void put(String k, String v) {}
				}
				""",
			),
			android("ContentProviderResult", "public class ContentProviderResult {}"),
			android("OperationApplicationException", "public class OperationApplicationException extends Exception {}"),
			android(
				"ContentProviderOperation",
				"""
				public class ContentProviderOperation {
					final Object id;
					public ContentProviderOperation(Object id) { this.id = id; }
					public ContentProviderResult apply(ContentProvider p, ContentProviderResult[] r, int n) throws OperationApplicationException {
						ContentValues v = new ContentValues();
						v.id = id;
						p.insert(null, v);
						return new ContentProviderResult();
					}
				}
				""",
			),
			android(
				"ContentProvider",
				"""
				public abstract class ContentProvider {
					public abstract boolean onCreate();
					public abstract String getType(Uri u);
					public abstract Uri insert(Uri u, ContentValues v);
					public Uri insert(Uri u, ContentValues v, android.os.Bundle b) { return insert(u, v); }
					public abstract int delete(Uri u, String s, String[] a);
					public abstract int update(Uri u, ContentValues v, String s, String[] a);
					public int update(Uri u, ContentValues v, android.os.Bundle b) { return 0; }
					public abstract android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o);
					public int bulkInsert(Uri u, ContentValues[] vs) {
						for (ContentValues v : vs) insert(u, v);
						return vs.length;
					}
					public ContentProviderResult[] applyBatch(String a, ArrayList<ContentProviderOperation> l)
						throws OperationApplicationException { return applyBatch(l); }
					public ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> l) throws OperationApplicationException {
						ContentProviderResult[] r = new ContentProviderResult[l.size()];
						for (int i = 0; i < r.length; i++) r[i] = l.get(i).apply(this, r, i);
						return r;
					}
				}
				""",
			),
		)

	private val harness =
		JavaSource(
			"org.appdevforall.sqlitedebugger.engine.Harness",
			"""
			package org.appdevforall.sqlitedebugger.engine;
			import android.content.*;
			import android.net.Uri;
			import java.util.*;
			public class Harness {
				public static List<String> log = new ArrayList<>();
				public static void arm(boolean on) { RoomArrays.armed = on; }
				public static boolean isLeft() { return ContentArrays.current() == null; }
				public static void stored(ContentValues v) {
					ContentArrays.Call c = ContentArrays.current();
					Object[] a = c == null ? null : c.items != null ? c.items.toArray() : c.operations;
					log.add(v.id + (a == null ? "" : " " + c.index + " of " + a.length + (c.ownLoop ? " own" : "")));
					if ("fail".equals(v.id)) throw new IllegalStateException("fail");
				}
				static ContentValues[] values(String... ids) {
					ContentValues[] all = new ContentValues[ids.length];
					for (int i = 0; i < ids.length; i++) { all[i] = new ContentValues(); all[i].id = ids[i]; }
					return all;
				}
				static ArrayList<ContentProviderOperation> operations(String... ids) {
					ArrayList<ContentProviderOperation> all = new ArrayList<>();
					for (String id : ids) all.add(new ContentProviderOperation(id));
					return all;
				}
				public static int insert(Object p, String... ids) { return ((ContentProvider) p).bulkInsert(null, values(ids)); }
				public static int apply(Object p, String... ids) throws Exception { return ((ContentProvider) p).applyBatch(operations(ids)).length; }
				public static int applyTo(Object p, String... ids) throws Exception { return ((ContentProvider) p).applyBatch("a", operations(ids)).length; }
			}
			""".trimIndent(),
		)

	private fun provider(
		name: String,
		body: String,
		parent: String = "ContentProvider",
	): JavaSource {
		val base =
			"""
			public boolean onCreate() { return true; }
			public String getType(Uri u) { return null; }
			public Uri insert(Uri u, ContentValues v) { org.appdevforall.sqlitedebugger.engine.Harness.stored(v); return null; }
			public int delete(Uri u, String s, String[] a) { return 0; }
			public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
			public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
			"""
		val code = "import android.content.*; import android.net.Uri; import java.util.*; public class $name extends $parent {"
		return JavaSource("x.$name", "package x; $code ${if (parent == "ContentProvider") base else ""} $body }")
	}

	private val providers =
		listOf(
			provider("Plain", ""),
			provider("Child", "", parent = "Plain"),
			provider(
				"Own",
				"""
				public int bulkInsert(Uri u, ContentValues[] vs) {
					String[] others = {"x"};
					int n = 0;
					try {
						for (ContentValues v : vs) {
							if (others[0] == null) return -1;
							insert(u, v);
							n++;
						}
					} catch (IllegalStateException e) {
						if (n == 0) throw e;
						return n;
					} finally {
						others[0] = null;
					}
					return n;
				}
				public ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> l) throws OperationApplicationException {
					ContentProviderResult[] r = new ContentProviderResult[l.size()];
					int i = 0;
					for (ContentProviderOperation o : l) { r[i] = o.apply(this, r, i); i++; }
					return r;
				}
				""",
			),
			provider(
				"Super",
				"""
				static int run(java.util.function.IntSupplier s) { return s.getAsInt(); }
				public int bulkInsert(Uri u, ContentValues[] vs) { return vs.length == 0 ? 0 : run(() -> super.bulkInsert(u, vs)); }
				public ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> l) throws OperationApplicationException {
					return super.applyBatch(l);
				}
				""",
			),
			provider(
				"Named",
				"""
				public ContentProviderResult[] applyBatch(String a, ArrayList<ContentProviderOperation> l) throws OperationApplicationException {
					ContentProviderResult[] r = new ContentProviderResult[l.size()];
					for (int i = 0; i < r.length; i++) r[i] = l.get(i).apply(this, r, i);
					return r;
				}
				""",
			),
			provider(
				"Helper",
				"""
				private int all(ContentValues[] vs) { for (ContentValues v : vs) insert(null, v); return vs.length; }
				public int bulkInsert(Uri u, ContentValues[] vs) { return all(vs); }
				""",
			),
		)

	private fun rewrite(
		bytes: ByteArray,
		readerFlags: Int,
	): ByteArray {
		val writer = ClassWriter(0)
		ClassReader(bytes).accept(ContentArrayRewriter.createVisitor(writer), readerFlags)
		return writer.toByteArray()
	}

	private fun real(vararg names: String): List<JavaSource> {
		val engine = "org.appdevforall.sqlitedebugger.engine"
		val sources = FileProvider.projectRoot().resolve("subprojects/sqlite-debugger/src/main/java/${engine.replace('.', '/')}").toFile()
		return names.map { JavaSource("$engine.$it", sources.resolve("$it.java").readText()) }
	}

	private val engine by lazy { android + real("RoomArrays", "RoomArrayPlan", "ContentArrays") + harness }

	private val compiled by lazy {
		Compiler.compile(engine + providers)
	}

	private fun loader(
		readerFlags: Int,
		more: Map<String, ByteArray>,
	): ClassLoader {
		val all = (compiled + more).mapValues { (name, bytes) -> if (name.startsWith("x/")) rewrite(bytes, readerFlags) else bytes }
		return object : URLClassLoader(arrayOf(TestJars.androidJar.toURI().toURL()), javaClass.classLoader) {
			override fun findClass(name: String): Class<*> {
				val bytes = all[name.replace('.', '/')] ?: return super.findClass(name)
				return defineClass(name, bytes, 0, bytes.size)
			}
		}
	}

	private inner class Run(
		readerFlags: Int,
		more: Map<String, ByteArray> = emptyMap(),
	) {
		private val loader = loader(readerFlags, more)
		private val harness = loader.loadClass("org.appdevforall.sqlitedebugger.engine.Harness")

		fun arm(on: Boolean) = harness.getMethod("arm", Boolean::class.java).invoke(null, on)

		/** What each item saw, and what the call returned or threw. */
		@Suppress("UNCHECKED_CAST")
		fun call(
			provider: String,
			function: String,
			vararg ids: String,
		): Pair<List<String>, Any?> {
			val log = harness.getField("log").get(null) as MutableList<String>
			log.clear()
			val instance = loader.loadClass("x.$provider").getConstructor().newInstance()
			val returned =
				runCatching { harness.getMethod(function, Any::class.java, Array<String>::class.java).invoke(null, instance, ids) }
					.getOrElse { it.cause!!.message }
			assertWithMessage("$provider.$function leaves nothing behind").that(harness.getMethod("isLeft").invoke(null)).isEqualTo(true)
			return log.toList() to returned
		}
	}

	/** AGP reads the classes with expanded frames or without, by its frames mode. */
	private fun forEachRun(check: Run.() -> Unit) = listOf(0, ClassReader.EXPAND_FRAMES).forEach { Run(it).check() }

	@Test
	fun `each item that a provider stores knows its array and place`() =
		forEachRun {
			arm(true)
			for (name in listOf("Plain", "Child", "Super", "Named")) {
				assertWithMessage(name).that(call(name, "insert", "a", "b")).isEqualTo(listOf("a 0 of 2 own", "b 1 of 2 own") to 2)
			}
			for (name in listOf("Own", "Helper")) {
				assertWithMessage(name).that(call(name, "insert", "a", "b")).isEqualTo(listOf("a 0 of 2", "b 1 of 2") to 2)
			}
			for (name in providers.map { it.className.removePrefix("x.") }) {
				for (function in listOf("apply", "applyTo")) {
					assertWithMessage("$name $function").that(call(name, function, "a", "b")).isEqualTo(listOf("a 0 of 2", "b 1 of 2") to 2)
				}
			}
		}

	@Test
	fun `a call that throws leaves nothing behind, and a provider's own handler still runs`() =
		forEachRun {
			arm(true)
			for (name in listOf("Plain", "Helper", "Own")) {
				assertWithMessage(name).that(call(name, "insert", "fail", "b").second).isEqualTo("fail")
				assertWithMessage(name).that(call(name, "apply", "fail", "b").second).isEqualTo("fail")
			}
			assertThat(call("Own", "insert", "a", "fail").second).isEqualTo(1)
		}

	@Test
	fun `a class without frames can be of any version`() {
		val source = provider("Old", "public int bulkInsert(Uri u, ContentValues[] vs) { insert(u, vs[0]); return 1; }")
		for (version in listOf(49, 50, 52)) {
			val bytes = Compiler.compile(engine + source).getValue("x/Old")
			bytes[7] = version.toByte()
			for (flags in listOf(0, ClassReader.EXPAND_FRAMES)) {
				Run(flags, mapOf("x/Old" to bytes)).apply {
					arm(true)
					assertThat(call("Old", "insert", "a", "b")).isEqualTo(listOf("a 0 of 2") to 1)
					assertThat(call("Old", "insert", "fail").second).isEqualTo("fail")
				}
			}
		}
	}

	@Test
	fun `without breakpoints there is no array, and the results are the same`() =
		forEachRun {
			for (name in providers.map { it.className.removePrefix("x.") }) {
				for (function in listOf("insert", "apply", "applyTo")) {
					assertWithMessage("$name $function").that(call(name, function, "a", "b")).isEqualTo(listOf("a", "b") to 2)
				}
			}
		}

	@Test
	fun `only the app's and its libraries' providers are rewritten`() {
		val provider = listOf("android.content.ContentProvider", "java.lang.Object")
		assertThat(ContentArrayRewriter.handles("x.Plain", provider)).isTrue()
		assertThat(ContentArrayRewriter.handles("x.Child", listOf("x.Plain") + provider)).isTrue()
		assertThat(ContentArrayRewriter.handles("x.Other", listOf("java.lang.Object"))).isFalse()
		assertThat(ContentArrayRewriter.handles("androidx.core.content.FileProvider", provider)).isFalse()
		assertThat(ContentArrayRewriter.handles("org.appdevforall.sqlitedebugger.DebuggerStartup", provider)).isFalse()
	}
}
