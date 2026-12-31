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

	/**
	 * An insert, update or delete adapter begins or has ended a call. One that throws does not say so: its next call does.
	 */
	public static void clear() {
		State s = state();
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

		Object upsertItems;
		Object upsertItem;
		int upserted;
	}
}
