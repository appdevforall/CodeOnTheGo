package org.appdevforall.codeonthego.indexing.jvm

/** The symbol as SQLiteIndex returns it: the payload plus its key, source id and restored columns. */
internal fun JvmSymbol.storedRoundTrip(): JvmSymbol =
	JvmSymbolDescriptor.deserialize(
		JvmSymbolDescriptor.serialize(this),
		key,
		sourceId,
		JvmSymbolDescriptor.fieldValues(this).filterKeys { it in JvmSymbolDescriptor.restoredFields },
	)
