package org.appdevforall.codeonthego.plugins.manager.core

private const val APP_ROOT = "org.appdevforall.codeonthego"

private const val PLUGIN_API_ROOT = "$APP_ROOT.plugins"

// The plugin API's packages. Code on the Go provides their classes, as it does every other class under
// APP_ROOT, which first-party plugins compile against (eventbus-events, common). But not the rest of
// PLUGIN_API_ROOT: first-party plugins put their own classes there, as org.appdevforall.codeonthego.plugins.aicore.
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

private const val MISSING_CLASS = "missing class: "

/** The sentences [addonFailureText] writes itself, so they can be given in the user's language. */
interface AddonFailureTexts {
	/** A class Code on the Go provides is missing: the plugin may need a newer Code on the Go. */
	fun missingAppClass(name: String): String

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
		// A class missing from the app usually means the plugin was built for a newer one. One missing
		// elsewhere could be the plugin's own or a library's, so say no more than that it is missing.
		return (if (isAppClass(name)) MISSING_APP_CLASS else MISSING_CLASS) + name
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
		reason.startsWith(MISSING_CLASS) -> texts.missingClass(reason.removePrefix(MISSING_CLASS))
		else -> reason
	}

/** Whether Code on the Go, not the plugin, provides the class [name]. */
private fun isAppClass(name: String): Boolean {
	val pkg = name.substringBeforeLast('.', "")

	fun under(root: String) = pkg == root || pkg.startsWith("$root.")

	if (!under(APP_ROOT)) return false
	if (!under(PLUGIN_API_ROOT) || pkg == PLUGIN_API_ROOT) return true
	return PLUGIN_API_SUBPACKAGES.any { under("$PLUGIN_API_ROOT.$it") }
}

/** The class whose absence caused [error], looking through its causes; null if none did. */
private fun missingClass(error: Throwable): String? =
	generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }
		.take(10)
		.firstNotNullOfOrNull { e ->
			val message = e.message?.trim().orEmpty()
			val pattern =
				when (e) {
					is ClassNotFoundException -> DEX_CLASS_NOT_FOUND
					is NoClassDefFoundError -> FAILED_RESOLUTION
					else -> return@firstNotNullOfOrNull null
				}
			// On the JVM, and for some errors on Android, the message is the bare class name.
			val name = pattern.find(message)?.groupValues?.get(1) ?: message.takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) }
			name?.replace('/', '.')
		}
