package org.appdevforall.codeonthego.gradle.sqlite

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.appdevforall.codeonthego.utils.FileProvider
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.URLClassLoader
import java.util.zip.ZipFile

/**
 * Rewrites the adapters of the real Room and runs them, with the real `RoomArrays` and `RoomArrayPlan` of the debugger, which says after each
 * statement what it knows. The JVM verifies the rewritten classes as it loads them.
 */
class RoomArrayRewriterTest {
	private val aars = System.getProperty("cogo.test.room").split(File.pathSeparator).map(::File)

	private fun classes(aar: File): Map<String, ByteArray> {
		val jar = File.createTempFile("room", ".jar")
		try {
			ZipFile(aar).use { zip -> jar.writeBytes(zip.getInputStream(zip.getEntry("classes.jar")).readBytes()) }
			return ZipFile(jar).use { zip ->
				zip
					.entries()
					.asSequence()
					.filter { it.name.endsWith(".class") }
					.associate { it.name.removeSuffix(".class") to zip.getInputStream(it).readBytes() }
			}
		} finally {
			jar.delete()
		}
	}

	private fun rewrite(bytes: ByteArray): ByteArray {
		val writer = ClassWriter(0)
		ClassReader(bytes).accept(RoomArrayRewriter.createVisitor(writer), 0)
		return writer.toByteArray()
	}

	/** android.jar has only stubs, which throw another exception. */
	private val exceptions =
		listOf(
			"android.database.SQLException" to "RuntimeException",
			"android.database.sqlite.SQLiteException" to "android.database.SQLException",
			"android.database.sqlite.SQLiteConstraintException" to "SQLiteException",
		).map { (name, parent) ->
			val simple = name.substringAfterLast('.')
			val code = "public class $simple extends $parent { public $simple(String s) { super(s); } }"
			JavaSource(name, "package ${name.substringBeforeLast('.')}; $code")
		}

	private val harness =
		JavaSource(
			"org.appdevforall.sqlitedebugger.engine.Harness",
			"""
			package org.appdevforall.sqlitedebugger.engine;
			import androidx.sqlite.SQLiteConnection;
			import androidx.sqlite.SQLiteStatement;
			import androidx.sqlite.db.SupportSQLiteStatement;
			import java.lang.reflect.Proxy;
			import java.util.*;
			public class Harness {
				public static List<String> log = new ArrayList<>();
				public static String conflict = "";
				static Object[] items;
				static String at(String sql) {
					RoomArrays.State s = RoomArrays.state();
					Object[] a = s.items == null ? null : s.items instanceof Object[] ? (Object[]) s.items : ((Collection<?>) s.items).toArray();
					return sql + ":" + s.item + (a == null ? "" : " " + s.bound + " of " + Arrays.asList(a)) + (s.adapter == null ? " no adapter" : "");
				}
				static Object value(Class<?> t) {
					return t == boolean.class ? (Object) false : t == int.class ? (Object) 0 : t == long.class ? (Object) 7L : null;
				}
				static void step(String sql) {
					if (sql.startsWith("SELECT")) return;
					log.add(at(sql));
					if (sql.equals("insert") && String.valueOf(RoomArrays.state().item).equals(conflict))
						throw new android.database.sqlite.SQLiteConstraintException("UNIQUE constraint failed (code 2067)");
				}
				public static List<String> stored = new ArrayList<>();
				public static String editAt = "";
				/** Values, each with the number of its item. */
				public static Object[][] rows = {};
				public static Set<Integer> covered = new HashSet<>();
				public static int resets;
				static long lastId;
				public static void arm(boolean on) { RoomArrays.armed = on; }
				/** A row's ID is its first letter. Does what a breakpoint and the user's edit do. */
				static void store(String sql, Object[] bound) {
					if (sql.startsWith("SELECT")) return;
					RoomArrays.State s = RoomArrays.state();
					Object value = bound[0];
					if (s.running != null && s.plan == null && value.equals(editAt)) {
						s.plan = new RoomArrayPlan(s.adapter, s.running, s.bound, 0, covered);
						for (Object[] r : rows) s.plan.rows.add(new RoomArrayPlan.Row(Arrays.asList(r[0]), (Integer) r[1]));
						if (rows.length == 0) throw new RoomArrayPlan.Skipped();
						value = rows[0][0];
					}
					if (value.equals("fail")) throw new android.database.sqlite.SQLiteConstraintException("no");
					stored.add(value.toString());
					lastId = value.toString().charAt(0);
				}
				static final SQLiteConnection connection = new SQLiteConnection() {
					public SQLiteStatement prepare(String sql) {
						Object[] bound = new Object[1];
						return (SQLiteStatement) Proxy.newProxyInstance(Harness.class.getClassLoader(), new Class<?>[] {SQLiteStatement.class}, (p, m, a) -> {
							if (m.getName().equals("step")) { step(sql); store(sql, bound); return true; }
							if (m.getName().equals("reset")) resets++;
							if (m.getName().equals("bindText")) bound[0] = a[1];
							if (m.getName().equals("getLong")) return sql.contains("changes") ? 1L : lastId;
							return value(m.getReturnType());
						});
					}
					public void close() {}
					public boolean inTransaction() { return true; }
				};
				static class Insert extends androidx.room.EntityInsertAdapter<Object> {
					protected String createQuery() { return "insert"; }
					protected void bind(SQLiteStatement s, Object item) { s.bindText(1, item.toString()); }
				}
				static class Update extends androidx.room.EntityDeleteOrUpdateAdapter<Object> {
					protected String createQuery() { return "update"; }
					protected void bind(SQLiteStatement s, Object item) { s.bindText(1, item.toString()); }
				}
				static class Database extends androidx.room.RoomDatabase {
					protected androidx.room.InvalidationTracker createInvalidationTracker() { return null; }
					public void clearAllTables() {}
				}
				static SupportSQLiteStatement old(String sql) {
					Object[] bound = new Object[1];
					return (SupportSQLiteStatement) Proxy.newProxyInstance(Harness.class.getClassLoader(), new Class<?>[] {SupportSQLiteStatement.class}, (p, m, a) -> {
						if (m.getName().equals("bindString")) bound[0] = a[1];
						if (m.getName().startsWith("execute")) { step(sql); store(sql, bound); return m.getReturnType() == int.class ? (Object) 1 : (Object) lastId; }
						return value(m.getReturnType());
					});
				}
				static class OldInsert extends androidx.room.EntityInsertionAdapter<Object> {
					OldInsert() { super(new Database()); }
					protected String createQuery() { return "insert"; }
					public SupportSQLiteStatement acquire() { return old("insert"); }
					public void release(SupportSQLiteStatement s) {}
					protected void bind(SupportSQLiteStatement s, Object item) { s.bindString(1, item.toString()); }
				}
				static class OldUpdate extends androidx.room.EntityDeletionOrUpdateAdapter<Object> {
					OldUpdate() { super(new Database()); }
					protected String createQuery() { return "update"; }
					public SupportSQLiteStatement acquire() { return old("update"); }
					public void release(SupportSQLiteStatement s) {}
					protected void bind(SupportSQLiteStatement s, Object item) { s.bindString(1, item.toString()); }
				}
				public static Object connection() { return connection; }
				public static Object[] adapters() {
					Insert i = new Insert(); Update u = new Update(); OldInsert oi = new OldInsert(); OldUpdate ou = new OldUpdate();
					return new Object[] {i, u, new androidx.room.EntityUpsertAdapter<>(i, u), oi, ou, new androidx.room.EntityUpsertionAdapter<>(oi, ou)};
				}
				public static String now() {
					RoomArrays.State s = RoomArrays.state();
					return "" + s.adapter + s.items + s.item + s.bound + s.upsertItems + s.upsertItem + s.upserted + s.running + s.plan + s.result;
				}
			}
			""".trimIndent(),
		)

	private val loader: ClassLoader by lazy {
		val room = aars.map(::classes).reduce { a, b -> a + b }
		val rewritten = room.mapValues { (name, bytes) -> if (RoomArrayRewriter.handles(name)) rewrite(bytes) else bytes }
		assertThat(rewritten.count { (name, bytes) -> !bytes.contentEquals(room[name]!!) }).isEqualTo(6)
		val engine = "org.appdevforall.sqlitedebugger.engine"
		val sources = FileProvider.projectRoot().resolve("subprojects/sqlite-debugger/src/main/java/${engine.replace('.', '/')}").toFile()
		val roomArrays = listOf("RoomArrays", "RoomArrayPlan").map { JavaSource("$engine.$it", sources.resolve("$it.java").readText()) }
		val jars = aars.map { aar -> jarOf(classes(aar)) }
		val stdlib =
			File(
				Unit::class.java.protectionDomain.codeSource.location
					.toURI(),
			)
		val compiled =
			Compiler.compile(
				roomArrays + harness + exceptions,
				jars + TestJars.androidJar + stdlib,
			)
		val all = rewritten + compiled
		object : URLClassLoader(arrayOf(TestJars.androidJar.toURI().toURL()), javaClass.classLoader) {
			override fun findClass(name: String): Class<*> {
				val bytes = all[name.replace('.', '/')] ?: return super.findClass(name)
				return defineClass(name, bytes, 0, bytes.size)
			}
		}
	}

	private fun jarOf(classes: Map<String, ByteArray>): File {
		val jar = File.createTempFile("room-classes", ".jar").also { it.deleteOnExit() }
		java.util.zip.ZipOutputStream(jar.outputStream()).use { zip ->
			for ((name, bytes) in classes) {
				zip.putNextEntry(java.util.zip.ZipEntry("$name.class"))
				zip.write(bytes)
			}
		}
		return jar
	}

	private val harnessClass by lazy { loader.loadClass("org.appdevforall.sqlitedebugger.engine.Harness") }

	@Suppress("UNCHECKED_CAST")
	private val log get() = harnessClass.getField("log").get(null) as MutableList<String>

	private fun now() = harnessClass.getMethod("now").invoke(null)

	/** Calls every public method that stores, with the items as its last parameter's type, and gives what each statement saw. */
	private fun runs(
		adapter: Any,
		items: List<String?>,
	): Map<Method, List<String>> = calls(adapter, items).mapValues { it.value.first }

	/** As [runs], with what each method returned. */
	private fun calls(
		adapter: Any,
		items: List<String?>,
	): Map<Method, Pair<List<String>, Any?>> =
		adapter.javaClass.superclassOrSelf().declaredMethods.filter { it.isStore() }.associateWith { method ->
			log.clear()
			val item =
				when (method.parameterTypes.last()) {
					Array<Any>::class.java -> items.toTypedArray<Any?>()
					Any::class.java -> items.first()
					else -> items
				}
			val connection = harnessClass.getMethod("connection").invoke(null)
			val args = if (method.parameterTypes.size == 2) arrayOf(connection, item) else arrayOf(item)
			val returned = method.invoke(adapter, *args)
			assertWithMessage("$method leaves nothing behind").that(now()).isEqualTo("nullnullnull0nullnull0nullnullnull")
			log.toList() to returned
		}

	private fun set(
		field: String,
		value: Any,
	) = harnessClass.getField(field).set(null, value)

	private fun arm(on: Boolean = true) = harnessClass.getMethod("arm", Boolean::class.java).invoke(null, on)

	@Suppress("UNCHECKED_CAST")
	private val stored get() = harnessClass.getField("stored").get(null) as MutableList<String>

	/** Has the item [at] stored as [rows], in place of it and of the items with the numbers in [covered]. */
	private fun edit(
		at: String,
		covered: Set<Int>,
		vararg rows: Pair<String, Int>,
	) {
		arm()
		set("editAt", at)
		set("covered", covered)
		set("rows", rows.map { arrayOf<Any>(it.first, it.second) }.toTypedArray())
	}

	/** The methods for an array of the adapters that insert, update or delete, with the items as [calls] passes them. */
	private fun forEachArrayMethod(
		items: List<String>,
		check: (name: String, returned: Any?, stored: List<String>) -> Unit,
	) {
		var methods = 0
		for (adapter in adapters().filterNot { "Upsert" in it!!.javaClass.simpleName }) {
			// Only the adapters since 2.7 skip null
			val withNull = if (adapter!!.javaClass.simpleName in setOf("Insert", "Update")) items.take(1) + null + items.drop(1) else items
			for (method in adapter.javaClass.superclass.declaredMethods) {
				if (!method.isStore() || method.parameterTypes.last() == Any::class.java) continue
				stored.clear()
				val item = if (method.parameterTypes.last() == Array<Any>::class.java) withNull.toTypedArray<Any?>() else withNull
				val connection = harnessClass.getMethod("connection").invoke(null)
				val args = if (method.parameterTypes.size == 2) arrayOf(connection, item) else arrayOf(item)
				val returned = runCatching { method.invoke(adapter, *args) }.getOrElse { (it as InvocationTargetException).cause }
				if (returned !is Throwable) {
					assertWithMessage(
						"$method leaves nothing behind",
					).that(now()).isEqualTo("nullnullnull0nullnull0nullnullnull")
				}
				// The null one's place
				check("$method", if (withNull.size > items.size) returned.without(1) else returned, stored.toList())
				methods++
			}
		}
		assertThat(methods).isEqualTo(20)
	}

	/** The IDs as a list, or the number of changed rows. */
	private fun Any?.without(place: Int?): Any? {
		val ids =
			when (this) {
				is LongArray -> toList()
				is Array<*> -> toList()
				is List<*> -> this
				else -> return this
			}
		if (place != null && ids.size == 5) assertThat(ids[place]).isEqualTo(-1L)
		return if (place == null) ids else ids.filterIndexed { i, _ -> i != place }
	}

	private fun assertReturned(
		name: String,
		returned: Any?,
		changed: Int,
		vararg ids: Long,
	) = when (returned) {
		null -> assertThat(name).contains("void")
		is Int -> assertWithMessage(name).that(returned).isEqualTo(changed)
		else -> assertWithMessage(name).that(returned.without(null)).isEqualTo(ids.toList())
	}

	@Test
	fun `the rows of an edited array are stored in place of its items, whose results Room returns`() {
		// One moved, one added, one changed and c deleted
		edit("b", setOf(2, 3, 4), "d" to 4, "x" to 0, "B" to 2)
		forEachArrayMethod(listOf("a", "b", "c", "d")) { name, returned, stored ->
			assertWithMessage(name).that(stored).containsExactly("a", "d", "x", "B").inOrder()
			assertReturned(name, returned, changed = 3, 'a'.code.toLong(), 'B'.code.toLong(), -1, 'd'.code.toLong())
		}
	}

	@Test
	fun `an array can lose all items that are left, or grow`() {
		edit("a", setOf(1, 2))
		forEachArrayMethod(listOf("a", "b")) { name, returned, stored ->
			assertWithMessage(name).that(stored).isEmpty()
			assertReturned(name, returned, changed = 0, -1, -1)
		}
		edit("b", setOf(2), "b" to 2, "y" to 0, "z" to 0)
		forEachArrayMethod(listOf("a", "b")) { name, returned, stored ->
			assertWithMessage(name).that(stored).containsExactly("a", "b", "y", "z").inOrder()
			assertReturned(name, returned, changed = 2, 'a'.code.toLong(), 'b'.code.toLong())
		}
	}

	@Test
	fun `an item that could not be read is stored as the app has it`() {
		edit("a", setOf(1, 3), "c" to 3, "A" to 1)
		forEachArrayMethod(listOf("a", "b", "c")) { name, returned, stored ->
			assertWithMessage(name).that(stored).containsExactly("c", "A", "b").inOrder()
			assertReturned(name, returned, changed = 3, 'A'.code.toLong(), 'b'.code.toLong(), 'c'.code.toLong())
		}
	}

	@Test
	fun `a row that fails ends the call with its own exception, and the next call is as without edits`() {
		edit("a", setOf(1, 2), "a" to 1, "fail" to 0, "b" to 2)
		forEachArrayMethod(listOf("a", "b")) { name, returned, stored ->
			assertWithMessage(name).that(returned!!.javaClass.simpleName).isEqualTo("SQLiteConstraintException")
			assertWithMessage(name).that(stored).containsExactly("a")
			assertWithMessage(name).that(now().toString()).endsWith("nullnullnull")
		}
		arm(false)
		set("editAt", "")
		forEachArrayMethod(listOf("a", "b")) { name, returned, stored ->
			assertWithMessage(name).that(stored).containsExactly("a", "b").inOrder()
			assertReturned(name, returned, changed = 2, 'a'.code.toLong(), 'b'.code.toLong())
		}
	}

	@Test
	fun `with breakpoints but no edit Room's results stay`() {
		arm()
		forEachArrayMethod(listOf("a", "b")) { name, returned, stored ->
			assertWithMessage(name).that(stored).containsExactly("a", "b").inOrder()
			assertReturned(name, returned, changed = 2, 'a'.code.toLong(), 'b'.code.toLong())
		}
		`each statement for an item of an array knows the array and its place`()
	}

	private fun Class<*>.superclassOrSelf() = if (name.startsWith("androidx.room.")) this else superclass

	private fun Method.isStore() = name.startsWith("insert") || name.startsWith("handle") || name.startsWith("upsert")

	private fun adapters() = harnessClass.getMethod("adapters").invoke(null) as Array<*>

	@Test
	fun `each statement for an item of an array knows the array and its place`() {
		for ((adapter, sql, count) in adapters()
			.zip(listOf("insert" to 10, "update" to 3, "insert" to 10).let { it + it })
			.map { Triple(it.first!!, it.second.first, it.second.second) }) {
			// Only the adapters since 2.7 skip null
			val skipsNull = adapter.javaClass.simpleName in setOf("Insert", "Update")
			val items = if (skipsNull) listOf("a", null, "b", "b") else listOf("a", "b", "b")
			val runs = runs(adapter, items)
			assertThat(runs).hasSize(count)
			for ((method, statements) in runs) {
				if (method.parameterTypes.last() == Any::class.java) {
					assertWithMessage("$method").that(statements).containsExactly("$sql:a")
				} else {
					assertWithMessage("$method")
						.that(statements)
						.containsExactly("$sql:a 1 of $items", "$sql:b 2 of $items", "$sql:b 3 of $items")
						.inOrder()
				}
			}
		}
	}

	@Test
	fun `the update of an upsert has the place of the insert that failed`() {
		harnessClass.getField("conflict").set(null, "b")
		for (adapter in adapters().filter { "Upsert" in it!!.javaClass.simpleName }) {
			for ((method, statements) in runs(adapter!!, listOf("a", "b", "c"))) {
				if (method.parameterTypes.last() == Any::class.java) continue
				val of = "of [a, b, c]"
				assertWithMessage("$method")
					.that(statements)
					.containsExactly("insert:a 1 $of", "insert:b 2 $of", "update:b 2 $of", "insert:c 3 $of")
					.inOrder()
			}
		}
	}

	@Test
	fun `a call that threw does not disturb the next one`() {
		harnessClass.getField("conflict").set(null, "b")
		val items = listOf("a", "b")
		for (insert in listOf(adapters()[0]!!, adapters()[3]!!)) {
			val methods = insert.javaClass.superclass.declaredMethods
			val many = methods.first { it.name == "insert" && it.parameterTypes.last() == Iterable::class.java }
			val one = methods.first { it.name == "insert" && it.parameterTypes.last() == Any::class.java }

			fun call(
				method: Method,
				item: Any,
			) {
				val connection = harnessClass.getMethod("connection").invoke(null)
				if (method.parameterTypes.size == 2) method.invoke(insert, connection, item) else method.invoke(insert, item)
			}
			repeat(2) {
				log.clear()
				val thrown = runCatching { call(many, items) }.exceptionOrNull()
				assertThat((thrown as InvocationTargetException).cause!!.javaClass.simpleName).isEqualTo("SQLiteConstraintException")
				assertThat(log).containsExactly("insert:a 1 of [a, b]", "insert:b 2 of [a, b]").inOrder()
			}
			log.clear()
			call(one, "a")
			assertThat(log).containsExactly("insert:a")
		}
	}

	@Test
	fun `other classes are left alone`() {
		assertThat(RoomArrayRewriter.handles("androidx/room/RoomDatabase")).isFalse()
		assertThat(RoomArrayRewriter.handles("com/example/EntityInsertAdapter")).isFalse()
	}
}
