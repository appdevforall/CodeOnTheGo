package org.appdevforall.codeonthego.plugins.manager.core

private const val APP_ROOT = "org.appdevforall.codeonthego"

// The app's root before its packages were renamed to APP_ROOT (ADFA-174). A plugin built before that asks for these.
private const val OLD_APP_ROOT = "com.itsaky.androidide"

// The renamed packages that plugins used, besides the plugin API. The app still ships others under the old
// root (treesitter, buildinfo and more, see ADR 0017), and a class missing there says nothing about age.
private val RENAMED_APP_SUBPACKAGES = listOf("eventbus", "utils")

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
				isAppClass(name) -> MISSING_APP_CLASS
				isRenamedAppClass(name) -> MISSING_OLD_APP_CLASS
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

/** Whether Code on the Go, not the plugin, provides the class [name]. */
private fun isAppClass(name: String): Boolean {
	val pkg = packageOf(name)
	return isUnder(pkg, APP_ROOT) && (!isUnder(pkg, "$APP_ROOT.plugins") || isPluginApiPackage(pkg, APP_ROOT))
}

/** Whether [name] is a class plugins used under the app's old package name, which it no longer has. */
private fun isRenamedAppClass(name: String): Boolean {
	val pkg = packageOf(name)
	return isPluginApiPackage(pkg, OLD_APP_ROOT) || RENAMED_APP_SUBPACKAGES.any { isUnder(pkg, "$OLD_APP_ROOT.$it") }
}

private fun isPluginApiPackage(
	pkg: String,
	appRoot: String,
): Boolean = pkg == "$appRoot.plugins" || PLUGIN_API_SUBPACKAGES.any { isUnder(pkg, "$appRoot.plugins.$it") }

private fun packageOf(className: String) = className.substringBeforeLast('.', "")

private fun isUnder(
	pkg: String,
	root: String,
) = pkg == root || pkg.startsWith("$root.")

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
