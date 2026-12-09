package com.itsaky.androidide.plugins.manager.core

private const val APP_ROOT = "com.itsaky.androidide"

private const val PLUGIN_API_ROOT = "$APP_ROOT.plugins"

// The plugin API's packages. Code on the Go provides their classes, as it does every other class under
// APP_ROOT, which first-party plugins compile against (eventbus-events, common). But not the rest of
// PLUGIN_API_ROOT: first-party plugins put their own classes there, as com.itsaky.androidide.plugins.aicore.
private val PLUGIN_API_SUBPACKAGES = listOf("ai", "base", "extensions", "net", "security", "services", "templates")

private const val MAX_REASON_LENGTH = 300

// Android's class loader names the class in quotes, then lists every path it searched.
private val DEX_CLASS_NOT_FOUND = Regex("""Didn't find class "([^"]+)"""")

// ART names a class it could not link in its descriptor form.
private val FAILED_RESOLUTION = Regex("""Failed resolution of: L([^;]+);""")

// Group 1 is a whole URL, kept as it is; group 2 the file name of an absolute path. A folder name may
// hold single spaces (/storage/emulated/0/My Plugins/x.cgp) but not end with one, so "/a/x.cgp and /b/y"
// stays two paths.
private val URL_OR_ABSOLUTE_PATH =
	Regex(
		"""([A-Za-z][\w+.-]*://[^\s"'\[\]]*)""" +
			"""|(?<![\w.:/])/(?:[^\s"'\[\],:;/]+(?: [^\s"'\[\],:;/]+)*/)+([^\s"'\[\],:;/]+)""",
	)

/** The sentences [addonFailureReason] writes itself, so they can be given in the user's language. */
interface AddonFailureTexts {
	/** A class Code on the Go provides is missing: the plugin may need a newer Code on the Go. */
	fun missingAppClass(name: String): String

	/** Any other class is missing. */
	fun missingClass(name: String): String
}

/**
 * Why an add-on failed to install, load or activate, as the user reads it on the start-up bar and in
 * the Plugin Manager: a missing class in words, and otherwise the error's first line with each
 * absolute path cut to its file name. A class loader's message lists the app's private folders, which
 * say nothing to the user and run the line over several screens (ADFA-7383, device check).
 */
fun addonFailureReason(
	error: Throwable,
	texts: AddonFailureTexts,
): String {
	missingClass(error)?.let { name ->
		// A class missing from the app usually means the plugin was built for a newer one. One missing
		// elsewhere could be the plugin's own or a library's, so say no more than that it is missing.
		return if (isAppClass(name)) texts.missingAppClass(name) else texts.missingClass(name)
	}
	val firstLine = error.message?.substringBefore('\n')?.trim()
	val message = if (firstLine.isNullOrEmpty()) error.javaClass.simpleName else firstLine
	return message
		.replace(URL_OR_ABSOLUTE_PATH) { match -> match.groupValues[1].ifEmpty { match.groupValues[2] } }
		.take(MAX_REASON_LENGTH)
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
