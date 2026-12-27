package org.appdevforall.codeonthego.plugins.services;

import androidx.annotation.NonNull;
import java.util.List;
import java.util.Map;

/**
 * Renders the open project's SQL templates, for the SQLite debugger's {@code .read}: a plugin such as an MCP client passes the template's path, the variables it fetched from the app ({@code get_template_variables}) and the functions that read the app's data, and gets back the SQL. Rendering happens here because Code on the Go already has Pebble; the apps it builds do not.
 *
 * <p>
 * Templates are Pebble files in the project, such as {@code sqlite/report.sql.peb}, with the engine and settings of Code on the Go's project templates: the delimiters {@code ${{ }}}, {@code ${% %}} and {@code ${# #}}, strict variables (an unknown variable is an error) and Pebble's newline trimming (a closing <code>&#125;&#125;</code>, <code>%&#125;</code> or <code>#&#125;</code> eats the line break after it). One difference: autoescaping is off, as SQL is not HTML. A template quotes what it splices in with two filters: {@code sql_ident} writes an identifier in double quotes, doubling any inside, and {@code sql_literal} writes a literal (a string in single quotes, doubling any inside; a number as is, a negative one in parentheses so that {@code 1-x} cannot become a comment, and an integer written as bare digits past SQLite's 64-bit range (a {@link java.math.BigInteger}, or a {@link java.math.BigDecimal} with no fraction or exponent) fails the render, as SQLite would round it; a
 * {@link Double} or a {@link java.math.BigDecimal} with a fraction or exponent is written as a REAL, so it can round as 0.1 does; a boolean as 1 or 0; null as NULL). A value the user supplies should not be spliced at all: write a parameter such as {@code :id} into the SQL and bind the value when running it.
 *
 * <p>
 * Every render also gets {@code project} ({@code name} and {@code path}, the project root) and {@code render_time} (ISO 8601, UTC). Caller variables may not use those names.
 *
 * <p>
 * The host registers this service for every plugin; a call needs the {@link org.appdevforall.codeonthego.plugins.PluginPermission#DEBUGGER_ENDPOINTS} permission and throws {@link SecurityException} without it. The service outlives a disable, so it is closed instead: after the plugin is disabled or unloaded every call throws {@link java.util.concurrent.CancellationException} until the plugin is enabled again. Calls read the project's files, so call from a background thread: on the main thread they throw {@link IllegalStateException}.
 */
public interface SqlTemplateService {

	/**
	 * Contract revision, bumped whenever a member is added here. It marks the revision and does not negotiate one; see {@link ToolSourceRegistry#CONTRACT_VERSION}.
	 */
	int CONTRACT_VERSION = 1;

	/** The longest time limit {@link #render} accepts, in milliseconds. */
	long MAX_TIMEOUT_MILLIS = 120_000L;

	/**
	 * Gets Room's exported schemas in the open project: every {@code <class>/<version>.json} file with {@code database.version} and {@code database.identityHash}, outside build output, {@code node_modules} and hidden folders; a folder name must be a Java class name (Unicode letters allowed); folders more than 12 levels below the project root are not searched. Room writes them only when {@code exportSchema} is on, so the list can be empty. The file for version N records the schema at version N; it does not mean a migration from N exists.
	 *
	 * @return the schemas, ordered by file name: the folder (the class name), then the version in the file name (not {@code database.version}), then the path; at most 2,000 (the first in that order; the host logs a warning when it stops there, or when it has read 4,000 candidate files or kept 32 Mi characters of schema files; past 50,000 candidate files the set is cut in walk order, then sorted, so the cut is not in this order), in a list the caller cannot modify (never null; empty when no project is open). A file Room did not write (a {@code database.version} that is not an int, say), cannot be read or cannot be parsed is skipped, as is one whose {@code entities} or {@code views} nest more than 64 levels below those arrays (the other fields are not checked for depth)
	 * @throws SecurityException
	 *             if the plugin lacks the {@code debugger.endpoints} permission
	 * @throws IllegalStateException
	 *             if called on the main thread
	 * @throws java.util.concurrent.CancellationException
	 *             if the plugin has been disabled or unloaded, until it is enabled again; also when a call already running finds it so at its end
	 * @throws InterruptedException
	 *             if the calling thread is interrupted while the project is read
	 */
	@NonNull
	List<RoomSchema> getRoomSchemas() throws InterruptedException;

	/**
	 * Lists the SQL templates in the open project: the files whose names end in {@code .sql.peb}, outside build output, {@code node_modules} and hidden folders; folders more than 12 levels below the project root are not searched.
	 *
	 * @return their paths relative to the project root, with {@code /} separators, sorted, at most 2,000 (the first in that order; the host logs a warning when it stops there; past 50,000 candidate files the set is cut in walk order, then sorted, so the cut is not in this order), in a list the caller cannot modify (never null; empty when no project is open)
	 * @throws SecurityException
	 *             if the plugin lacks the {@code debugger.endpoints} permission
	 * @throws IllegalStateException
	 *             if called on the main thread
	 * @throws java.util.concurrent.CancellationException
	 *             if the plugin has been disabled or unloaded, until it is enabled again; also when a call already running finds it so at its end
	 * @throws InterruptedException
	 *             if the calling thread is interrupted while the project is read
	 */
	@NonNull
	List<String> listTemplates() throws InterruptedException;

	/**
	 * Renders a template of the open project.
	 *
	 * <p>
	 * A variable's value is null, a {@link String}, a {@link Number}, a {@link Boolean}, a {@link Map} with {@link String} keys, a {@link List} or other {@link Iterable}, a {@link RoomSchema}, or a {@link java.util.function.Supplier} of one of these. A supplier is lazy: it is called the first time the template reads the value, at most once, and not at all when the template does not; maps and lists may hold suppliers too. A supplier is called only on the render's thread while the render runs: a function that reads a value held in a map or list argument after the render ends, or on another thread (including a nested render it passes the argument to), gets an {@link IllegalStateException}; copy the argument first (see {@link SqlTemplateFunction#call}). A function, such as {@code row_count(db, table)}, is called each time the template calls it, with its arguments, which are passed by position: a named argument such as {@code f(a=1)} fails the render. A supplier that a function returns is
	 * read once, as a variable's is.
	 *
	 * <p>
	 * Maps and lists are copied before the template reads them, each {@link Iterable} walked once, on the render's thread and within its time limit; a map or list that holds itself, nests more than 64 levels deep, or holds more than 1,000,000 entries in all is refused (an {@link IllegalArgumentException} for a variable, a {@link SqlTemplateException} for a function's or supplier's value). The copy costs memory while the render runs: about three times the caller's structure or more (the original, the copy, and a wrapper for each entry as the template reads it), and a map or list that appears in several places is copied once for each place. So is an {@link Iterable}: one that appears in several places is walked once for each, so an Iterable that can be walked only once (a stream's) must appear once, or be passed as separate instances.
	 *
	 * <p>
	 * Pebble's {@code range} is limited here to 100,000 values: a larger one fails the render, as building it could exhaust the app's memory. So is a string a template builds with {@code ~}, {@code +}, {@code set}, {@code replace} or {@code join} past 4 MiB (4,194,304 characters, the most a render may write), or a list or map past 1,000,000 entries: the render fails, with a message naming the operation and the limit. A template reads a value's properties ({@code schema.entities}, {@code entry.key}, {@code list.size}) but calls no other method, and none with arguments: {@code l.addAll(l)} fails the render. These limits do not make a render safe: a template can still run the app out of memory by chaining filters in one expression (nothing is checked between them, so a filter such as {@code base64encode} or {@code urlencode} repeated many times on a long string can exhaust the heap), by nesting a list in itself through literals and then printing or joining it, or by a filter that grows
	 * its input before the next check. Render only templates you trust. A {@code for} loop's every pass, a macro call and an include check for a stopped render.
	 *
	 * <p>
	 * The render runs on a thread of its own, with one time limit for the whole render, functions included. The limit starts once the template file is read and the engine is built, so it bounds the render, not the whole call. When it passes, that thread is interrupted (a function in progress should stop) and this throws. The template's own loops, macros and includes stop at once, but a function that ignores the interrupt keeps running on that thread after this throws, and whatever it does goes on; a function should check for the interrupt, or be short.
	 *
	 * @param templatePath
	 *            the template, relative to the project root (as {@link #listTemplates} gives it); its name must end in {@code .peb}, it must have no NUL character, and it must be inside the project once links are resolved; the file must be a regular file of at most 8 MiB
	 * @param variables
	 *            the variables, by name (not {@code project} or {@code render_time})
	 * @param functions
	 *            the functions, by name: ASCII letters, digits and {@code _}, not starting with a digit, and not a Pebble built-in function or the name of a filter this engine adds ({@code sql_ident}, {@code sql_literal}, {@code replace}, {@code join}, {@code split}), and not one of Pebble's literals ({@code true}, {@code TRUE}, {@code false}, {@code FALSE}, {@code null}, {@code NULL}, {@code none}, {@code NONE}) or word operators ({@code and}, {@code or}, {@code not}, {@code is}, {@code contains}, {@code equals}; these exact spellings), which a template could never call
	 * @param timeoutMillis
	 *            the time limit, from 1 to {@link #MAX_TIMEOUT_MILLIS}
	 * @return the SQL, at most 4 Mi characters
	 * @throws SqlTemplateException
	 *             if the template cannot be read (it is not a regular file, such as a FIFO, or is larger than 8 MiB) or rendered, a function fails, or the time limit passes
	 * @throws IllegalArgumentException
	 *             for a path outside the project, not ending in {@code .peb} or with a NUL, a reserved or invalid name, a value of another type or one past the limits above (holding itself, nesting more than 64 levels, more than 1,000,000 entries), or a time limit out of range
	 * @throws SecurityException
	 *             if the plugin lacks the {@code debugger.endpoints} permission
	 * @throws IllegalStateException
	 *             if called on the main thread, when no project is open, or when the project folder cannot be resolved
	 * @throws java.util.concurrent.CancellationException
	 *             if the plugin has been disabled or unloaded, until it is enabled again; also when a call already running finds it so at its end
	 * @throws InterruptedException
	 *             if the calling thread is interrupted while it waits for the render. The render is then asked to stop and this throws at once, without waiting for it: as with the time limit, a function that ignores the interrupt can still be running
	 */
	@NonNull
	String render(@NonNull String templatePath, @NonNull Map<String, ?> variables, @NonNull Map<String, SqlTemplateFunction> functions, long timeoutMillis) throws SqlTemplateException, InterruptedException;
}
