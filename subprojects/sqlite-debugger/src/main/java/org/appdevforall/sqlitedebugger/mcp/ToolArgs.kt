package org.appdevforall.sqlitedebugger.mcp

import org.json.JSONObject

internal fun prop(
	type: String,
	description: String,
) = JSONObject().put("type", type).put("description", description)

internal fun booleanArg(
	args: JSONObject,
	name: String,
): Boolean =
	when (val v = args.opt(name)) {
		null, JSONObject.NULL -> false
		is Boolean -> v
		else -> throw McpToolError("$name must be true or false.")
	}

internal fun stringArg(
	args: JSONObject,
	name: String,
): String {
	val v = args.opt(name)
	if (v !is String || v.isEmpty()) throw McpToolError("$name is required and must be a non-empty string.")
	return v
}

internal fun intArg(
	args: JSONObject,
	name: String,
	default: Long,
	min: Long,
	max: Long,
): Long {
	val v = args.opt(name)
	if (v == null || v == JSONObject.NULL) return default
	val n = v as? Number ?: throw McpToolError("$name must be an integer.")
	// org.json parses a decimal as BigDecimal, not Double
	if (n !is Int && n !is Long && n !is Short && n !is Byte) {
		val d = n.toDouble()
		if (d != Math.floor(d) || d.isInfinite() || Math.abs(d) >= 9.2e18) throw McpToolError("$name must be an integer.")
	}
	val l = n.toLong()
	val upper = if (max == Long.MAX_VALUE) "2^63-1" else max.toString()
	if (l < min || l > max) throw McpToolError("$name must be between $min and $upper.")
	return l
}
