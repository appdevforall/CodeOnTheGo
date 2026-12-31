package org.appdevforall.sqlitedebugger.engine;

import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentValues;
import android.content.OperationApplicationException;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The arrays that content providers of the app are storing on this thread: those of bulkInsert and applyBatch. Code on the Go's Gradle plugin (ContentArrayRewriter) makes the providers call this class, by name. Java, because the plugin's tests compile it.
 */
public final class ContentArrays {
	private static final ThreadLocal<Call> CALL = new ThreadLocal<>();

	/** In place of operation's own apply. */
	public static ContentProviderResult apply(ContentProviderOperation operation, ContentProvider provider, ContentProviderResult[] results, int count) throws OperationApplicationException {
		Call call = CALL.get();
		if (call != null && call.operations != null) {
			int index = call.indexOf(call.operations, operation, count);
			if (index >= 0) {
				call.index = index;
				Map<String, Object> edits = call.edits.get(index);
				if (edits != null) {
					return operation.apply(new EditingProvider(provider, edits), results, count);
				}
			}
		}
		return operation.apply(provider, results, count);
	}

	/** In place of Android's own applyBatch, which does the same. */
	public static ContentProviderResult[] applyAll(ContentProvider provider, ArrayList<ContentProviderOperation> operations) throws OperationApplicationException {
		applying(operations);
		try {
			ContentProviderResult[] results = new ContentProviderResult[operations.size()];
			for (int i = 0; i < results.length; i++) {
				results[i] = apply(operations.get(i), provider, results, i);
			}
			return results;
		} finally {
			leave();
		}
	}

	/** A provider's applyBatch begins. It ends with leave. */
	public static void applying(ArrayList<ContentProviderOperation> operations) {
		Call call = new Call(CALL.get());
		if (RoomArrays.armed && operations != null) {
			call.operations = operations.toArray();
		}
		CALL.set(call);
	}

	/** In place of Android's own bulkInsert, which does the same without the edits. */
	public static int insertAll(ContentProvider provider, Uri uri, ContentValues[] values) {
		Call call = CALL.get();
		boolean begins = call == null || call.items == null || call.values != values;
		if (begins) {
			values = inserting(values);
			call = CALL.get();
		}
		try {
			if (call.items == null) {
				for (ContentValues item : values) {
					provider.insert(uri, item);
				}
				return values.length;
			}
			call.ownLoop = true;
			int count = 0;
			for (call.index = 0; call.index < call.items.size(); call.index++) {
				Item item = call.items.get(call.index);
				provider.insert(uri, item.values);
				if (item.number != 0) {
					count++;
				}
			}
			return count;
		} finally {
			if (begins) {
				leave();
			}
		}
	}

	/** A provider's bulkInsert begins. It ends with leave. Returns the array to store, whose items an edit can change without changing the caller's. */
	public static ContentValues[] inserting(ContentValues[] values) {
		Call call = new Call(CALL.get());
		if (RoomArrays.armed && values != null) {
			call.values = new ContentValues[values.length];
			call.items = new ArrayList<>(values.length);
			for (int i = 0; i < values.length; i++) {
				call.values[i] = values[i] == null ? null : new ContentValues(values[i]);
				call.items.add(new Item(call.values[i], i + 1));
			}
			values = call.values;
		}
		CALL.set(call);
		return values;
	}

	public static void leave() {
		Call call = CALL.get();
		if (call == null || call.outer == null) {
			CALL.remove();
		} else {
			CALL.set(call.outer);
		}
	}

	/** The provider has taken item out of an array, which can be any other one too. */
	public static void loaded(Object item) {
		Call call = CALL.get();
		if (call == null || call.values == null || call.ownLoop || !(item instanceof ContentValues)) {
			return;
		}
		int index = call.indexOf(call.values, item, call.index + 1);
		if (index >= 0) {
			call.index = index;
		}
	}

	static Call current() {
		return CALL.get();
	}

	/** Of a value as SQLite has them. */
	static void put(ContentValues values, String key, Object value) {
		if (value == null) {
			values.putNull(key);
		} else if (value instanceof Long) {
			values.put(key, (Long) value);
		} else if (value instanceof Double) {
			values.put(key, (Double) value);
		} else if (value instanceof byte[]) {
			values.put(key, (byte[]) value);
		} else {
			values.put(key, value.toString());
		}
	}

	private ContentArrays() {}

	static final class Call {
		final Call outer;

		/** Of bulkInsert: what the provider was given in place of the caller's array; null without breakpoints. */
		ContentValues[] values;

		/** In the order they are stored. In the provider's own loop, the values of each are those at its place in {@link #values}. */
		List<Item> items;

		/** {@link #insertAll} stores the items, so that there can be more or fewer. */
		boolean ownLoop;

		/** Of applyBatch: ContentProviderOperations; null without breakpoints. */
		Object[] operations;

		/** Of applyBatch: by the place of the operation, the values to use in place of its own. */
		final Map<Integer, Map<String, Object>> edits = new HashMap<>();

		/** The item stored now, or last; -1 if that is not known. */
		int index = -1;
		boolean edited;

		Call(Call outer) {
			this.outer = outer;
		}

		/** Looks at guess first, as an item can be there more than once. */
		int indexOf(Object[] array, Object item, int guess) {
			if (guess >= 0 && guess < array.length && array[guess] == item) {
				return guess;
			}
			for (int i = 0; i < array.length; i++) {
				if (array[i] == item) {
					return i;
				}
			}
			return -1;
		}
	}

	static final class Item {
		/** Null if the app's is. */
		final ContentValues values;

		/** Which of the app's items, from 1; 0 for one the user added. */
		final int number;

		Item(ContentValues values, int number) {
			this.values = values;
			this.number = number;
		}
	}

	/** Passes on what an operation asks of a provider, with other values. An operation only inserts, updates, deletes or queries, and its values cannot change. */
	private static final class EditingProvider extends ContentProvider {
		private final ContentProvider provider;
		private final Map<String, Object> edits;

		EditingProvider(ContentProvider provider, Map<String, Object> edits) {
			this.provider = provider;
			this.edits = edits;
		}

		@Override
		public int delete(Uri uri, String selection, String[] selectionArgs) {
			return provider.delete(uri, selection, selectionArgs);
		}

		@Override
		public String getType(Uri uri) {
			return provider.getType(uri);
		}

		@Override
		public Uri insert(Uri uri, ContentValues values) {
			return provider.insert(uri, edited(values));
		}

		/** Since Android 11, as below. */
		@Override
		public Uri insert(Uri uri, ContentValues values, Bundle extras) {
			return provider.insert(uri, edited(values), extras);
		}

		@Override
		public boolean onCreate() {
			return true;
		}

		@Override
		public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
			return provider.query(uri, projection, selection, selectionArgs, sortOrder);
		}

		@Override
		public int update(Uri uri, ContentValues values, Bundle extras) {
			return provider.update(uri, edited(values), extras);
		}

		@Override
		public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
			return provider.update(uri, edited(values), selection, selectionArgs);
		}

		private ContentValues edited(ContentValues values) {
			ContentValues edited = values == null ? new ContentValues() : new ContentValues(values);
			for (Map.Entry<String, Object> edit : edits.entrySet()) {
				put(edited, edit.getKey(), edit.getValue());
			}
			return edited;
		}
	}
}
