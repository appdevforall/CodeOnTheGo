package org.appdevforall.codeonthego.indexing

/**
 * How a [SQLiteIndex] writes: the size of its transactions, how far a source's scan may run ahead
 * of the writer, and the settings of the connection that writes.
 *
 * The defaults change none of the connection's settings, apart from secure delete, which every
 * [SQLiteIndex] turns off whatever its settings. [BULK] is for an index filled by long
 * passes over many sources, such as the JVM symbol indexes.
 *
 * @param batchSize Rows per insert transaction. The index's lock is held for a whole transaction,
 *   so a larger batch commits less often but keeps queries waiting longer while it writes.
 * @param readAhead Entries a source's scan may produce ahead of the writer, so scanning continues
 *   while the writer waits for the lock or commits. 0 turns it off. When on, it must be at least
 *   [batchSize], so that the scan can produce the whole next batch while the writer writes this one.
 * @param walAutocheckpointPages `PRAGMA wal_autocheckpoint`: write-ahead log pages a commit may
 *   leave before SQLite checkpoints them into the database. `null` keeps the connection's own value:
 *   requery's `SQLiteConnection` sets 1000 (`SQLiteGlobal.getWALAutoCheckpoint`), where Android's
 *   `SQLiteDatabase` set 100 on the Galaxy J7.
 * @param cacheSizeKiB `PRAGMA cache_size`, in KiB, of the connection that writes. `null` keeps the
 *   connection's own value.
 * @param writeAheadLog Whether the database uses a write-ahead log, which lets queries read while a
 *   transaction writes. Without it there is one connection, which reads and writes in turn.
 * @param durable Whether a commit survives a crash or power loss. When false, the connection keeps its
 *   rollback journal in memory and never waits for the disk to sync (`journal_mode = MEMORY`,
 *   `synchronous = OFF`): a rollback still works, but a crash may corrupt the file. Only for a database
 *   that is thrown away unless it is completed, such as the one [BUILD] writes. Requires no
 *   [writeAheadLog].
 * @param deferTableIndexes Whether opening the index leaves out the table's secondary indexes, for a
 *   caller that inserts rows first and then calls
 *   [SQLiteIndex.createTableIndexes][org.appdevforall.codeonthego.indexing.SQLiteIndex.createTableIndexes].
 */
data class IndexWriteSettings(
	val batchSize: Int = DEFAULT_BATCH_SIZE,
	val readAhead: Int = 0,
	val walAutocheckpointPages: Int? = null,
	val cacheSizeKiB: Int? = null,
	val writeAheadLog: Boolean = true,
	val durable: Boolean = true,
	val deferTableIndexes: Boolean = false,
) {
	init {
		require(batchSize > 0) { "batchSize must be positive: $batchSize" }
		require(readAhead == 0 || readAhead >= batchSize) {
			"readAhead must be 0 or at least batchSize ($batchSize): $readAhead"
		}
		require(walAutocheckpointPages == null || walAutocheckpointPages > 0) {
			"walAutocheckpointPages must be positive: $walAutocheckpointPages"
		}
		require(cacheSizeKiB == null || cacheSizeKiB > 0) { "cacheSizeKiB must be positive: $cacheSizeKiB" }
		require(durable || !writeAheadLog) { "A database that is not durable keeps its journal in memory, without a write-ahead log" }
	}

	companion object {
		const val DEFAULT_BATCH_SIZE = 500

		/**
		 * Settings for an index filled in bulk, measured on a Galaxy J7 with Android's SQLite 3.22 and the
		 * format 5 schema (ADFA-7436 comments 41956 and 41961): with the compiled insert, they took a full
		 * re-index from about 166 s to about 135 s.
		 *
		 * - A checkpoint every 10,000 pages, instead of the 100 Android's SQLite uses or the 1,000 of
		 *   requery's, halves the time spent committing. The log grows to about 40 MB before a checkpoint;
		 *   [SQLiteIndex.optimize] truncates it after each pass.
		 * - Reading 1,000 entries ahead overlaps a source's scan with the writer. Each source being
		 *   indexed can hold that many entries in memory; BackgroundIndexer limits how many index at
		 *   once. The memory cost has not been measured.
		 * - 8,000 KiB of cache is what the J7's own SQLite gives a connection (2,000 pages of 4 KiB);
		 *   it is set so that an engine with a smaller default, such as requery's 2 MiB, writes as the
		 *   J7's did. Other Android versions' defaults have not been measured, so there it may be more
		 *   cache than the connection would otherwise have.
		 *
		 * The batch size stays at [DEFAULT_BATCH_SIZE], which bounds how long a query waits for a batch.
		 */
		val BULK =
			IndexWriteSettings(
				readAhead = 1000,
				walAutocheckpointPages = 10_000,
				cacheSizeKiB = 8000,
			)

		/**
		 * Settings for building a new database that nothing reads until it is complete, such as the JVM
		 * symbol index CoGo builds from its prebuilt libraries while it installs its assets (ADFA-7441):
		 * each transaction is as large as the caller makes it, commits neither journal to disk nor wait
		 * for it, and the table's indexes are created once the rows are in. The caller deletes the file
		 * if the build does not finish.
		 */
		val BUILD =
			IndexWriteSettings(
				batchSize = Int.MAX_VALUE,
				cacheSizeKiB = 8000,
				writeAheadLog = false,
				durable = false,
				deferTableIndexes = true,
			)
	}
}
