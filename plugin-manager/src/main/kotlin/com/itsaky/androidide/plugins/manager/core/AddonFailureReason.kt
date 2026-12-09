package com.itsaky.androidide.plugins.manager.core

/** The package of the plugin API, whose classes Code on the Go provides rather than the plugin file. */
private const val PLUGIN_API_PACKAGE = "com.itsaky.androidide.plugins."

private const val MAX_REASON_LENGTH = 300

// Android's class loader names the class in quotes, then lists every path it searched.
private val DEX_CLASS_NOT_FOUND = Regex("""Didn't find class "([^"]+)"""")

// ART names a class it could not link in its descriptor form.
private val FAILED_RESOLUTION = Regex("""Failed resolution of: L([^;]+);""")

private val ABSOLUTE_PATH = Regex("""(?<![\w.])/(?:[^\s"'\[\],:;/]+/)+([^\s"'\[\],:;/]+)""")

/**
 * Why an add-on failed to install, load or activate, as the user reads it on the start-up bar and in
 * the Plugin Manager: a missing class in words, and otherwise the error's first line with each
 * absolute path cut to its file name. A class loader's message lists the app's private folders, which
 * say nothing to the user and run the line over several screens (ADFA-7383, device check).
 */
fun addonFailureReason(error: Throwable): String {
	missingClass(error)?.let { name ->
		return if (name.startsWith(PLUGIN_API_PACKAGE)) {
			"It needs a newer Code on the Go: class $name is missing."
		} else {
			"Its code could not be loaded: class $name was not found in the plugin file."
		}
	}
	val firstLine = error.message?.substringBefore('\n')?.trim()
	val message = if (firstLine.isNullOrEmpty()) error.javaClass.simpleName else firstLine
	return message.replace(ABSOLUTE_PATH) { it.groupValues[1] }.take(MAX_REASON_LENGTH)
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
