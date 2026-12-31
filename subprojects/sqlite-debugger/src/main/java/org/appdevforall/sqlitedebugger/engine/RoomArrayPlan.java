package org.appdevforall.sqlitedebugger.engine;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The rows that Room stores in place of the items left of an array the user edited (ADFA-7872). All of them are stored when Room stores the item at which the edit was made; for the later items Room is only given their results.
 */
final class RoomArrayPlan {
	/** The statement's own type gives the functions, as Room's versions have two. */
	static Object statement(final Object statement, final Class<?> type, final Object connection, final String result) {
		return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, new InvocationHandler() {
			@Override
			public Object invoke(Object proxy, Method execute, Object[] args) throws Throwable {
				RoomArrays.State s = RoomArrays.state();
				Object outer = s.running;
				try {
					return store(s, statement, type, execute, connection, result);
				} catch (InvocationTargetException e) {
					// Room stops at the first item that fails.
					if (s.plan != null && s.plan.statement == statement) {
						s.plan = null;
					}
					throw e.getCause();
				} finally {
					s.running = outer;
				}
			}
		});
	}

	private static void bind(Object statement, Class<?> type, List<?> values) throws Exception {
		for (int i = 0; i < values.size(); i++) {
			Object value = values.get(i);
			if (value == null) {
				type.getMethod("bindNull", int.class).invoke(statement, i + 1);
			} else if (value instanceof Long) {
				type.getMethod("bindLong", int.class, long.class).invoke(statement, i + 1, value);
			} else if (value instanceof Double) {
				type.getMethod("bindDouble", int.class, double.class).invoke(statement, i + 1, value);
			} else if (value instanceof byte[]) {
				type.getMethod("bindBlob", int.class, byte[].class).invoke(statement, i + 1, value);
			} else {
				type.getMethod(isStepped(type) ? "bindText" : "bindString", int.class, String.class).invoke(statement, i + 1, value);
			}
		}
	}

	/** Since Room 2.7: a statement has step and reset, and gives no number. */
	private static boolean isStepped(Class<?> type) {
		return type.getName().equals("androidx.sqlite.SQLiteStatement");
	}

	private static Object store(RoomArrays.State s, Object statement, Class<?> type, Method execute, Object connection, String result) throws Exception {
		s.result = null;
		RoomArrayPlan plan = s.plan;
		if (plan != null && plan.statement == statement) {
			return plan.covered.contains(plan.item) ? plan.next(s, execute) : plan.storeOther(statement, execute);
		}
		s.running = statement;
		while (true) {
			Object number = null;
			boolean ran = true;
			try {
				number = execute.invoke(statement);
			} catch (InvocationTargetException e) {
				if (!(e.getCause() instanceof Skipped)) {
					throw e;
				}
				ran = false;
			}
			plan = s.plan;
			if (plan == null || plan.statement != statement) {
				return number;
			}
			if (isStepped(type)) {
				type.getMethod("reset").invoke(statement);
			}
			if (ran) {
				if (result != null) {
					Class<?> util = Class.forName("androidx.room.util.SQLiteConnectionUtil", true, type.getClassLoader());
					number = util.getMethod(result, Class.forName("androidx.sqlite.SQLiteConnection", false, type.getClassLoader())).invoke(null, connection);
				}
				plan.results.put(plan.rows.get(plan.position).item, number);
				plan.position++;
			}
			if (plan.position >= plan.rows.size()) {
				return plan.next(s, execute);
			}
			bind(statement, type, plan.rows.get(plan.position).values);
		}
	}

	final Object adapter;

	/** Room's: a SupportSQLiteStatement, or since 2.7 an androidx.sqlite.SQLiteStatement. */
	final Object statement;

	/** The items that {@link #rows} stands for, as in {@link Row#item}. The others are stored as without a plan. */
	private final Set<Integer> covered;

	/** The item Room stores now. */
	private int item;

	/** Where in {@link #view} the first of {@link #rows} is; the others follow. */
	final int place;

	/** From the item at which the first edit was made. */
	final List<Row> rows = new ArrayList<>();

	/** Of {@link #rows}: the one that runs now. */
	int position;

	/** What {@link RoomArrayReader} shows. */
	Object view;
	private final Map<Integer, Object> results = new HashMap<>();

	RoomArrayPlan(Object adapter, Object statement, int item, int place, Set<Integer> covered) {
		this.adapter = adapter;
		this.statement = statement;
		this.item = item;
		this.place = place;
		this.covered = covered;
	}

	/** Gives Room the result of its present item: for one the user deleted, that no row was inserted or changed. */
	private Object next(RoomArrays.State s, Method execute) {
		Object number = results.get(item++);
		s.result = number instanceof Number ? (Number) number : -1;
		Class<?> type = execute.getReturnType();
		if (type == boolean.class) {
			return false;
		}
		if (type == long.class) {
			return number == null ? -1L : number;
		}
		return number == null ? 0 : number;
	}

	private Object storeOther(Object statement, Method execute) throws Exception {
		item++;
		return execute.invoke(statement);
	}

	static final class Row {
		final List<?> values;

		/** Which of the app's items, from 1 and without the null ones; 0 for a row the user added. */
		final int item;

		Row(List<?> values, int item) {
			this.values = values;
			this.item = item;
		}
	}

	/** In place of running a statement for which no row is left. */
	static final class Skipped extends RuntimeException {
		private static final long serialVersionUID = 1L;

		Skipped() {
			super("no item is left", null, false, false);
		}
	}
}
