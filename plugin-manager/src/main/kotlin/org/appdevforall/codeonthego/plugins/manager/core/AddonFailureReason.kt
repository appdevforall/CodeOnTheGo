package org.appdevforall.codeonthego.plugins.manager.core

private const val APP_ROOT = "org.appdevforall.codeonthego"

// The app's packages before they were renamed to APP_ROOT (ADFA-174). A plugin built before that asks for these.
private const val OLD_APP_ROOT = "com.itsaky.androidide"

// The plugin API's packages, under "plugins" in the app's root. Code on the Go provides their classes, as
// it does every other class under its root, which first-party plugins compile against (eventbus-events,
// common). But not the rest of "plugins": first-party plugins put their own classes there, as
// org.appdevforall.codeonthego.plugins.aicore.
private val PLUGIN_API_SUBPACKAGES = listOf("ai", "base", "extensions", "net", "security", "services", "templates")

private const val MAX_REASON_LENGTH = 300

// Android's class loader names the class in quotes, then lists every path it searched.
private val DEX_CLASS_NOT_FOUND = Regex("""Didn't find class "([^"]+)"""")

// ART names a class it could not link in its descriptor form.
private val FAILED_RESOLUTION = Regex("""Failed resolution of: L([^;]+);""")

// Group 1 is a whole URL other than file: and jar:, kept as it is; group 2 the file name of an absolute
// path. A path may follow file: or jar:file: (file:///data/x.cgp), or the ':' that ends another path in
// a list (/a/x.apk:/b/y.apk). A folder name may hold up to two single spaces (/storage/emulated/0/My
// Plugins/x.cgp), but then no '.', so the words after a file name are not taken for a folder: in
// "/a/x.cgp is not a valid zip/jar file" the path ends at x.cgp. A folder named with spaces and no '.',
// followed by words and a '/', is still read as one ("/a/b and c/d" gives "d"). '!' ends a path, as in
// a jar entry (x.cgp!/plugin.json).
private const val SEGMENT = """[^\s"'\[\],:;/!]+"""

// A look-behind needs a bounded length, on Android's ICU regex as on the JVM.
private const val SEGMENT_IN_LOOKBEHIND = """[^\s"'\[\],:;/!]{1,255}"""

private const val WORD = """[^\s"'\[\],:;/!.]+"""

private val URL_OR_ABSOLUTE_PATH =
	Regex(
		"""((?<![\w+.-])(?!(?i:file|jar):)[A-Za-z][\w+.-]*://[^\s"'\[\]]*)""" +
			"""|(?:(?<![\w+.-])(?i:jar:)?(?i:file):/*(?=/)|(?<![\w.:/~])|(?<=/$SEGMENT_IN_LOOKBEHIND:))""" +
			"""/(?:(?:$WORD(?: $WORD){1,2}|$SEGMENT)/)+($SEGMENT)""",
	)

// Marks a missing class in a stored reason, so the sentence is chosen in the language of the screen
// that shows it, not of the moment it was recorded. Shown untranslated, it still reads.
private const val MISSING_APP_CLASS = "missing app class: "

private const val MISSING_OLD_APP_CLASS = "missing old app class: "

private const val MISSING_CLASS = "missing class: "

private const val MAX_ERROR_DEPTH = 10

/** The sentences [addonFailureText] writes itself, so they can be given in the user's language. */
interface AddonFailureTexts {
	/** A class Code on the Go provides is missing: the plugin may need a newer Code on the Go. */
	fun missingAppClass(name: String): String

	/** A class of the app from before its packages were renamed is missing: the plugin needs an update. */
	fun missingOldAppClass(name: String): String

	/** Any other class is missing. */
	fun missingClass(name: String): String
}

/**
 * Why an add-on failed to install, load or activate, as it is stored: a missing class marked for
 * [addonFailureText] to put in words, and otherwise the error's first line with each absolute path cut
 * to its file name. A class loader's message lists the app's private folders, which say nothing to the
 * user and run the line over several screens (ADFA-7383, device check).
 *
 * The stored form holds no sentence of the app's, so a reason recorded in one language is shown in the
 * language of the screen that shows it: below Android 13 the application context, which records most
 * reasons, does not have the in-app language at all.
 */
fun addonFailureReason(error: Throwable): String {
	missingClass(error)?.let { name ->
		// A class missing from the app usually means the plugin was built for a newer one, and one under
		// the app's old name that it was built for an older one. One missing elsewhere could be the
		// plugin's own or a library's, so say no more than that it is missing.
		val kind =
			when {
				isAppClass(name, APP_ROOT) -> MISSING_APP_CLASS
				isAppClass(name, OLD_APP_ROOT) -> MISSING_OLD_APP_CLASS
				else -> MISSING_CLASS
			}
		return kind + name
	}
	val firstLine = error.message?.substringBefore('\n')?.trim()
	val message = if (firstLine.isNullOrEmpty()) error.javaClass.simpleName else firstLine
	return message
		.replace(URL_OR_ABSOLUTE_PATH) { match -> match.groupValues[1].ifEmpty { match.groupValues[2] } }
		.take(MAX_REASON_LENGTH)
}

/** A reason stored by [addonFailureReason], as the user reads it, with its sentences from [texts]. */
fun addonFailureText(
	reason: String,
	texts: AddonFailureTexts,
): String =
	when {
		reason.startsWith(MISSING_APP_CLASS) -> texts.missingAppClass(reason.removePrefix(MISSING_APP_CLASS))
		reason.startsWith(MISSING_OLD_APP_CLASS) -> texts.missingOldAppClass(reason.removePrefix(MISSING_OLD_APP_CLASS))
		reason.startsWith(MISSING_CLASS) -> texts.missingClass(reason.removePrefix(MISSING_CLASS))
		else -> reason
	}

/** Whether the app whose packages start with [appRoot], not the plugin, provides the class [name]. */
private fun isAppClass(
	name: String,
	appRoot: String,
): Boolean {
	val pkg = name.substringBeforeLast('.', "")
	val pluginRoot = "$appRoot.plugins"

	fun under(root: String) = pkg == root || pkg.startsWith("$root.")

	if (!under(appRoot)) return false
	if (!under(pluginRoot) || pkg == pluginRoot) return true
	return PLUGIN_API_SUBPACKAGES.any { under("$pluginRoot.$it") }
}

/**
 * The class whose absence caused [error], looking through its causes; null if none did.
 *
 * When a class is in the plugin but cannot be linked, for example because an interface it implements is
 * missing, Android reports that class as not found and attaches the real reason as a suppressed error
 * (ADFA-7897). So a different class named deeper wins over the one the error itself names.
 */
private fun missingClass(
	error: Throwable,
	depth: Int = 0,
): String? {
	if (depth == MAX_ERROR_DEPTH) return null
	val name = namedMissingClass(error) ?: return error.cause?.let { missingClass(it, depth + 1) }
	return (error.suppressed.asSequence() + listOfNotNull(error.cause))
		.mapNotNull { missingClass(it, depth + 1) }
		.firstOrNull { it != name }
		?: name
}

/** The class [error] itself says is missing, or null if it is another kind of error. */
private fun namedMissingClass(error: Throwable): String? {
	val message = error.message?.trim().orEmpty()
	val pattern =
		when (error) {
			is ClassNotFoundException -> DEX_CLASS_NOT_FOUND
			is NoClassDefFoundError -> FAILED_RESOLUTION
			else -> return null
		}
	// On the JVM, and for some errors on Android, the message is the bare class name.
	val name = pattern.find(message)?.groupValues?.get(1) ?: message.takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) }
	return name?.replace('/', '.')
}
