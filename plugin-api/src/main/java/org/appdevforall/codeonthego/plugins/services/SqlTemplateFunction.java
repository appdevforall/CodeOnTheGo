package org.appdevforall.codeonthego.plugins.services;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.List;

/**
 * A function a SQL template calls, such as {@code row_count(db, "users")}, passed to {@link SqlTemplateService#render}. It runs only when the template calls it, on the render's thread, once per call.
 */
@FunctionalInterface
public interface SqlTemplateFunction {

	/**
	 * Runs the function.
	 *
	 * @param args
	 *            the arguments in the order the template wrote them, as Pebble evaluated them (never null; empty when there are none). A literal in the template is a {@link Long}, a {@link Double}, a {@link String} or a {@link Boolean}, or null. A value that comes from a variable or another function keeps the type the caller gave it, so a number can be any {@link Number} (an {@link Integer} or a {@link java.math.BigDecimal}, say) and a {@link RoomSchema} stays a {@link RoomSchema}. A {@link java.util.Map} or {@link List} arrives as a read-only view, not the caller's own object, and its entries follow these same rules. The arguments, and any lazy values in them, are valid only during this call, on the render's thread: copy what you need instead of keeping them, and copy a map or list before passing it to another thread or to another render (a nested {@link SqlTemplateService#render} reads its variables on a thread of its own, so it fails). Reading a value held in a map or list
	 *            argument (an entry's value, a list element, or the value of a key the map holds) after the render ends, or on another thread, throws {@link IllegalStateException} and calls no supplier; its size, its keys, {@code containsKey} and a key it does not hold (null) still answer
	 * @return a value of the kinds {@link SqlTemplateService#render} accepts for a variable: null, a {@link String}, a {@link Number}, a {@link Boolean}, a {@link RoomSchema} (the template sees it as it is), a {@link java.util.Map}, a {@link List} or other {@link Iterable} (copied to a list, which the template sees), or a {@link java.util.function.Supplier} of one of these (read once, as a variable's is)
	 * @throws Exception
	 *             to stop the render: {@link SqlTemplateService#render} then throws {@link SqlTemplateException} with this function's name and the exception's message. Stop when the thread is interrupted: the render's time limit interrupts it
	 */
	@Nullable
	Object call(@NonNull List<Object> args) throws Exception;
}
