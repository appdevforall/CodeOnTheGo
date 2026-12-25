@file:Suppress("ktlint:standard:max-line-length")

package org.appdevforall.codeonthego.gradle.sqlite

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode

private const val R = "io/requery/android/database/sqlite/"
private const val A = "android/database/sqlite/"
private const val HELPER = "org/appdevforall/sqliterewrite/SqliteRewriteRuntime"

internal fun node(bytes: ByteArray) = ClassNode().also { ClassReader(bytes).accept(it, 0) }

internal fun ClassNode.method(name: String): MethodNode = methods.first { it.name == name }

internal fun MethodNode.calls(): List<MethodInsnNode> = instructions.filterIsInstance<MethodInsnNode>()

internal fun MethodNode.call(name: String): MethodInsnNode = calls().first { it.name == name }

internal fun src(
	name: String,
	body: String,
) = JavaSource(name, body)

class SqliteRewriterTest {
	private val hierarchy =
		ClassHierarchy { name ->
			when (name) {
				"p/MyActivity" -> {
					listOf(
						"android/app/Activity",
						"android/content/ContextWrapper",
						"android/content/Context",
						"java/lang/Object",
					)
				}

				"p/MyBuilder" -> {
					listOf(A + "SQLiteQueryBuilder", "java/lang/Object")
				}

				else -> {
					null
				}
			}
		}

	private fun transform(
		vararg sources: JavaSource,
		extraClasspath: List<java.io.File> = emptyList(),
	): Map<String, ByteArray> =
		BytecodeVerifier.rewriteAndVerify(Compiler.compile(sources.toList(), listOf(TestJars.androidJar) + extraClasspath))

	@Test
	fun `renames the shared classes, the error handlers and overrides, and leaves the kept ones`() {
		val out =
			transform(
				src(
					"p.Rename",
					"""
					package p;
					import android.content.Context;
					import android.database.*;
					import android.database.sqlite.*;
					public class Rename extends SQLiteOpenHelper {
						public Rename(Context c) { super(c, "n", null, 1, new DefaultDatabaseErrorHandler()); }
						@Override public void onCreate(SQLiteDatabase db) { db.execSQL("x"); }
						@Override public void onUpgrade(SQLiteDatabase db, int a, int b) {}
						public void use(SQLiteDatabase db, CursorWindow w, Cursor c, SQLiteDatabase.CursorFactory f,
								SQLiteTransactionListener l) throws SQLiteException {
							db.beginTransactionWithListener(l);
							SQLiteStatement s = db.compileStatement("y");
							SQLiteQueryBuilder qb = new SQLiteQueryBuilder();
						}
					}
					""",
				),
			)["p/Rename"]!!
		val n = node(out)
		assertThat(n.superName).isEqualTo(R + "SQLiteOpenHelper")
		assertThat(n.methods.first { it.name == "onCreate" }.desc).isEqualTo("(L${R}SQLiteDatabase;)V")
		val init = n.method("<init>")
		assertThat(init.calls().first { it.name == "<init>" && it.owner == R + "SQLiteOpenHelper" }.desc)
			.isEqualTo(
				"(Landroid/content/Context;Ljava/lang/String;L${R}SQLiteDatabase\$CursorFactory;IL${"io/requery/android/database/DatabaseErrorHandler"};)V",
			)
		assertThat(init.instructions.filterIsInstance<TypeInsnNode>().map { it.desc })
			.contains("io/requery/android/database/DefaultDatabaseErrorHandler")
		val use = n.method("use")
		assertThat(use.desc).isEqualTo(
			"(L${R}SQLiteDatabase;Landroid/database/CursorWindow;Landroid/database/Cursor;L${R}SQLiteDatabase\$CursorFactory;L${A}SQLiteTransactionListener;)V",
		)
		assertThat(use.exceptions).containsExactly(A + "SQLiteException")
		assertThat(use.call("beginTransactionWithListener").desc).isEqualTo("(L${A}SQLiteTransactionListener;)V")
		assertThat(use.call("compileStatement").desc).isEqualTo("(Ljava/lang/String;)L${R}SQLiteStatement;")
		assertThat(use.instructions.filterIsInstance<TypeInsnNode>().map { it.desc }).contains(R + "SQLiteQueryBuilder")
	}

	@Test
	fun `onCorruption on either error handler is renamed with its owner, not rejected as a platform method`() {
		val out =
			transform(
				src(
					"p.Corrupt",
					"""
					package p;
					import android.database.*;
					import android.database.sqlite.*;
					public class Corrupt {
						void go(DatabaseErrorHandler h, SQLiteDatabase db) {
							h.onCorruption(db);
							new DefaultDatabaseErrorHandler().onCorruption(db);
						}
					}
					""",
				),
			)["p/Corrupt"]!!
		val calls = node(out).method("go").calls().filter { it.name == "onCorruption" }
		assertThat(calls.map { it.owner })
			.containsExactly(
				"io/requery/android/database/DatabaseErrorHandler",
				"io/requery/android/database/DefaultDatabaseErrorHandler",
			).inOrder()
		for (call in calls) assertThat(call.desc).isEqualTo("(L${R}SQLiteDatabase;)V")
	}

	@Test
	fun `rewrites String array to Object array in calls and in the cursor driver override`() {
		val out =
			transform(
				src(
					"p.Args",
					"""
					package p;
					import android.database.Cursor;
					import android.database.sqlite.*;
					public class Args implements SQLiteCursorDriver {
						public Cursor query(SQLiteDatabase.CursorFactory f, String[] args) { return null; }
						public void cursorDeactivated() {}
						public void cursorRequeried(Cursor c) {}
						public void cursorClosed() {}
						public void setBindArguments(String[] a) {}
						void calls(SQLiteDatabase db, SQLiteDatabase.CursorFactory f, SQLiteCursorDriver d, Args me, String[] a) {
							db.rawQuery("s", a);
							db.query("t", a, "w", a, null, null, null);
							db.query("t", a, "w", a, null, null, null, "1");
							db.query(true, "t", a, "w", a, null, null, null, "1");
							db.rawQueryWithFactory(f, "s", a, "t");
							db.queryWithFactory(f, true, "t", a, "w", a, null, null, null, "1");
							d.query(f, a);
							me.query(f, a);
						}
					}
					""",
				),
			)["p/Args"]!!
		val n = node(out)
		val decl = n.methods.first { it.name == "query" }
		assertThat(decl.desc).isEqualTo("(L${R}SQLiteDatabase\$CursorFactory;[Ljava/lang/Object;)Landroid/database/Cursor;")
		val calls = n.method("calls").calls()
		assertThat(calls.first { it.name == "rawQuery" }.desc)
			.isEqualTo("(Ljava/lang/String;[Ljava/lang/Object;)Landroid/database/Cursor;")
		assertThat(calls.filter { it.name == "query" && it.owner == R + "SQLiteDatabase" }.map { it.desc }).containsExactly(
			"(Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;",
			"(Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;",
			"(ZLjava/lang/String;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;",
		)
		assertThat(calls.first { it.name == "rawQueryWithFactory" }.desc).isEqualTo(
			"(L${R}SQLiteDatabase\$CursorFactory;Ljava/lang/String;[Ljava/lang/Object;Ljava/lang/String;)Landroid/database/Cursor;",
		)
		assertThat(
			calls
				.first {
					it.name == "queryWithFactory"
				}.desc,
		).contains("Ljava/lang/String;[Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)")
		// the interface call, and the call on the implementing class itself
		assertThat(calls.filter { it.name == "query" && it.owner != R + "SQLiteDatabase" }.map { it.desc }.toSet())
			.containsExactly("(L${R}SQLiteDatabase\$CursorFactory;[Ljava/lang/Object;)Landroid/database/Cursor;")
	}

	@Test
	fun `converts the cancellation signal right before the call`() {
		val out =
			transform(
				src(
					"p.Signal",
					"""
					package p;
					import android.database.sqlite.*;
					import android.os.CancellationSignal;
					public class Signal {
						void go(SQLiteDatabase db, SQLiteQueryBuilder qb, SQLiteDatabase.CursorFactory f, CancellationSignal s, String[] a) {
							db.rawQuery("x", a, s);
							db.validateSql("x", s);
							qb.query(db, a, "w", a, null, null, null, "1", s);
							db.rawQueryWithFactory(f, "x", a, "t", s);
						}
					}
					""",
				),
			)["p/Signal"]!!
		val go = node(out).method("go")
		val insns = go.instructions.toArray().toList()
		for (name in listOf("rawQuery", "validateSql", "query", "rawQueryWithFactory")) {
			val call = go.call(name)
			assertThat(call.desc).contains("Landroidx/core/os/CancellationSignal;)")
			val before = insns[insns.indexOf(call) - 1] as MethodInsnNode
			assertThat(before.owner).isEqualTo(HELPER)
			assertThat(before.name).isEqualTo("toCancellationSignal")
			assertThat(before.desc).isEqualTo("(Landroid/os/CancellationSignal;)Landroidx/core/os/CancellationSignal;")
		}
		assertThat(go.call("rawQuery").desc).isEqualTo(
			"(Ljava/lang/String;[Ljava/lang/Object;Landroidx/core/os/CancellationSignal;)Landroid/database/Cursor;",
		)
	}

	@Test
	fun `redirects open flags and the context calls (also on subclasses), and leaves androidx's factory alone`() {
		val out =
			transform(
				src(
					"androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory",
					"package androidx.sqlite.db.framework; public class FrameworkSQLiteOpenHelperFactory { public FrameworkSQLiteOpenHelperFactory() {} }",
				),
				src(
					"p.MyActivity",
					"package p; public class MyActivity extends android.app.Activity {" +
						" void own(android.database.sqlite.SQLiteDatabase.CursorFactory f) {" +
						" this.openOrCreateDatabase(\"n\", 0, f); deleteDatabase(\"n\"); } }",
				),
				src(
					"p.Redirect",
					"""
					package p;
					import android.content.Context;
					import android.database.DatabaseErrorHandler;
					import android.database.sqlite.*;
					public class Redirect {
						Object go(Context c, SQLiteDatabase.CursorFactory f, DatabaseErrorHandler h, MyActivity a, Other o) {
							SQLiteDatabase.openDatabase("p", f, SQLiteDatabase.OPEN_READONLY);
							SQLiteDatabase.openDatabase("p", f, SQLiteDatabase.CREATE_IF_NECESSARY, h);
							SQLiteDatabase.openOrCreateDatabase("p", f);
							c.openOrCreateDatabase("n", 0, f);
							c.openOrCreateDatabase("n", 0, f, h);
							c.deleteDatabase("n");
							a.deleteDatabase("n");
							o.deleteDatabase("n");
							return new androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory();
						}
					}
					""",
				),
				src("p.Other", "package p; public class Other { public boolean deleteDatabase(String n) { return true; } }"),
			)
		val go = node(out["p/Redirect"]!!).method("go")

		fun redirected(name: String) = go.calls().filter { it.owner == HELPER && it.name == name }

		assertThat(redirected("openDatabase").map { it.desc }).containsExactly(
			"(Ljava/lang/String;L${R}SQLiteDatabase\$CursorFactory;I)L${R}SQLiteDatabase;",
			"(Ljava/lang/String;L${R}SQLiteDatabase\$CursorFactory;IL${"io/requery/android/database/DatabaseErrorHandler"};)L${R}SQLiteDatabase;",
		)
		assertThat(redirected("openOrCreateDatabase").map { it.desc }).containsExactly(
			"(Landroid/content/Context;Ljava/lang/String;IL${R}SQLiteDatabase\$CursorFactory;)L${R}SQLiteDatabase;",
			"(Landroid/content/Context;Ljava/lang/String;IL${R}SQLiteDatabase\$CursorFactory;Lio/requery/android/database/DatabaseErrorHandler;)L${R}SQLiteDatabase;",
		)
		// Context, the Activity subclass; not the unrelated class with the same method
		assertThat(redirected("deleteDatabase")).hasSize(2)
		assertThat(go.calls().any { it.owner == "p/Other" && it.name == "deleteDatabase" }).isTrue()
		// without flags: stays a plain, renamed call
		assertThat(go.calls().any { it.owner == R + "SQLiteDatabase" && it.name == "openOrCreateDatabase" }).isTrue()
		// requery's factory ignores noBackupDirectory, allowDataLossOnRecovery and the framework's cross-process
		// lock, so Room and WorkManager keep androidx's, which runs on requery through the renamed classes
		assertThat(go.instructions.filterIsInstance<TypeInsnNode>().map { it.desc })
			.containsExactly("androidx/sqlite/db/framework/FrameworkSQLiteOpenHelperFactory")
		assertThat(
			go.calls().first { it.name == "<init>" }.owner,
		).isEqualTo("androidx/sqlite/db/framework/FrameworkSQLiteOpenHelperFactory")

		val own = node(out["p/MyActivity"]!!).method("own")
		assertThat(own.calls().map { it.owner + "." + it.name }).containsExactly("$HELPER.openOrCreateDatabase", "$HELPER.deleteDatabase")
	}

	@Test
	fun `branchy and looping samples of every rule kind verify, frames included`() {
		val out =
			transform(
				src(
					"p.Branchy",
					"""
					package p;
					import android.content.Context;
					import android.database.Cursor;
					import android.database.DatabaseErrorHandler;
					import android.database.sqlite.*;
					import android.os.CancellationSignal;
					public class Branchy implements SQLiteCursorDriver {
						public Cursor query(SQLiteDatabase.CursorFactory f, String[] args) {
							// four locals at once make javac write a full frame, which names the parameter's type
							int n = 0, a = 1, b = 2, c = 3;
							for (int i = 0; i < 3; i++) {
								if (f == null) {
									n++;
								} else if (args == null) {
									n--;
								}
							}
							if (n + a + b + c > 1) {
								return null;
							}
							return null;
						}
						public void cursorDeactivated() {}
						public void cursorRequeried(Cursor c) {}
						public void cursorClosed() {}
						public void setBindArguments(String[] a) {}

						Cursor descriptors(SQLiteDatabase db, SQLiteDatabase.CursorFactory f, String[] a, boolean b, CancellationSignal s) {
							Cursor c = null;
							for (int i = 0; i < 3; i++) {
								if (b) {
									c = db.rawQuery("x", a);
								} else if (s != null) {
									c = db.rawQuery("y", a, s);
								} else {
									c = db.query("t", a, "w", a, null, null, null, "1");
								}
								if (c != null && i == 1) {
									c = db.rawQueryWithFactory(f, "z", a, "t");
								}
							}
							return c;
						}

						Object redirects(Context ctx, SQLiteDatabase.CursorFactory f, DatabaseErrorHandler h, boolean b, String name) {
							SQLiteDatabase db;
							if (b) {
								db = SQLiteDatabase.openDatabase(name, f, SQLiteDatabase.OPEN_READONLY);
							} else {
								db = ctx.openOrCreateDatabase(name, 0, f, h);
							}
							for (int i = 0; i < 2; i++) {
								if (ctx.deleteDatabase(name + i)) {
									db = SQLiteDatabase.openDatabase(name, f, SQLiteDatabase.CREATE_IF_NECESSARY, h);
								}
							}
							return db;
						}

						Object joins(SQLiteDatabase db, boolean b, SQLiteQueryBuilder qb) {
							SQLiteClosable c = b ? db : db.compileStatement("x");
							SQLiteProgram p = b ? db.compileStatement("y") : null;
							while (c != null && b) {
								c.close();
								c = p;
								b = false;
							}
							return qb != null ? c : p;
						}
					}
					""",
				),
			)
		assertThat(out["p/Branchy"]).isNotNull()
	}

	@Test
	fun `the androidx factory class is rewritten like the rest of its package, not excluded`() {
		val name = "androidx/sqlite/db/framework/FrameworkSQLiteOpenHelperFactory"
		val out =
			transform(
				src(
					"androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory",
					"""
					package androidx.sqlite.db.framework;
					import android.content.Context;
					import android.database.sqlite.SQLiteOpenHelper;
					public class FrameworkSQLiteOpenHelperFactory {
						public SQLiteOpenHelper create(Context c, String n) { return null; }
					}
					""",
				),
			)
		val n = node(out[name]!!)
		assertThat(n.name).isEqualTo(name)
		assertThat(
			n.method("create").desc,
		).isEqualTo("(Landroid/content/Context;Ljava/lang/String;)L${R}SQLiteOpenHelper;")
		assertThat(RewritePolicy.isExcluded(name)).isFalse()
	}

	@Test
	fun `fails with class, method and line for members requery lacks, collecting all of them`() {
		val sources =
			src(
				"p.Bad",
				"""
				package p;
				import android.database.sqlite.*;
				public class Bad {
					void one(SQLiteDatabase db) {
						db.execPerConnectionSQL("x", null);
					}
					void two(SQLiteDatabase db, SQLiteDatabase.OpenParams params) {
						db.setCustomScalarFunction("f", s -> s);
						SQLiteDatabase.openDatabase(new java.io.File("f"), params);
						new SQLiteDatabase.OpenParams.Builder().build();
					}
					void three(MyBuilder b, SQLiteQueryBuilder q) {
						b.isDistinct();
						q.setStrictGrammar(true);
					}
				}
				""",
			)
		val classes =
			Compiler.compile(
				listOf(
					sources,
					src("p.MyBuilder", "package p; public class MyBuilder extends android.database.sqlite.SQLiteQueryBuilder {}"),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Bad"]!!, hierarchy) }
		val message = e.message!!
		assertThat(message).contains("p.Bad")
		assertThat(message).contains("one(Landroid/database/sqlite/SQLiteDatabase;)V (line 6)")
		assertThat(message).contains("SQLiteDatabase.execPerConnectionSQL")
		assertThat(message).contains("two(")
		assertThat(message).contains("setCustomScalarFunction")
		assertThat(message).contains("OpenParams")
		assertThat(message).contains("(line 9)")
		assertThat(message).contains("(line 10)")
		assertThat(message).contains("(line 11)")
		// a subclass of SQLiteQueryBuilder is resolved through the hierarchy
		assertThat(message).contains("SQLiteQueryBuilder.isDistinct")
		assertThat(message).contains("SQLiteQueryBuilder.setStrictGrammar")
	}

	@Test
	fun `the failure says how to build when the class is in a library`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Lib",
						"""
						package p;
						public class Lib {
							void one(android.database.sqlite.SQLiteDatabase db) {
								db.execPerConnectionSQL("x", null);
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Lib"]!!, hierarchy) }
		val lastLine = e.message!!.lines().last()
		assertThat(lastLine).contains("in a library")
		assertThat(lastLine).contains("set cogo.sqliteDebugger=false in the gradle.properties that defines it, or in one read earlier")
		assertThat(lastLine).contains("Gradle user home, then the app module, the root, then its parent projects")
	}

	@Test
	fun `a missing member is found through every renamed ancestor of the owner`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Ancestors",
						"""
						package p;
						import android.database.sqlite.*;
						public class Ancestors {
							int program(SQLiteStatement stmt, SQLiteQuery query) { return stmt.getUniqueId() + query.getUniqueId(); }
							void closable(SQLiteDatabase db) { db.releaseReferenceFromContainer(); }
							void subclass(MyBuilder b) { b.isStrict(); b.close(); }
						}
						""",
					),
					src(
						"p.MyBuilder",
						"package p; public class MyBuilder extends android.database.sqlite.SQLiteQueryBuilder { void close() {} }",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Ancestors"]!!, hierarchy) }
		val message = e.message!!
		assertThat(message).contains("SQLiteProgram.getUniqueId")
		assertThat(message).contains("SQLiteClosable.releaseReferenceFromContainer")
		assertThat(message).contains("SQLiteQueryBuilder.isStrict")
		assertThat(message).doesNotContain("close")
	}

	@Test
	fun `hierarchy lookups are made once per owner and not for classes that cannot be SQLite subclasses`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Chatty",
						"""
						package p;
						import android.database.sqlite.*;
						public class Chatty {
							int go(String s, StringBuilder sb, java.util.List<String> l, android.widget.TextView tv, Mine a, Mine b, SQLiteStatement st) {
								sb.append(s.length()).append(s.trim()).append(l.size());
								tv.setText(s); tv.setText(s);
								a.run(); a.run(); b.run();
								return st.getUniqueId() > 0 ? 1 : 0;
							}
						}
						""",
					),
					src("p.Mine", "package p; public class Mine { void run() {} }"),
				),
			)
		val asked = mutableListOf<String>()
		val counting =
			ClassHierarchy { name ->
				asked += name
				null
			}
		// SQLiteStatement.getUniqueId fails the build (requery lacks it); the failure comes after every lookup, at the end
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Chatty"]!!, counting) }
		assertThat(e.message).contains("getUniqueId")
		assertThat(asked.filter { it.startsWith("java/") || it.startsWith("android/") }).isEmpty()
		assertThat(asked.groupingBy { it }.eachCount().filterValues { it > 1 }).isEmpty()
		// ordinary calls on app classes need no lookup: no rule can match their name or descriptor
		assertThat(asked).doesNotContain("p/Mine")
	}

	@Test
	fun `a call whose name a rule lists, or whose descriptor has a CursorWindow, still looks the owner up`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Named",
						"""
						package p;
						public class Named {
							void go(Mine a, Other b, Third c, android.database.CursorWindow w) {
								a.getUniqueId();
								a.getUniqueId();
								b.fetch(w);
								c.ordinary();
							}
						}
						""",
					),
					src("p.Mine", "package p; public class Mine { int getUniqueId() { return 0; } }"),
					src("p.Other", "package p; public class Other { void fetch(android.database.CursorWindow w) {} }"),
					src("p.Third", "package p; public class Third { void ordinary() {} }"),
				),
			)
		val asked = mutableListOf<String>()
		// getUniqueId()I names no SQLite type, so on an owner that cannot be resolved it only warns
		SqliteRewriter.rewrite(
			classes["p/Named"]!!,
			ClassHierarchy { name ->
				asked += name
				null
			},
		)
		assertThat(asked).containsExactly("p/Mine", "p/Other")
	}

	@Test
	fun `field accesses and constructors of app classes trigger no hierarchy lookup`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Fields",
						"""
						package p;
						public class Fields {
							int go(Holder h) { h.count++; return h.count + new Holder().count; }
						}
						""",
					),
					src("p.Holder", "package p; public class Holder { int count; }"),
				),
			)
		val asked = mutableListOf<String>()
		SqliteRewriter.rewrite(
			classes["p/Fields"]!!,
			ClassHierarchy { name ->
				asked += name
				null
			},
		)
		assertThat(asked).isEmpty()
	}

	@Test
	fun `DatabaseUtils helpers that take SQLite types are redirected to the runtime`() {
		val out =
			transform(
				src(
					"p.Utils",
					"""
					package p;
					import android.database.DatabaseUtils;
					import android.database.sqlite.*;
					public class Utils {
						long go(SQLiteDatabase db, SQLiteStatement st, String[] a, boolean b) {
							long n = 0;
							if (b) {
								n += DatabaseUtils.queryNumEntries(db, "t");
								n += DatabaseUtils.queryNumEntries(db, "t", "x");
							} else {
								n += DatabaseUtils.queryNumEntries(db, "t", "x", a);
							}
							for (int i = 0; i < 2; i++) {
								n += DatabaseUtils.longForQuery(db, "q", a) + DatabaseUtils.longForQuery(st, a);
								n += DatabaseUtils.stringForQuery(db, "q", a).length() + DatabaseUtils.stringForQuery(st, a).length();
							}
							return n;
						}
					}
					""",
				),
			)["p/Utils"]!!
		val calls = node(out).method("go").calls()
		assertThat(calls.filter { it.owner == "android/database/DatabaseUtils" }).isEmpty()
		val redirected = calls.filter { it.owner == HELPER }
		assertThat(redirected.map { it.name }.groupingBy { it }.eachCount())
			.containsExactly("queryNumEntries", 3, "longForQuery", 2, "stringForQuery", 2)
		assertThat(redirected.map { it.opcode }.toSet()).containsExactly(org.objectweb.asm.Opcodes.INVOKESTATIC)
		assertThat(redirected.first { it.name == "longForQuery" && it.desc.contains("Statement") }.desc)
			.isEqualTo("(L${R}SQLiteStatement;[Ljava/lang/String;)J")
		assertThat(redirected.first { it.name == "queryNumEntries" && it.desc.contains("Ljava/lang/String;Ljava/lang/String;)") }.desc)
			.isEqualTo("(L${R}SQLiteDatabase;Ljava/lang/String;Ljava/lang/String;)J")
	}

	@Test
	fun `platform methods with SQLite types that have no requery counterpart fail the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.BadUtils",
						"""
						package p;
						import android.database.DatabaseUtils;
						import android.database.sqlite.*;
						public class BadUtils {
							void one(SQLiteDatabase db, SQLiteStatement st, String[] a, SQLiteProgram p) throws Exception {
								DatabaseUtils.blobFileDescriptorForQuery(db, "q", a);
								DatabaseUtils.blobFileDescriptorForQuery(st, a);
								DatabaseUtils.bindObjectToProgram(p, 1, "x");
								new DatabaseUtils.InsertHelper(db, "t");
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/BadUtils"]!!, hierarchy) }
		val message = e.message!!
		assertThat(message).contains("p.BadUtils")
		assertThat(message).contains("DatabaseUtils.blobFileDescriptorForQuery")
		assertThat(message).contains("DatabaseUtils.bindObjectToProgram")
		assertThat(message).contains("DatabaseUtils\$InsertHelper.<init>")
		for (line in 7..10) assertThat(message).contains("(line $line)")
	}

	@Test
	fun `Context database calls that cannot be redirected fail the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.SuperCall",
						"""
						package p;
						public class SuperCall extends android.app.Activity {
							void go(android.database.sqlite.SQLiteDatabase.CursorFactory f) {
								super.openOrCreateDatabase("n", 0, f);
							}
							boolean del() {
								return super.deleteDatabase("n");
							}
						}
						""",
					),
					src(
						"p.OverridesBoth",
						"""
						package p;
						import android.database.sqlite.*;
						public class OverridesBoth extends android.content.ContextWrapper {
							public OverridesBoth() { super(null); }
							@Override public SQLiteDatabase openOrCreateDatabase(String n, int m, SQLiteDatabase.CursorFactory f) { return null; }
							@Override public boolean deleteDatabase(String n) { return true; }
						}
						""",
					),
					src(
						"p.Unknown",
						"""
						package p;
						public class Unknown {
							boolean go(q.Lib lib, android.database.sqlite.SQLiteDatabase.CursorFactory f) {
								lib.openOrCreateDatabase("n", 0, f);
								return lib.deleteDatabase("n");
							}
						}
						""",
					),
					src(
						"q.Lib",
						"""
						package q;
						public class Lib {
							public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String n, int m, android.database.sqlite.SQLiteDatabase.CursorFactory f) { return null; }
							public boolean deleteDatabase(String n) { return true; }
						}
						""",
					),
				),
			)

		fun failure(name: String) =
			assertThrows(SqliteRewriteException::class.java) {
				SqliteRewriter.rewrite(classes[name]!!, hierarchy)
			}.message!!
		failure("p/SuperCall").let {
			assertThat(it).contains("go(")
			assertThat(it).contains("del(")
			assertThat(it).contains("super")
		}
		failure("p/OverridesBoth").let {
			assertThat(it).contains("overrides Context.openOrCreateDatabase")
			assertThat(it).contains("overrides Context.deleteDatabase")
		}
		failure("p/Unknown").let {
			assertThat(it).contains("q/Lib")
			assertThat(it).contains("(line 5)")
			assertThat(it).contains("(line 6)")
		}
	}

	@Test
	fun `method references get the same rules as calls, or fail asking for a lambda`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Refs",
						"""
						package p;
						import android.content.Context;
						import android.database.Cursor;
						import android.database.sqlite.*;
						public class Refs {
							interface Open { SQLiteDatabase open(String n, int m, SQLiteDatabase.CursorFactory f); }
							interface Opener { SQLiteDatabase open(String n, SQLiteDatabase.CursorFactory f, int flags); }
							Object rawQuery(SQLiteDatabase db) {
								java.util.function.BiFunction<String, String[], Cursor> f = db::rawQuery;
								return f;
							}
							Object delete(Context ctx) {
								java.util.function.Predicate<String> p = ctx::deleteDatabase;
								return p;
							}
							Object open(Context ctx) {
								Open o = ctx::openOrCreateDatabase;
								return o;
							}
							Object staticOpen() {
								Opener o = SQLiteDatabase::openDatabase;
								return o;
							}
							Object missing(SQLiteDatabase db) {
								Runnable r = db::releaseReferenceFromContainer;
								return r;
							}
						}
						""",
					),
				),
			)
		val message =
			assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Refs"]!!, hierarchy) }.message!!
		for (method in listOf("rawQuery", "delete", "open", "staticOpen", "missing")) {
			assertThat(message).contains("$method(")
		}
		assertThat(message).contains("method reference")
		assertThat(message).contains("lambda")
	}

	@Test
	fun `method references and lambdas that need no rule are left alone`() {
		val out =
			transform(
				src(
					"p.FineRefs",
					"""
					package p;
					import android.database.Cursor;
					import android.database.sqlite.*;
					public class FineRefs {
						Object go(SQLiteDatabase db, java.util.List<String> l) {
							Runnable begin = db::beginTransaction;
							java.util.function.Function<String, Integer> len = String::length;
							java.util.function.Supplier<SQLiteStatement> s = () -> db.compileStatement("x");
							java.util.function.Function<String, Cursor> q = a -> db.rawQuery(a, null);
							l.forEach(x -> db.execSQL(x));
							return new Object[] {begin, len, s, q};
						}
					}
					""",
				),
			)["p/FineRefs"]!!
		val n = node(out)
		assertThat(
			n.methods
				.flatMap { it.calls() }
				.filter { it.name == "rawQuery" }
				.map { it.desc },
		).containsExactly("(Ljava/lang/String;[Ljava/lang/Object;)Landroid/database/Cursor;")
	}

	@Test
	fun `fails for a cast of an SQLite cursor to AbstractWindowedCursor but not for other values`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Casts",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class Casts {
							Object viaLocal(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								return (AbstractWindowedCursor) c;
							}
							Object viaSqliteCursor(SQLiteCursor c) {
								Object o = c;
								return (AbstractWindowedCursor) o;
							}
						}
						""",
					),
					src(
						"p.Fine",
						"""
						package p;
						import android.database.*;
						public class Fine {
							Object other(Cursor fromContentProvider) {
								return (AbstractWindowedCursor) fromContentProvider;
							}
							boolean guarded(Cursor c) {
								return c instanceof AbstractWindowedCursor;
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Casts"]!!, hierarchy) }
		assertThat(e.message).contains("viaLocal")
		assertThat(e.message).contains("viaSqliteCursor")
		assertThat(e.message).contains("AbstractWindowedCursor")
		SqliteRewriter.rewrite(classes["p/Fine"]!!, hierarchy)
	}

	@Test
	fun `a cursor the app constructs itself is tainted, SQLiteCursor or a subclass of it`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.MyCursor",
						"""
						package p;
						import android.database.sqlite.*;
						public class MyCursor extends SQLiteCursor {
							public MyCursor(SQLiteCursorDriver d, String t, SQLiteQuery q) { super(d, t, q); }
						}
						""",
					),
					src(
						"p.News",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class News {
							Object constructed(SQLiteCursorDriver d, SQLiteQuery q) {
								Cursor c = new SQLiteCursor(d, "t", q);
								return (AbstractWindowedCursor) c;
							}
							Object subclassed(SQLiteCursorDriver d, SQLiteQuery q) {
								Cursor c = new MyCursor(d, "t", q);
								return (AbstractWindowedCursor) c;
							}
						}
						""",
					),
				),
			)
		val withMyCursor =
			ClassHierarchy { name ->
				if (name == "p/MyCursor") {
					listOf(A + "SQLiteCursor", "android/database/AbstractWindowedCursor", "java/lang/Object")
				} else {
					null
				}
			}
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/News"]!!, withMyCursor) }
		assertThat(e.message).contains("constructed")
		assertThat(e.message).contains("subclassed")
		assertThat(e.message).contains("cast of an SQLite cursor to android.database.AbstractWindowedCursor")
	}

	@Test
	fun `taint of an SQLite cursor survives a join point`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Joins",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class Joins {
							Object assignedOnOneBranch(Cursor other, SQLiteDatabase db, boolean b) {
								Cursor c = other;
								if (b) {
									c = db.rawQuery("x", null);
								}
								return (AbstractWindowedCursor) c;
							}
							Object assignedInElse(Cursor other, SQLiteDatabase db, boolean b) {
								Cursor c;
								if (b) {
									c = other;
								} else {
									c = db.rawQuery("x", null);
								}
								return (AbstractWindowedCursor) c;
							}
							Object assignedInLoop(Cursor other, SQLiteDatabase db, int n) {
								Cursor c = other;
								for (int i = 0; i < n; i++) {
									c = db.rawQuery("x", null);
								}
								return (AbstractWindowedCursor) c;
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Joins"]!!, hierarchy) }
		assertThat(e.message).contains("assignedOnOneBranch")
		assertThat(e.message).contains("assignedInElse")
		assertThat(e.message).contains("assignedInLoop")
	}

	@Test
	fun `casts of an SQLite cursor to AbstractCursor and CrossProcessCursor fail too`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.MoreCasts",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class MoreCasts {
							Object toAbstract(SQLiteDatabase db) {
								return (AbstractCursor) db.rawQuery("x", null);
							}
							Object toCrossProcess(SQLiteCursor c) {
								Object o = c;
								return (CrossProcessCursor) o;
							}
							boolean guarded(SQLiteDatabase db) {
								return db.rawQuery("x", null) instanceof CrossProcessCursor;
							}
						}
						""",
					),
					src(
						"p.FineCasts",
						"""
						package p;
						import android.database.*;
						public class FineCasts {
							Object other(Cursor fromContentProvider) {
								return (AbstractCursor) fromContentProvider;
							}
							Object cross(Cursor fromContentProvider) {
								return (CrossProcessCursor) fromContentProvider;
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/MoreCasts"]!!, hierarchy) }
		assertThat(e.message).contains("toAbstract")
		assertThat(e.message).contains("android.database.AbstractCursor")
		assertThat(e.message).contains("toCrossProcess")
		assertThat(e.message).contains("android.database.CrossProcessCursor")
		assertThat(e.message).doesNotContain("guarded")
		SqliteRewriter.rewrite(classes["p/FineCasts"]!!, hierarchy)
	}

	@Test
	fun `a call through CursorWindow of a renamed class fails`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Window",
						"package p; public class Window { Object go(android.database.sqlite.SQLiteCursor c) { return c.getWindow(); } }",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Window"]!!, hierarchy) }
		assertThat(e.message).contains("CursorWindow")
	}

	@Test
	fun `the helper package is renamed but neither redirected nor failed, and framework only skips the fail rule`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"org.appdevforall.sqliterewrite.SqliteRewriteRuntime",
						"""
						package org.appdevforall.sqliterewrite;
						import android.database.sqlite.SQLiteDatabase;
						public class SqliteRewriteRuntime {
							public static SQLiteDatabase openDatabase(String p, SQLiteDatabase.CursorFactory f, int fl) {
								return SQLiteDatabase.openDatabase(p, f, fl);
							}
							public static void bad(SQLiteDatabase db) { db.execPerConnectionSQL("x", null); }
						}
						""",
					),
					src(
						"androidx.sqlite.db.framework.FrameworkSQLiteDatabase",
						"""
						package androidx.sqlite.db.framework;
						import android.database.sqlite.SQLiteDatabase;
						public class FrameworkSQLiteDatabase {
							void exec(SQLiteDatabase db, String[] a) {
								db.execPerConnectionSQL("x", null);
								db.rawQuery("x", a);
							}
						}
						""",
					),
				),
			)
		val helper = node(SqliteRewriter.rewrite(classes["org/appdevforall/sqliterewrite/SqliteRewriteRuntime"]!!, hierarchy))
		val inner = helper.method("openDatabase").call("openDatabase")
		assertThat(inner.owner).isEqualTo(R + "SQLiteDatabase")
		assertThat(inner.desc).isEqualTo("(Ljava/lang/String;L${R}SQLiteDatabase\$CursorFactory;I)L${R}SQLiteDatabase;")

		val framework = node(SqliteRewriter.rewrite(classes["androidx/sqlite/db/framework/FrameworkSQLiteDatabase"]!!, hierarchy))
		assertThat(framework.method("exec").call("rawQuery").desc).contains("[Ljava/lang/Object;")
	}

	@Test
	fun `a type test on OpenParams fails too`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Fields",
						"package p; public class Fields { Object go(Object o) { return o instanceof android.database.sqlite.SQLiteDatabase.OpenParams; } }",
					),
				),
			)
		assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Fields"]!!, hierarchy) }
	}

	private fun openParamsArrayFailure(body: String): String {
		val classes =
			Compiler.compile(
				listOf(src("p.Arrays", "package p; import android.database.sqlite.*; public class Arrays { $body }")),
			)
		return assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Arrays"]!!, hierarchy) }.message!!
	}

	@Test
	fun `a two-dimensional OpenParams array returned as Object fails (MULTIANEWARRAY)`() {
		val message = openParamsArrayFailure("Object go() { return new SQLiteDatabase.OpenParams[1][1]; }")
		assertThat(message).contains("OpenParams, which requery lacks")
		assertThat(message).contains("go()Ljava/lang/Object; (line 1)")
	}

	@Test
	fun `a cast to an OpenParams array fails`() {
		val message = openParamsArrayFailure("Object go(Object o) { return (SQLiteDatabase.OpenParams[]) o; }")
		assertThat(message).contains("OpenParams, which requery lacks")
	}

	@Test
	fun `a two-dimensional OpenParams ANEWARRAY fails`() {
		val message = openParamsArrayFailure("Object go() { return new SQLiteDatabase.OpenParams[1][]; }")
		assertThat(message).contains("OpenParams, which requery lacks")
	}

	@Test
	fun `an instanceof test on an OpenParams array fails`() {
		val message = openParamsArrayFailure("boolean go(Object o) { return o instanceof SQLiteDatabase.OpenParams[][]; }")
		assertThat(message).contains("OpenParams, which requery lacks")
	}

	@Test
	fun `arrays of a supported type still pass`() {
		val out =
			transform(
				src(
					"p.Ok",
					"""
					package p;
					import android.database.sqlite.*;
					public class Ok {
						Object two() { return new SQLiteDatabase[1][1]; }
						Object one() { return new SQLiteDatabase[1]; }
						Object cast(Object o) { return (SQLiteDatabase[]) o; }
						Object strings() { return new String[1][1]; }
					}
					""",
				),
			)
		assertThat(out).containsKey("p/Ok")
	}

	@Test
	fun `androidx core's SQLiteCursorCompat helper is rewritten but never fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"androidx.core.database.sqlite.SQLiteCursorCompat",
						"""
						package androidx.core.database.sqlite;
						public class SQLiteCursorCompat {
							public static void setFillWindowForwardOnly(android.database.sqlite.SQLiteCursor c, boolean b) {
								c.setFillWindowForwardOnly(b);
							}
						}
						""",
					),
				),
			)
		val out = node(SqliteRewriter.rewrite(classes["androidx/core/database/sqlite/SQLiteCursorCompat"]!!, hierarchy))
		assertThat(out.method("setFillWindowForwardOnly").desc).isEqualTo("(L${R}SQLiteCursor;Z)V")
		assertThat(RewritePolicy.forClass("androidx/core/database/sqlite/SQLiteCursorCompat\$Api28Impl")).isEqualTo(RewritePolicy.NO_FAIL)
	}

	@Test
	fun `a driver that declares both query overloads fails with its class and method, before D8 would`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.TwoQueries",
						"""
						package p;
						import android.database.Cursor;
						import android.database.sqlite.*;
						public abstract class TwoQueries implements SQLiteCursorDriver {
							public Cursor query(SQLiteDatabase.CursorFactory f, String[] args) { return null; }
							public Cursor query(SQLiteDatabase.CursorFactory f, Object[] args) { return null; }
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/TwoQueries"]!!) }
		val message = e.message!!
		assertThat(message).contains("p.TwoQueries")
		assertThat(message).contains("method 'query")
		assertThat(message).contains("are both declared")
	}

	@Test
	fun `a cursor driver that uses its String array parameter verifies and links, with every kind of frame`() {
		val out =
			transform(
				src(
					"p.Driver",
					"""
					package p;
					import android.database.Cursor;
					import android.database.sqlite.*;
					public class Driver implements SQLiteCursorDriver {
						static int sink(String[] a) { return a.length; }
						public Cursor query(SQLiteDatabase.CursorFactory f, String[] args) {
							int x = args[0].length();
							if (f == null) {
								x += sink(args);
							}
							int a = 1, b = 2, c = 3, d = 4;
							for (int i = 0; i < x; i++) {
								if (args.length > i) {
									x += args[i].length();
								} else {
									x += sink(args);
								}
							}
							return x > a + b + c + d ? null : null;
						}
						public void cursorDeactivated() {}
						public void cursorRequeried(Cursor c) {}
						public void cursorClosed() {}
						public void setBindArguments(String[] a) {}
					}
					""",
				),
				src(
					"p.LoopFirst",
					"""
					package p;
					import android.database.Cursor;
					import android.database.sqlite.*;
					public abstract class LoopFirst implements SQLiteCursorDriver {
						public Cursor query(SQLiteDatabase.CursorFactory f, String[] args) {
							for (;;) {
								if (args[0].length() > 1) {
									return null;
								}
								Driver.sink(args);
							}
						}
					}
					""",
				),
			)
		val query = node(out["p/Driver"]!!).method("query")
		assertThat(query.desc).isEqualTo("(L${R}SQLiteDatabase\$CursorFactory;[Ljava/lang/Object;)Landroid/database/Cursor;")
		val first = query.instructions.filter { it.opcode >= 0 }.take(3)
		assertThat(first.map { it.opcode }).containsExactly(25, 192, 58).inOrder() // ALOAD, CHECKCAST, ASTORE
		assertThat((first[1] as TypeInsnNode).desc).isEqualTo("[Ljava/lang/String;")
	}

	@Test
	fun `SQL text with COLLATE UNICODE fails the build, with class, method and line`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Dao",
						"""
						package p;
						public class Dao {
							static final String K = "SELECT * FROM t ORDER BY n Collate  Unicode";
							String direct() {
								return "SELECT * FROM t ORDER BY n COLLATE\n\tUNICODE".trim();
							}
							String viaConstant() { return K; }
							String fine() { return "SELECT * FROM t ORDER BY n COLLATE NOCASE; collateral unicode"; }
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Dao"]!!) }
		val message = e.message!!
		assertThat(message).contains("p.Dao")
		assertThat(message).contains("direct()Ljava/lang/String; (line ")
		assertThat(message).contains("viaConstant()Ljava/lang/String; (line ")
		assertThat(message).contains("COLLATE UNICODE")
		assertThat(message).doesNotContain("fine()")
	}

	@Test
	fun `COLLATE UNICODE is found through comments and quotes, and a custom UNICODE_CI collation passes`() {
		val forms =
			listOf(
				"COLLATE /* c */ UNICODE",
				"COLLATE -- c\\n UNICODE",
				"COLLATE \\\"UNICODE\\\"",
				"COLLATE 'UNICODE'",
				"COLLATE [UNICODE]",
				"COLLATE `UNICODE`",
				"COLLATE\\\"UNICODE\\\"",
				"COLLATE'UNICODE'",
				"COLLATE[UNICODE]",
				"COLLATE`UNICODE`",
			)
		for (form in forms) {
			val classes =
				Compiler.compile(
					listOf(
						src(
							"p.Q",
							"package p; public class Q { String q() { return \"SELECT * FROM t ORDER BY n $form\"; } }",
						),
					),
				)
			val e = assertThrows(SqliteRewriteException::class.java, { SqliteRewriter.rewrite(classes["p/Q"]!!) }, "form: $form")
			assertThat(e.message).contains("COLLATE UNICODE")
		}
		for (custom in listOf("UNICODE_CI", "\\\"UNICODE-CI\\\"", "[UNICODE-CI]", "\\\"UNICODE_CI\\\"", "'UNICODE-CI'", "`UNICODE-CI`")) {
			val ok =
				Compiler.compile(
					listOf(
						src(
							"p.Ci",
							"package p; public class Ci { String q() { return \"SELECT * FROM t ORDER BY n COLLATE $custom\"; } }",
						),
					),
				)
			SqliteRewriter.rewrite(ok["p/Ci"]!!)
		}
	}

	@Test
	fun `COLLATE LOCALIZED is found through comments and quotes, and a custom name only passes`() {
		val forms =
			listOf(
				"COLLATE localized",
				"COLLATE /* c */ LOCALIZED",
				"COLLATE -- c\\n LOCALIZED",
				"COLLATE \\\"LOCALIZED\\\"",
				"COLLATE 'LOCALIZED'",
				"COLLATE [LOCALIZED]",
				"COLLATE `LOCALIZED`",
				"COLLATE\\\"LOCALIZED\\\"",
				"COLLATE'LOCALIZED'",
				"COLLATE[LOCALIZED]",
				"COLLATE`LOCALIZED`",
			)
		for (form in forms) {
			val classes =
				Compiler.compile(
					listOf(
						src(
							"p.L",
							"package p; public class L { String q() { return \"SELECT * FROM t ORDER BY n $form\"; } }",
						),
					),
				)
			val warnings = mutableListOf<String>()
			SqliteRewriter.rewrite(classes["p/L"]!!, warn = { warnings += it })
			assertThat(warnings).hasSize(1)
		}
		for (custom in listOf("LOCALIZED_CI", "\\\"LOCALIZED-CI\\\"", "[LOCALIZED-CI]", "\\\"LOCALIZED_CI\\\"")) {
			val classes =
				Compiler.compile(
					listOf(
						src(
							"p.L",
							"package p; public class L { String q() { return \"SELECT * FROM t ORDER BY n COLLATE $custom\"; } }",
						),
					),
				)
			val warnings = mutableListOf<String>()
			SqliteRewriter.rewrite(classes["p/L"]!!, warn = { warnings += it })
			assertThat(warnings).isEmpty()
		}
	}

	@Test
	fun `openOrCreateDatabase called through an app interface warns and does not fail`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Dbs",
						"""
						package p;
						public interface Dbs {
							android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String n, int m, android.database.sqlite.SQLiteDatabase.CursorFactory f);
							boolean deleteDatabase(String n);
						}
						""",
					),
					src("p.DbsActivity", "package p; public class DbsActivity extends android.app.Activity implements Dbs {}"),
					src(
						"p.ThroughDbs",
						"""
						package p;
						public class ThroughDbs {
							Object go(Dbs d, android.database.sqlite.SQLiteDatabase.CursorFactory f) {
								d.deleteDatabase("n");
								return d.openOrCreateDatabase("n", 0, f);
							}
						}
						""",
					),
				),
			)
		val warnings = mutableListOf<String>()
		for (name in listOf("p/Dbs", "p/DbsActivity", "p/ThroughDbs")) {
			SqliteRewriter.rewrite(classes[name]!!, hierarchy, warn = { warnings += it })
		}
		assertThat(warnings).hasSize(1)
		assertThat(warnings.single()).contains("p.ThroughDbs.go (line 6)")
		assertThat(warnings.single()).contains("p.Dbs.openOrCreateDatabase(")
		assertThat(warnings.single()).contains("called through an interface")
		assertThat(warnings.single()).contains("AbstractMethodError")
	}

	@Test
	fun `COLLATE LOCALIZED only warns`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Sorted",
						"package p; public class Sorted { String q() { return \"SELECT * FROM t ORDER BY n collate localized\"; } String n() { return \"x\"; } }",
					),
				),
			)
		val warnings = mutableListOf<String>()
		SqliteRewriter.rewrite(classes["p/Sorted"]!!, warn = { warnings += it })
		assertThat(warnings).hasSize(1)
		assertThat(warnings.single()).contains("p.Sorted.q")
		assertThat(warnings.single()).contains("line ")
		assertThat(warnings.single()).contains("byte")
		assertThat(warnings.single()).contains("REINDEX LOCALIZED")
		assertThat(warnings.single()).contains("indexed lookup can miss rows")
		assertThat(warnings.single()).contains("start from an empty database")
	}

	@Test
	fun `a string naming a renamed class only warns, and one naming a kept class does not`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.ByName",
						"""
						package p;
						public class ByName {
							Class<?> db() throws Exception { return Class.forName("android.database.sqlite.SQLiteDatabase"); }
							String factory() { return "android/database/sqlite/SQLiteDatabase${'$'}CursorFactory"; }
							String kept() { return "android.database.sqlite.SQLiteException android.database.sqlite.SQLiteDatabaseLockedException"; }
						}
						""".trimIndent(),
					),
				),
			)
		val warnings = mutableListOf<String>()
		SqliteRewriter.rewrite(classes["p/ByName"]!!, warn = { warnings += it })
		assertThat(warnings).hasSize(2)
		assertThat(warnings[0]).contains("p.ByName.db (line ")
		assertThat(warnings[0]).contains("\"android.database.sqlite.SQLiteDatabase\"")
		assertThat(warnings[1]).contains("p.ByName.factory (line ")
		assertThat(warnings[1]).contains("\"android/database/sqlite/SQLiteDatabase\$CursorFactory\"")
	}

	@Test
	fun `a string that only contains a renamed class name inside a longer name does not warn`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Longer",
						"""
						package p;
						public class Longer {
							String longer() { return "xandroid.database.sqlite.SQLiteDatabase"; }
							String named() { return "android.database.sqlite.SQLiteDatabase"; }
						}
						""".trimIndent(),
					),
				),
			)
		val warnings = mutableListOf<String>()
		SqliteRewriter.rewrite(classes["p/Longer"]!!, warn = { warnings += it })
		assertThat(warnings).hasSize(1)
		assertThat(warnings.single()).contains("p.Longer.named (line ")
	}

	@Test
	fun `a type descriptor or array class name naming a renamed class still warns`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Descriptors",
						"""
						package p;
						public class Descriptors {
							String array() { return "[Landroid.database.sqlite.SQLiteDatabase;"; }
							String method() { return "(Landroid/database/sqlite/SQLiteDatabase;)V"; }
						}
						""".trimIndent(),
					),
				),
			)
		val warnings = mutableListOf<String>()
		SqliteRewriter.rewrite(classes["p/Descriptors"]!!, warn = { warnings += it })
		assertThat(warnings).hasSize(2)
		assertThat(warnings[0]).contains("p.Descriptors.array (line ")
		assertThat(warnings[1]).contains("p.Descriptors.method (line ")
	}

	@Test
	fun `calls on android's CursorWindow are not reported even when the hierarchy says it extends SQLiteClosable`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Windows",
						"""
						package p;
						import android.database.CursorWindow;
						public class Windows {
							void go(CursorWindow w) { w.releaseReferenceFromContainer(); w.close(); }
							Object parcel(android.os.Parcel p) { return CursorWindow.newFromParcel(p); }
						}
						""",
					),
				),
			)
		val withClosable =
			ClassHierarchy { name ->
				if (name == "android/database/CursorWindow") listOf(A + "SQLiteClosable", "java/lang/Object") else null
			}
		SqliteRewriter.rewrite(classes["p/Windows"]!!, withClosable)
	}

	@Test
	fun `inherited deprecated cursor members that requery lacks fail the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.CursorUser",
						"""
						package p;
						import android.database.sqlite.SQLiteCursor;
						public class CursorUser {
							boolean types(SQLiteCursor c) { return c.isBlob(0) || c.isFloat(1) || c.isLong(2) || c.isString(3); }
							Object uris(SQLiteCursor c) { return c.getNotificationUris(); }
						}
						""",
					),
					src(
						"p.MyCursor",
						"""
						package p;
						import android.database.sqlite.*;
						public class MyCursor extends SQLiteCursor {
							public MyCursor(SQLiteCursorDriver d, String t, SQLiteQuery q) { super(d, t, q); }
							boolean updated(int i) { return isFieldUpdated(i) || getUpdatedField(i) != null; }
							Object window() { return mWindow; }
							boolean fine() { return isClosed() && getCount() > 0; }
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/CursorUser"]!!, hierarchy) }
		for (name in listOf("isBlob", "isFloat", "isLong", "isString", "getNotificationUris")) {
			assertThat(e.message).contains("SQLiteCursor.$name")
		}
		val viaSubclass =
			ClassHierarchy { name ->
				if (name ==
					"p/MyCursor"
				) {
					listOf(A + "SQLiteCursor", "android/database/AbstractWindowedCursor", "java/lang/Object")
				} else {
					null
				}
			}
		val e2 = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/MyCursor"]!!, viaSubclass) }
		assertThat(e2.message).contains("SQLiteCursor.isFieldUpdated")
		assertThat(e2.message).contains("SQLiteCursor.getUpdatedField")
		assertThat(e2.message).contains("SQLiteCursor.mWindow")
		assertThat(e2.message).doesNotContain("isClosed")
		assertThat(e2.message).doesNotContain("getCount")
	}

	@Test
	fun `a cast guarded by an instanceof of the same type on the same value is not reported`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Guarded",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class Guarded {
							Object ifBlock(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								if (c instanceof AbstractWindowedCursor) {
									AbstractWindowedCursor w = (AbstractWindowedCursor) c;
									return w.getWindow();
								}
								return null;
							}
							Object and(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								return c instanceof AbstractCursor && ((AbstractCursor) c).getCount() > 0;
							}
							Object ternary(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								return c instanceof CrossProcessCursor ? (CrossProcessCursor) c : null;
							}
							Object early(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								if (!(c instanceof AbstractWindowedCursor)) {
									return null;
								}
								return (AbstractWindowedCursor) c;
							}
						}
						""",
					),
					src(
						"p.Unguarded",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class Unguarded {
							Object otherType(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								if (c instanceof AbstractCursor) {
									return (AbstractWindowedCursor) c;
								}
								return null;
							}
							Object otherValue(SQLiteDatabase db, Cursor d) {
								Cursor c = db.rawQuery("x", null);
								if (d instanceof AbstractWindowedCursor) {
									return (AbstractWindowedCursor) c;
								}
								return null;
							}
							Object reassigned(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								if (c instanceof AbstractWindowedCursor) {
									c = db.rawQuery("y", null);
									return (AbstractWindowedCursor) c;
								}
								return null;
							}
							Object afterTheBlock(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								if (c instanceof AbstractWindowedCursor) {
									c.close();
								}
								return (AbstractWindowedCursor) c;
							}
							Object negatedWithoutExit(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								if (!(c instanceof AbstractWindowedCursor)) {
									c.close();
								}
								return (AbstractWindowedCursor) c;
							}
						}
						""",
					),
				),
			)
		SqliteRewriter.rewrite(classes["p/Guarded"]!!, hierarchy)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Unguarded"]!!, hierarchy) }
		for (name in listOf("otherType", "otherValue", "reassigned", "afterTheBlock", "negatedWithoutExit")) {
			assertThat(e.message).contains(name)
		}
	}

	@Test
	fun `a query builder subclass that overrides the query taking a CancellationSignal fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.MyBuilder",
						"""
						package p;
						import android.database.Cursor;
						import android.database.sqlite.*;
						import android.os.CancellationSignal;
						public class MyBuilder extends SQLiteQueryBuilder {
							@Override
							public Cursor query(SQLiteDatabase db, String[] p, String s, String[] a, String g, String h, String o, String l,
									CancellationSignal c) {
								return super.query(db, p, s, a, g, h, o, l, c);
							}
							@Override
							public Cursor query(SQLiteDatabase db, String[] p, String s, String[] a, String g, String h, String o) {
								return null;
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/MyBuilder"]!!, hierarchy) }
		val overrides = e.message!!.lines().filter { "overrides SQLiteQueryBuilder.query" in it }
		// the overload without a signal keeps its descriptor in requery, so overriding it still works
		assertThat(overrides).hasSize(1)
		assertThat(overrides.single()).contains("Landroid/os/CancellationSignal;)Landroid/database/Cursor;'")
		assertThat(e.message).contains("p.MyBuilder")
	}

	@Test
	fun `a call a rule could match on an owner the hierarchy cannot resolve fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.UsesLost",
						"""
						package p;
						import android.database.sqlite.*;
						public class UsesLost {
							void go(Lost l, SQLiteDatabase db, String[] a, android.os.CancellationSignal s) {
								l.isStrict();
								l.query(db, a, "w", a, null, null, null, "1", s);
								l.rawQuery("x", a);
								l.delete("x");
							}
						}
						""",
					),
					// left out of the hierarchy, as a class missing from the runtime classpath is
					src(
						"p.Lost",
						"""
						package p;
						public class Lost extends android.database.sqlite.SQLiteQueryBuilder {
							public android.database.Cursor rawQuery(String s, String[] a) { return null; }
							public int delete(String s) { return 0; }
						}
						""",
					),
				),
			)
		val warnings = mutableListOf<String>()
		val bytes = classes["p/UsesLost"]!!
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(bytes, hierarchy, warn = warnings::add) }
		val unresolved =
			e.message!!
				.lines()
				.filter { "p.Lost cannot be resolved" in it }
				.map { it.substringAfter("whether its ").substringBefore(" is ") }
		// SQLiteDatabase is final, so no class inherits its rawQuery, and no rule has a delete(String).
		// isStrict()Z names no SQLite type, so it only warns; the query descriptor names SQLiteDatabase, so it fails.
		assertThat(unresolved).hasSize(1)
		assertThat(unresolved[0]).startsWith("query(Landroid/database/sqlite/SQLiteDatabase;")
		assertThat(warnings).hasSize(1)
		assertThat(warnings.single()).contains("p.Lost cannot be resolved")
		assertThat(warnings.single()).contains("isStrict()Z")
	}

	@Test
	fun `a static call on an unresolvable owner is not a Context call, a virtual one still fails`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.UsesStatic",
						"""
						package p;
						public class UsesStatic {
							boolean go() { return com.vendor.Store.deleteDatabase("n"); }
						}
						""",
					),
					src(
						"p.UsesVirtual",
						"""
						package p;
						public class UsesVirtual {
							boolean go(com.vendor.Dyn d) { return d.deleteDatabase("n"); }
						}
						""",
					),
					// left out of the hierarchy, as a library missing from the classpath is
					src(
						"com.vendor.Store",
						"""
						package com.vendor;
						public class Store {
							public static boolean deleteDatabase(String n) { return true; }
						}
						""",
					),
					src(
						"com.vendor.Dyn",
						"""
						package com.vendor;
						public class Dyn {
							public boolean deleteDatabase(String n) { return true; }
						}
						""",
					),
				),
			)
		// INVOKESTATIC com/vendor/Store.deleteDatabase(Ljava/lang/String;)Z
		SqliteRewriter.rewrite(classes["p/UsesStatic"]!!, hierarchy)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/UsesVirtual"]!!, hierarchy) }
		assertThat(e.message).contains("com/vendor/Dyn.deleteDatabase is a Context database method")
	}

	@Test
	fun `an unresolvable owner whose member names no SQLite type only warns`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.UsesRow",
						"""
						package p;
						public class UsesRow {
							boolean go(com.unknown.Row r) { return r.isString(0); }
						}
						""",
					),
					// left out of the hierarchy, as an optional class the app does not ship is
					src("com.unknown.Row", "package com.unknown; public class Row { public boolean isString(int i) { return false; } }"),
				),
			)
		val warnings = mutableListOf<String>()
		SqliteRewriter.rewrite(classes["p/UsesRow"]!!, hierarchy, warn = warnings::add)
		assertThat(warnings).hasSize(1)
		assertThat(warnings.single()).contains("p.UsesRow")
		assertThat(warnings.single()).contains("com.unknown.Row cannot be resolved")
		assertThat(warnings.single()).contains("isString(I)Z")
	}

	@Test
	fun `an unresolvable windowed cursor's setWindow(CursorWindow) and mWindow only warn`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.UsesWindowed",
						"""
						package p;
						import android.database.CursorWindow;
						public class UsesWindowed {
							void reset(com.unknown.Windowed c, CursorWindow w) { c.setWindow(w); }
							CursorWindow window(com.unknown.Windowed c) { return c.mWindow; }
						}
						""",
					),
					// a library's own windowed cursor, as android's AbstractWindowedCursor declares both members; left
					// out of the hierarchy, as an optional class the app does not ship is
					src(
						"com.unknown.Windowed",
						"""
						package com.unknown;
						public class Windowed {
							public android.database.CursorWindow mWindow;
							public void setWindow(android.database.CursorWindow w) {}
						}
						""",
					),
				),
			)
		val warnings = mutableListOf<String>()
		// CursorWindow is not an SQLite type: it carries every ContentProvider cursor across processes
		SqliteRewriter.rewrite(classes["p/UsesWindowed"]!!, hierarchy, warn = warnings::add)
		assertThat(warnings).hasSize(2)
		assertThat(warnings[0]).contains("its setWindow(Landroid/database/CursorWindow;)V is SQLiteCursor.setWindow")
		assertThat(warnings[0]).contains("the call is left as it is")
		assertThat(warnings[1]).contains("its mWindowLandroid/database/CursorWindow; is SQLiteCursor.mWindow")
		assertThat(warnings[1]).contains("the field access is left as it is")
	}

	@Test
	fun `an unresolved-owner warning names the method and line, once per place`() {
		val source =
			"""
			package p;
			public class Sites {
				boolean one(com.unknown.Row r) {
					return r.isString(0) && r.isString(1);
				}
				boolean two(com.unknown.Row r) {
					return r.isString(2);
				}
			}
			"""
		val classes =
			Compiler.compile(
				listOf(
					src("p.Sites", source),
					src("com.unknown.Row", "package com.unknown; public class Row { public boolean isString(int i) { return false; } }"),
				),
			)

		fun lineOf(text: String) = source.lines().indexOfFirst { text in it } + 1
		val warnings = mutableListOf<String>()
		SqliteRewriter.rewrite(classes["p/Sites"]!!, hierarchy, warn = warnings::add)
		// the two calls on one line make the same warning, logged once
		assertThat(warnings.map { it.substringBefore(": ") })
			.containsExactly("p.Sites.one (line ${lineOf("r.isString(0)")})", "p.Sites.two (line ${lineOf("r.isString(2)")})")
			.inOrder()
		assertThat(warnings.map { it.substringAfter(": ") }.distinct().single()).startsWith("com.unknown.Row cannot be resolved")
	}

	@Test
	fun `an unresolvable owner whose member names an SQLite type still fails`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.UsesQb",
						"""
						package p;
						import android.database.sqlite.*;
						public class UsesQb {
							void go(com.unknown.Qb q, SQLiteDatabase db, String[] a, android.os.CancellationSignal s) {
								q.query(db, a, "w", a, null, null, null, "1", s);
							}
						}
						""",
					),
					src(
						"com.unknown.Qb",
						"""
						package com.unknown;
						public class Qb extends android.database.sqlite.SQLiteQueryBuilder {}
						""",
					),
				),
			)
		val warnings = mutableListOf<String>()
		val bytes = classes["p/UsesQb"]!!
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(bytes, hierarchy, warn = warnings::add) }
		assertThat(e.message).contains("com.unknown.Qb cannot be resolved")
		assertThat(warnings).isEmpty()
	}

	@Test
	fun `an SQLite cursor used as an Android cursor class without a cast fails the build, and would not verify`() {
		fun up(pkg: String) =
			src(
				"$pkg.Up",
				"""
				package $pkg;
				import android.database.*;
				import android.database.sqlite.*;
				public class Up {
					AbstractCursor field;
					AbstractCursor returned(SQLiteCursor c) { return c; }
					void passed(SQLiteCursor c) { take(c); }
					static void take(AbstractWindowedCursor w) {}
					void stored(SQLiteCursor c) { field = c; }
					int calledOn(SQLiteCursor c) {
						AbstractCursor a = c;
						return a.getCount();
					}
					Object inFrame(SQLiteCursor c, boolean b) {
						AbstractCursor a = c;
						if (b) {
							a = null;
						}
						return a;
					}
					Cursor fine(SQLiteCursor c, Cursor other) {
						Cursor k = c;
						Object o = c;
						AbstractCursor a = (AbstractCursor) other;
						return k;
					}
				}
				""",
			)
		val classes = Compiler.compile(listOf(up("p")))
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Up"]!!, hierarchy) }
		for (name in listOf("returned", "passed", "stored", "calledOn", "inFrame")) {
			assertThat(e.message).contains("  - $name(")
		}
		assertThat(e.message).contains("an SQLite cursor used as android.database.AbstractWindowedCursor without a cast")
		assertThat(e.message).contains("an SQLite cursor used as android.database.AbstractCursor without a cast")
		assertThat(e.message).doesNotContain("fine(")
		// The failure mode: rewritten in a package the fail rule exempts, the same class does not verify
		val unverified = assertThrows(IllegalStateException::class.java) { transform(up("androidx.sqlite.db.framework")) }
		assertThat(unverified.message).contains("does not verify")
		assertThat(unverified.message).contains("androidx/sqlite/db/framework/Up")
	}

	@Test
	fun `an SQLite cursor stored into an array of an Android cursor class fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Stores",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class Stores {
							void param(AbstractCursor[] a, SQLiteCursor c) {
								a[0] = c;
							}
							AbstractWindowedCursor[] fresh(SQLiteCursor c) {
								AbstractWindowedCursor[] a = new AbstractWindowedCursor[1];
								a[0] = c;
								return a;
							}
							void crossProcess(CrossProcessCursor[] a, SQLiteCursor c) {
								Object[] same = a;
								same[0] = c;
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Stores"]!!, hierarchy) }
		assertThat(e.message).contains("'p.Stores'")
		assertThat(e.message).contains(
			"  - param([Landroid/database/AbstractCursor;Landroid/database/sqlite/SQLiteCursor;)V (line 7): an SQLite cursor stored " +
				"into an array of android.database.AbstractCursor; requery's SQLiteCursor is not one, so the store would throw ArrayStoreException",
		)
		assertThat(e.message).contains(
			"  - fresh(Landroid/database/sqlite/SQLiteCursor;)[Landroid/database/AbstractWindowedCursor; (line 11): " +
				"an SQLite cursor stored into an array of android.database.AbstractWindowedCursor",
		)
		// the Object[] local holds the parameter's array, which is a CrossProcessCursor[] on every path
		assertThat(e.message).contains(
			"  - crossProcess([Landroid/database/CrossProcessCursor;Landroid/database/sqlite/SQLiteCursor;)V (line 16): " +
				"an SQLite cursor stored into an array of android.database.CrossProcessCursor",
		)
	}

	@Test
	fun `an SQLite cursor stored into an Android cursor array loaded from an array of them fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Nested",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class Nested {
							void param(AbstractCursor[][] g, SQLiteCursor c) {
								g[0][0] = c;
							}
							void fresh(SQLiteCursor c) {
								AbstractCursor[][] g = new AbstractCursor[2][2];
								g[1][1] = c;
							}
							void rows(SQLiteCursor c) {
								AbstractWindowedCursor[][] g = new AbstractWindowedCursor[2][];
								g[0] = new AbstractWindowedCursor[1];
								AbstractWindowedCursor[] row = g[0];
								row[0] = c;
							}
							void threeDims(CrossProcessCursor[][][] g, SQLiteCursor c) {
								g[0][1][2] = c;
							}
							AbstractCursor[] initializer(SQLiteCursor c) {
								return new AbstractCursor[] {c};
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Nested"]!!, hierarchy) }
		val stored = "an SQLite cursor stored into an array of android.database"
		assertThat(e.message).contains(
			"  - param([[Landroid/database/AbstractCursor;Landroid/database/sqlite/SQLiteCursor;)V (line 7): $stored.AbstractCursor;",
		)
		// MULTIANEWARRAY, with nothing else in the method naming an Android cursor type
		assertThat(e.message).contains("  - fresh(Landroid/database/sqlite/SQLiteCursor;)V (line 11): $stored.AbstractCursor;")
		assertThat(e.message).contains("  - rows(Landroid/database/sqlite/SQLiteCursor;)V (line 17): $stored.AbstractWindowedCursor;")
		assertThat(e.message).contains(
			"  - threeDims([[[Landroid/database/CrossProcessCursor;Landroid/database/sqlite/SQLiteCursor;)V (line 20): " +
				"$stored.CrossProcessCursor;",
		)
		// an array initializer is an ANEWARRAY and an AASTORE
		assertThat(e.message).contains(
			"  - initializer(Landroid/database/sqlite/SQLiteCursor;)[Landroid/database/AbstractCursor; (line 23): $stored.AbstractCursor;",
		)
	}

	@Test
	fun `an SQLite cursor stored into a Cursor or Object array, or another value into an Android cursor array, passes`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.StoresFine",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class StoresFine {
							void cursors(Cursor[] a, SQLiteCursor c) {
								a[0] = c;
							}
							void objects(Object[] a, SQLiteCursor c) {
								a[0] = c;
							}
							void otherValues(AbstractCursor[] a, MatrixCursor m) {
								a[0] = m;
								a[1] = null;
							}
							void nestedCursors(Cursor[][] g, SQLiteCursor c) {
								g[0][0] = c;
							}
							void nestedRows(AbstractCursor[][] g, AbstractCursor[] row, MatrixCursor m) {
								g[0] = row;
								g[1][0] = m;
							}
						}
						""",
					),
				),
			)
		SqliteRewriter.rewrite(classes["p/StoresFine"]!!, hierarchy)
	}

	@Test
	fun `a store whose array is an Android cursor array on one path only is not checked`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.StoresMerged",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class StoresMerged {
							void merged(AbstractCursor[] a, Cursor[] k, SQLiteCursor c, boolean b) {
								Cursor[] t = b ? a : k;
								t[0] = c;
							}
						}
						""",
					),
				),
			)
		// a known limit: when b is true, the store throws ArrayStoreException at run time
		SqliteRewriter.rewrite(classes["p/StoresMerged"]!!, hierarchy)
	}

	@Test
	fun `a store into an Android cursor array that is null on the other path fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.NullOnOnePath",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class NullOnOnePath {
							void local(AbstractCursor[] p, SQLiteCursor c, boolean b) {
								AbstractCursor[] a = null;
								if (b) {
									a = p;
								}
								a[0] = c;
							}
							void stack(AbstractWindowedCursor[] p, SQLiteCursor c, boolean b) {
								(b ? p : null)[0] = c;
							}
						}
						""",
					),
				),
			)
		// when b is false the store throws NullPointerException; when it is true, ArrayStoreException
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/NullOnOnePath"]!!, hierarchy) }
		assertThat(e.message).contains(
			"  - local([Landroid/database/AbstractCursor;Landroid/database/sqlite/SQLiteCursor;Z)V (line 11): " +
				"an SQLite cursor stored into an array of android.database.AbstractCursor;",
		)
		assertThat(e.message).contains(
			"  - stack([Landroid/database/AbstractWindowedCursor;Landroid/database/sqlite/SQLiteCursor;Z)V (line 14): " +
				"an SQLite cursor stored into an array of android.database.AbstractWindowedCursor;",
		)
	}

	@Test
	fun `a store into a row of an Android cursor array that is null on the other path fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.RowOfNull",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class RowOfNull {
							void nullFirst(AbstractCursor[][] p, SQLiteCursor c, boolean b) {
								AbstractCursor[][] g = null;
								if (b) {
									g = p;
								}
								g[0][0] = c;
							}
							void nullAfter(AbstractCursor[][] p, SQLiteCursor c, boolean b) {
								AbstractCursor[][] g = p;
								if (b) {
									g = null;
								}
								g[0][0] = c;
							}
							void stack(AbstractWindowedCursor[][] p, SQLiteCursor c, boolean b) {
								(b ? p : null)[0][0] = c;
							}
						}
						""",
					),
				),
			)
		// on the null path the row load throws NullPointerException, so the row on the other path decides, whichever path
		// the analysis visits first
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/RowOfNull"]!!, hierarchy) }
		val stored = "an SQLite cursor stored into an array of android.database"
		assertThat(e.message).contains(
			"  - nullFirst([[Landroid/database/AbstractCursor;Landroid/database/sqlite/SQLiteCursor;Z)V (line 11): $stored.AbstractCursor;",
		)
		assertThat(e.message).contains(
			"  - nullAfter([[Landroid/database/AbstractCursor;Landroid/database/sqlite/SQLiteCursor;Z)V (line 18): $stored.AbstractCursor;",
		)
		assertThat(e.message).contains(
			"  - stack([[Landroid/database/AbstractWindowedCursor;Landroid/database/sqlite/SQLiteCursor;Z)V (line 21): " +
				"$stored.AbstractWindowedCursor;",
		)
	}

	@Test
	fun `a store whose value is an SQLite cursor on some paths only warns once per place and builds`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.SomePaths",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class SomePaths {
							Object nullGuard(SQLiteCursor c, AbstractCursor[] cache, MatrixCursor m, boolean useDb) {
								Object[] slot = null;
								Object result;
								if (useDb) {
									result = c;
								} else {
									slot = cache;
									result = m;
								}
								if (slot != null) {
									slot[0] = result;
								}
								return result;
							}
							void correlated(SQLiteCursor c, AbstractCursor[] a, MatrixCursor m, boolean b) {
								Object[] arr = a;
								Object v = m;
								if (b) {
									v = c;
								}
								if (!b) {
									arr[0] = v;
								}
							}
							void ternary(SQLiteCursor c, AbstractWindowedCursor[] a, MatrixCursor m, boolean b) {
								Object[] arr = a;
								arr[0] = b ? c : m;
							}
							void twice(SQLiteCursor c, CrossProcessCursor[] a, MatrixCursor m, boolean b) {
								Object[] arr = a;
								Object v = b ? c : m;
								arr[0] = v; arr[1] = v;
							}
							void loop(SQLiteCursor c, AbstractCursor[] a, MatrixCursor m, int n) {
								Object[] arr = a;
								Object v = null;
								for (int i = 0; i < n; i++) {
									if (v != null) {
										arr[i] = v;
									}
									if (i % 2 == 0) {
										v = c;
									} else {
										v = m;
									}
								}
							}
						}
						""",
					),
				),
			)
		val warnings = mutableListOf<String>()
		// no exception: nullGuard and correlated never throw, as the cursor's paths are not the array's
		SqliteRewriter.rewrite(classes["p/SomePaths"]!!, hierarchy, warn = warnings::add)
		val some =
			"is an SQLite cursor on some paths only; requery's SQLiteCursor is not one, so the store may throw " +
				"ArrayStoreException at run time when the value is an SQLite cursor"
		assertThat(warnings)
			.containsExactly(
				"p.SomePaths.nullGuard (line 16): the value stored into an array of android.database.AbstractCursor $some",
				"p.SomePaths.correlated (line 27): the value stored into an array of android.database.AbstractCursor $some",
				"p.SomePaths.ternary (line 32): the value stored into an array of android.database.AbstractWindowedCursor $some",
				// two stores on one line, logged once
				"p.SomePaths.twice (line 37): the value stored into an array of android.database.CrossProcessCursor $some",
				// v is null on the first pass and changes on the back edge, so the analysis must reach a fixed point
				"p.SomePaths.loop (line 44): the value stored into an array of android.database.AbstractCursor $some",
			).inOrder()
	}

	@Test
	fun `a store whose value is an SQLite cursor on every path where it is not null fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.EveryPath",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class EveryPath {
							void orNull(SQLiteCursor c, AbstractCursor[] a, boolean b) {
								Object[] arr = a;
								arr[0] = b ? c : null;
							}
							void either(SQLiteCursor c, SQLiteCursor d, AbstractCursor[] a, boolean b) {
								Object[] arr = a;
								arr[0] = b ? c : d;
							}
						}
						""",
					),
				),
			)
		val warnings = mutableListOf<String>()
		val e =
			assertThrows(SqliteRewriteException::class.java) {
				SqliteRewriter.rewrite(classes["p/EveryPath"]!!, hierarchy, warn = warnings::add)
			}
		// null is neutral: storing it cannot throw ArrayStoreException, so the cursor on the other path decides
		assertThat(e.message).contains(
			"  - orNull(Landroid/database/sqlite/SQLiteCursor;[Landroid/database/AbstractCursor;Z)V (line 8): " +
				"an SQLite cursor stored into an array of android.database.AbstractCursor;",
		)
		assertThat(e.message).contains(
			"  - either(Landroid/database/sqlite/SQLiteCursor;Landroid/database/sqlite/SQLiteCursor;[Landroid/database/AbstractCursor;Z)V " +
				"(line 12): an SQLite cursor stored into an array of android.database.AbstractCursor;",
		)
		// the stores are the only violations: through an Object[], neither ternary is typed as an Android cursor class
		assertThat(e.message).doesNotContain("without a cast")
		assertThat(warnings).isEmpty()
	}

	@Test
	fun `a store of an element loaded from an SQLite cursor array still fails the build when the other path is an SQLite cursor`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.LoadedElement",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class LoadedElement {
							void loaded(AbstractCursor[] a, SQLiteCursor c, SQLiteCursor[] cs, boolean b) {
								Object[] arr = a;
								arr[0] = b ? c : cs[0];
							}
						}
						""",
					),
				),
			)
		val warnings = mutableListOf<String>()
		val e =
			assertThrows(SqliteRewriteException::class.java) {
				SqliteRewriter.rewrite(classes["p/LoadedElement"]!!, hierarchy, warn = warnings::add)
			}
		// cs[0] is an SQLite cursor, so the value is one on every path, and the store throws ArrayStoreException when cs[0] is taken
		assertThat(e.message).contains("an SQLite cursor stored into an array of android.database.AbstractCursor;")
		assertThat(warnings).isEmpty()
	}

	@Test
	fun `a row of an SQLite cursor array used as an Android cursor type without a cast fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.LoadedRow",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class LoadedRow {
							AbstractCursor up(SQLiteCursor[] cs) {
								return cs[0];
							}
							int arg(SQLiteCursor[] cs) {
								return count(cs[0]);
							}
							static int count(AbstractCursor c) {
								return c.getCount();
							}
						}
						""",
					),
				),
			)
		val e =
			assertThrows(SqliteRewriteException::class.java) {
				SqliteRewriter.rewrite(classes["p/LoadedRow"]!!, hierarchy)
			}
		assertThat(e.message).contains("up([Landroid/database/sqlite/SQLiteCursor;)Landroid/database/AbstractCursor;")
		assertThat(e.message).contains("arg([Landroid/database/sqlite/SQLiteCursor;)I")
		assertThat(e.message).contains("without a cast")
	}

	@Test
	fun `an element of a row of an SQLite cursor 2D array used as an Android cursor type without a cast fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.LoadedGrid",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class LoadedGrid {
							AbstractCursor up(SQLiteCursor[][] g) {
								return g[0][0];
							}
						}
						""",
					),
				),
			)
		val e =
			assertThrows(SqliteRewriteException::class.java) {
				SqliteRewriter.rewrite(classes["p/LoadedGrid"]!!, hierarchy)
			}
		assertThat(e.message).contains("up([[Landroid/database/sqlite/SQLiteCursor;)Landroid/database/AbstractCursor;")
		assertThat(e.message).contains("without a cast")
	}

	@Test
	fun `an element loaded from an SQLite cursor 3D array used as an Android cursor type without a cast fails the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.LoadedCube",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class LoadedCube {
							AbstractCursor up(SQLiteCursor[][][] t) {
								return t[0][0][0];
							}
						}
						""",
					),
				),
			)
		// each row is followed as an array one dimension smaller, at any depth, not only for an SQLiteCursor[][]
		val e =
			assertThrows(SqliteRewriteException::class.java) {
				SqliteRewriter.rewrite(classes["p/LoadedCube"]!!, hierarchy)
			}
		assertThat(e.message).contains("up([[[Landroid/database/sqlite/SQLiteCursor;)Landroid/database/AbstractCursor;")
		assertThat(e.message).contains("without a cast")
	}

	// a regression guard: this passed before rows of an SQLiteCursor[][] were followed too, when the tag was true or false
	// and a merge already kept it; it checks that the tag, now an array type, is still kept for a one-dimensional array
	@Test
	fun `regression guard - a merged SQLite cursor array still counts, and null on one path does not hide it`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.MergedArray",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class MergedArray {
							AbstractCursor orNull(SQLiteCursor[] cs, boolean b) {
								SQLiteCursor[] m = b ? cs : null;
								return m[0];
							}
							AbstractCursor either(SQLiteCursor[] cs1, SQLiteCursor[] cs2, boolean b) {
								SQLiteCursor[] m = b ? cs1 : cs2;
								return m[0];
							}
						}
						""",
					),
				),
			)
		val e =
			assertThrows(SqliteRewriteException::class.java) {
				SqliteRewriter.rewrite(classes["p/MergedArray"]!!, hierarchy)
			}
		assertThat(e.message).contains("orNull([Landroid/database/sqlite/SQLiteCursor;Z)Landroid/database/AbstractCursor;")
		assertThat(e.message).contains("either([Landroid/database/sqlite/SQLiteCursor;[Landroid/database/sqlite/SQLiteCursor;Z)")
	}

	@Test
	fun `a store of an element of a merged SQLite cursor array and subclass array still fails the build, in one and two dimensions`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.MyCursor",
						"""
						package p;
						import android.database.sqlite.*;
						public class MyCursor extends SQLiteCursor {
							public MyCursor(SQLiteCursorDriver d, String t, SQLiteQuery q) { super(d, t, q); }
						}
						""",
					),
					src(
						"p.MixedArrays",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class MixedArrays {
							void flat(AbstractCursor[] a, SQLiteCursor[] cs, MyCursor[] mcs, boolean b) {
								Object[] arr = a;
								arr[0] = (b ? cs : mcs)[0];
							}
							void grid(AbstractCursor[] a, SQLiteCursor[][] g, MyCursor[][] mg, boolean b) {
								Object[] arr = a;
								arr[0] = (b ? g : mg)[0][0];
							}
						}
						""",
					),
				),
			)
		val withSubclass =
			ClassHierarchy { name ->
				if (name == "p/MyCursor") {
					listOf(A + "SQLiteCursor", "android/database/AbstractWindowedCursor", "java/lang/Object")
				} else {
					null
				}
			}
		val warnings = mutableListOf<String>()
		val e =
			assertThrows(SqliteRewriteException::class.java) {
				SqliteRewriter.rewrite(classes["p/MixedArrays"]!!, withSubclass, warn = warnings::add)
			}
		// the element is an SQLite cursor on every path, whichever of the two array types is taken, so these fail, not warn
		assertThat(e.message).contains("flat(")
		assertThat(e.message).contains("grid(")
		assertThat(e.message).contains("an SQLite cursor stored into an array of android.database.AbstractCursor;")
		assertThat(warnings).isEmpty()
	}

	@Test
	fun `an element of an SQLite cursor array merged with an Object array or a 2D one does not fail the build`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.UnfollowedMerges",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class UnfollowedMerges {
							void cursorsOrObjects(AbstractCursor[] a, SQLiteCursor[] cs, Object[] os, boolean b) {
								Object[] arr = a;
								arr[0] = (b ? cs : os)[0];
							}
							void objectsOrCursors(AbstractCursor[] a, SQLiteCursor[] cs, Object[] os, boolean b) {
								Object[] arr = a;
								arr[0] = (b ? os : cs)[0];
							}
							void cursorsOrGrid(AbstractCursor[] a, SQLiteCursor[] cs, SQLiteCursor[][] g, boolean b) {
								Object[] arr = a;
								arr[0] = (b ? cs : g)[0];
							}
							void gridOrCursors(AbstractCursor[] a, SQLiteCursor[] cs, SQLiteCursor[][] g, boolean b) {
								Object[] arr = a;
								arr[0] = (b ? g : cs)[0];
							}
						}
						""",
					),
				),
			)
		val warnings = mutableListOf<String>()
		// on one path the array is not an SQLite cursor array of the same dimension, so the merge drops the tag and the
		// element is not followed: no exception. Both orders, since a merge keeps the first merged value's tag, so only
		// objectsOrCursors and gridOrCursors fail the build if that check is lost
		SqliteRewriter.rewrite(classes["p/UnfollowedMerges"]!!, hierarchy, warn = warnings::add)
		// the analysis visits the SQLiteCursor[] path first in these two and has already seen its element as an SQLite
		// cursor; the element after the merge is not one, so the store's value is one on some paths only, which warns
		val some =
			"is an SQLite cursor on some paths only; requery's SQLiteCursor is not one, so the store may throw " +
				"ArrayStoreException at run time when the value is an SQLite cursor"
		assertThat(warnings)
			.containsExactly(
				"p.UnfollowedMerges.objectsOrCursors (line 12): the value stored into an array of android.database.AbstractCursor $some",
				"p.UnfollowedMerges.gridOrCursors (line 20): the value stored into an array of android.database.AbstractCursor $some",
			).inOrder()
	}

	@Test
	fun `an SQLite cursor array used as an Android cursor array is not checked, and would not verify`() {
		fun covariant(pkg: String) =
			src(
				"$pkg.Covariant",
				"""
				package $pkg;
				import android.database.*;
				import android.database.sqlite.*;
				public class Covariant {
					AbstractCursor[] up(SQLiteCursor[] s) {
						return s;
					}
				}
				""",
			)
		// a known limit: arrays are covariant, and an SQLiteCursor[] is not followed
		SqliteRewriter.rewrite(Compiler.compile(listOf(covariant("p")))["p/Covariant"]!!, hierarchy)
		// The failure mode: rewritten in a package the fail rule exempts, the same class does not verify
		val unverified = assertThrows(IllegalStateException::class.java) { transform(covariant("androidx.sqlite.db.framework")) }
		assertThat(unverified.message).contains("does not verify")
		assertThat(unverified.message).contains("androidx/sqlite/db/framework/Covariant")
	}

	@Test
	fun `an instanceof guard counts only when it covers every path to the cast`() {
		val classes =
			Compiler.compile(
				listOf(
					src(
						"p.Partly",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class Partly {
							Object or(SQLiteDatabase db, boolean b) {
								Cursor c = db.rawQuery("x", null);
								if (b || c instanceof AbstractCursor) {
									return (AbstractCursor) c;
								}
								return null;
							}
							Object beforeTheLoop(SQLiteDatabase db, int n) {
								Cursor c = db.rawQuery("x", null);
								for (int i = 0; i < n; i++) {
									if (!(c instanceof AbstractWindowedCursor)) {
										return null;
									}
									c = db.rawQuery("y", null);
								}
								return (AbstractWindowedCursor) c;
							}
							Object copiedBefore(SQLiteDatabase db) {
								Cursor c = db.rawQuery("x", null);
								Cursor alias = c;
								if (c instanceof AbstractCursor) {
									return (AbstractCursor) alias;
								}
								return null;
							}
						}
						""",
					),
					src(
						"p.Everywhere",
						"""
						package p;
						import android.database.*;
						import android.database.sqlite.*;
						public class Everywhere {
							Object andAfter(SQLiteDatabase db, boolean b) {
								Cursor c = db.rawQuery("x", null);
								if (c instanceof AbstractCursor && b) {
									return (AbstractCursor) c;
								}
								return null;
							}
							Object onBothBranches(SQLiteDatabase db, boolean b) {
								Cursor c = db.rawQuery("x", null);
								if (b) {
									if (!(c instanceof AbstractWindowedCursor)) return null;
								} else {
									if (!(c instanceof AbstractWindowedCursor)) return null;
								}
								Cursor copy = c;
								return (AbstractWindowedCursor) copy;
							}
						}
						""",
					),
				),
			)
		val e = assertThrows(SqliteRewriteException::class.java) { SqliteRewriter.rewrite(classes["p/Partly"]!!, hierarchy) }
		// b alone reaches the cast in or; the loop may run zero times, or end on the unchecked cursor
		assertThat(e.message).contains("  - or(")
		assertThat(e.message).contains("  - beforeTheLoop(")
		// the proof is on c's value from the check on; a copy taken before the check does not carry it
		assertThat(e.message).contains("  - copiedBefore(")
		SqliteRewriter.rewrite(classes["p/Everywhere"]!!, hierarchy)
	}

	@Test
	fun `a method ASM cannot analyse skips the cursor checks with a warning, without failing the build`() {
		val cn =
			ClassNode().apply {
				version = Opcodes.V11
				access = Opcodes.ACC_PUBLIC
				name = "p/Odd"
				superName = "java/lang/Object"
			}
		// returns an Android-only cursor type and casts to it, so both checks run; the POP underflows the stack
		cn.methods.add(
			MethodNode(Opcodes.ACC_STATIC, "odd", "()Landroid/database/AbstractCursor;", null, null).apply {
				instructions.add(InsnNode(Opcodes.POP))
				instructions.add(InsnNode(Opcodes.ACONST_NULL))
				instructions.add(TypeInsnNode(Opcodes.CHECKCAST, "android/database/AbstractCursor"))
				instructions.add(InsnNode(Opcodes.ARETURN))
				maxStack = 1
				maxLocals = 0
			},
		)
		val bytes = ClassWriter(0).also { cn.accept(it) }.toByteArray()
		val warnings = mutableListOf<String>()

		SqliteRewriter.rewrite(bytes, hierarchy, warn = { warnings += it })

		// both passes fail on the same instruction with the same message, which warnOnce logs once
		assertThat(warnings).hasSize(1)
		assertThat(warnings.single()).startsWith(
			"p.Odd.odd()Landroid/database/AbstractCursor;: the cursor checks were skipped, ASM could not analyse the method (",
		)
	}
}
