package org.appdevforall.sqlitedebugger.engine;

/**
 * The array that Room is storing on this thread. Android has no statement for many rows: Room runs one for each item. Code on the Go's Gradle plugin (RoomArrayRewriter) makes Room's adapters call this class, by name. Java, because the plugin's tests compile it.
 */
public final class RoomArrays {
	private static final ThreadLocal<State> STATE = new ThreadLocal<State>() {
		@Override
		protected State initialValue() {
			return new State();
		}
	};

	/** Whether a breakpoint can stop a statement. */
	static volatile boolean armed;

	/** The adapter is about to bind item, one of items, or a single one if that is null. */
	public static void binding(Object item, Object adapter, Object items) {
		State s = state();
		s.adapter = adapter;
		s.item = item;
		if (items != null) {
			s.items = items;
			s.bound++;
		} else if (item != null && item == s.upsertItem) {
			s.items = s.upsertItems;
			s.bound = s.upserted;
		}
	}

	/** Has Room return, for the item it has just stored, its number of changed rows, and not that of a row the user added. */
	public static int changes(int real) {
		Number result = state().result;
		return result == null ? real : Math.max(0, result.intValue());
	}

	/**
	 * An insert, update or delete adapter begins or has ended a call. One that throws does not say so: its next call does.
	 */
	public static void clear(Object adapter) {
		State s = state();
		// A type converter can use another adapter in the middle of a call.
		if (s.plan != null && s.plan.adapter == adapter) {
			s.plan = null;
		}
		s.result = null;
		s.adapter = null;
		s.items = null;
		s.item = null;
		s.bound = 0;
	}

	/** As clear, of an upsert adapter, which calls an insert adapter for each item and then perhaps an update adapter. */
	public static void clearUpsert() {
		State s = state();
		s.upsertItems = null;
		s.upsertItem = null;
		s.upserted = 0;
	}

	/** As changes, for the new row's ID. */
	public static long rowId(long real) {
		Number result = state().result;
		return result == null ? real : result.longValue();
	}

	/**
	 * What Room is to execute for an item of an array in place of statement, a type: itself, or with breakpoints, one that also stores what the user makes of the array.
	 *
	 * @param result
	 *            Room's function that asks connection for the number which the array's method returns, or null.
	 */
	public static Object statement(Object statement, Class<?> type, Object connection, String result) {
		State s = state();
		s.result = null;
		return armed || s.plan != null ? RoomArrayPlan.statement(statement, type, connection, result) : statement;
	}

	/** As binding, of an upsert adapter before it inserts an item. */
	public static void upserting(Object item, Object items) {
		State s = state();
		s.upsertItems = items;
		s.upsertItem = item;
		// The insert adapter skips a null one.
		if (item != null) {
			s.upserted++;
		}
	}

	static State state() {
		return STATE.get();
	}

	private RoomArrays() {}

	static final class State {
		Object adapter;

		/** An Object[] or an Iterable; null for a single item. */
		Object items;
		Object item;

		/** How many of the items have been bound, which leaves out the null ones. */
		int bound;

		/** Room's statement while it stores an item whose array can be edited. */
		Object running;
		RoomArrayPlan plan;

		/** Of the item that Room has just stored, if there is a plan for it. */
		Number result;

		Object upsertItems;
		Object upsertItem;
		int upserted;
	}
}
