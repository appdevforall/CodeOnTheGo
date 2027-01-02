package org.appdevforall.codeonthego.resources

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ADFA-7237: the app name is `app_name`, and every other string takes it as a format argument,
 * so a build that replaces `app_name` renames the app everywhere.
 *
 * Reads the string files of the resources and logsender modules straight from the source tree, so it
 * needs no Android.
 */
class AppNameInStringsTest {
	private val resDir: File by lazy {
		generateSequence(File("").absoluteFile) { it.parentFile }
			.map { File(it, "resources/src/main/res") }
			.first { it.isDirectory }
	}

	private val stringFiles: List<File> by lazy {
		listOf(resDir, File(repoRoot, "logsender/src/main/res"))
			.flatMap { res -> res.listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!.asList() }
			.flatMap { values -> values.listFiles { f -> f.extension == "xml" }!!.asList() }
			.sortedBy { it.path }
	}

	/** Every string in the default language, by key. */
	private val defaults: Map<String, String> by lazy {
		stringFiles.filter { it.parentFile.name == "values" }.flatMap(::entries).associate { it.key to it.text }
	}

	/** The repository root: `resources/src/main/res` is four levels down. */
	private val repoRoot: File by lazy { resDir.parentFile.parentFile.parentFile.parentFile }

	private class Entry(
		val key: String,
		val text: String,
	)

	/**
	 * `<string>` values, plus every `<item>` of a `<string-array>`, keyed `array[index]`, and of a
	 * `<plurals>`, keyed `plural[quantity]`. A line break in the file reads as a space, as in the app.
	 */
	private fun entries(file: File): List<Entry> {
		val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
		val out = mutableListOf<Entry>()
		val strings = doc.getElementsByTagName("string")
		for (i in 0 until strings.length) {
			val el = strings.item(i) as Element
			out += Entry(el.getAttribute("name"), el.oneLine())
		}
		val arrays = doc.getElementsByTagName("string-array")
		for (i in 0 until arrays.length) {
			val array = arrays.item(i) as Element
			val items = array.getElementsByTagName("item")
			for (j in 0 until items.length) {
				out += Entry("${array.getAttribute("name")}[$j]", (items.item(j) as Element).oneLine())
			}
		}
		val plurals = doc.getElementsByTagName("plurals")
		for (i in 0 until plurals.length) {
			val plural = plurals.item(i) as Element
			val items = plural.getElementsByTagName("item")
			for (j in 0 until items.length) {
				val item = items.item(j) as Element
				out += Entry("${plural.getAttribute("name")}[${item.getAttribute("quantity")}]", item.oneLine())
			}
		}
		return out
	}

	private fun Element.oneLine() = textContent.replace(WHITESPACE, " ")

	@Test
	fun `no string spells out the app name unless it is on a list`() {
		val offenders = mutableListOf<String>()
		for (file in stringFiles) {
			for (entry in entries(file)) {
				if (entry.key == "app_name" || entry.key in KEEP_LITERAL) continue
				if (entry.text.contains(APP_NAME, ignoreCase = true) || SHORT_NAME.containsMatchIn(entry.text)) {
					offenders += "${file.parentFile.name}/${entry.key}"
				}
			}
		}
		assertThat(offenders).isEmpty()
	}

	@Test
	fun `only the resources module defines our app_name`() {
		// A copy in another module overrides this one in that module's R and manifest. The compiled
		// table holds a single entry, so a build that edits it still renames the app, but the source
		// would no longer say where the name lives. Other apps in the repository (plugins, samples,
		// test projects) have names of their own and are not caught.
		val ours = File(resDir, "values/strings.xml").canonicalFile
		val copies =
			repoRoot
				.walkTopDown()
				.onEnter { it.name !in SKIPPED_DIRS }
				.filter { it.name == "strings.xml" && it.parentFile.name.startsWith("values") && it.canonicalFile != ours }
				// Parse only a file that defines app_name: template files elsewhere need not be valid XML.
				.filter { it.readText().contains("name=\"app_name\"") }
				.filter { file -> entries(file).any { it.key == "app_name" && it.text.contains(APP_NAME, ignoreCase = true) } }
				.map { it.relativeTo(repoRoot).path }
				.toList()
		assertThat(copies).isEmpty()
	}

	@Test
	fun `getStringWithAppName fills in the name for exactly the strings that take it first`() {
		// APP_NAME_STRINGS is a set of R ids, which a JVM test cannot resolve, so read its source.
		val source =
			File(repoRoot, "common/src/main/java/org/appdevforall/codeonthego/utils/AppNameStrings.kt").readText()
		val listed = Regex("R\\.string\\.(\\w+)").findAll(source).map { it.groupValues[1] }.toSet()
		val takeItFirst = NAME_POSITION.filterValues { it == 1 }.keys - LOGSENDER_STRINGS
		assertThat(listed).containsExactlyElementsIn(takeItFirst)
	}

	@Test
	fun `every parameterised string takes the app name at its position in the default`() {
		for ((key, position) in NAME_POSITION) {
			val text = defaults[key] ?: error("no default string $key")
			assertThat(positions(text)).contains("${position}s")
		}
	}

	@Test
	fun `a locale never uses a placeholder the default lacks`() {
		val bad = mutableListOf<String>()
		for (file in stringFiles) {
			for (entry in entries(file)) {
				if (entry.key !in NAME_POSITION) continue
				val inDefault = defaults[entry.key]?.let(::positions) ?: continue
				val here = positions(entry.text)
				// A translation may leave the name out; it may not invent or move an argument.
				if (!inDefault.containsAll(here)) bad += "${file.parentFile.name}/${entry.key}"
				// Mixed numbered and unnumbered arguments make the numbering ambiguous.
				if (BARE_ARGUMENT.containsMatchIn(entry.text)) bad += "${file.parentFile.name}/${entry.key} (bare argument)"
			}
		}
		assertThat(bad).isEmpty()
	}

	@Test
	fun `a string array is formatted item by item so its items hold no stray percent sign`() {
		val bad = mutableListOf<String>()
		for (file in stringFiles) {
			for (entry in entries(file)) {
				val array = entry.key.substringBefore('[')
				if (array !in FORMATTED_ARRAYS) continue
				val withoutArgument = entry.text.replace("%1\$s", "")
				if (withoutArgument.contains('%')) bad += "${file.parentFile.name}/${entry.key}"
			}
		}
		assertThat(bad).isEmpty()
	}

	/** Each numbered argument as index plus conversion, so `%1$s` and `%1$d` differ. */
	private fun positions(text: String): Set<String> =
		NUMBERED_ARGUMENT
			.findAll(text)
			.map { it.groupValues[1] + it.groupValues[2] }
			.toSet()

	private companion object {
		const val APP_NAME = "code on the go"

		/** The short form, as a whole word and case-sensitive, so a package name like `cogo` passes. */
		val SHORT_NAME = Regex("\\bCoGo\\b")

		val SKIPPED_DIRS = setOf(".git", ".gradle", "build", "node_modules")

		val WHITESPACE = Regex("\\s+")

		val NUMBERED_ARGUMENT = Regex("%(\\d+)\\$([a-zA-Z])")
		val BARE_ARGUMENT = Regex("%[sd]")

		/**
		 * Protected: legal or attribution text, or text that names the upstream product rather
		 * than this app.
		 */
		val PROTECTED =
			setOf(
				// Credit line written into Git commits; must keep naming Code on the Go.
				"made_with_code_on_the_go",
				// Describes that credit line.
				"idepref_git_add_commit_watermark_summary",
				// Sends the user to the upstream product's download page.
				"download_codeonthego_message",
				// Invites people to contribute to the upstream open-source project.
				"summary_contribute",
			)

		/** Referenced from XML (the manifest), which cannot pass a format argument. */
		val LEFT_LITERAL_XML =
			setOf(
				// AndroidManifest.xml android:description of the logger permission.
				"permdesc_bind_logger_service",
			)

		val KEEP_LITERAL = PROTECTED + LEFT_LITERAL_XML

		val FORMATTED_ARRAYS = setOf("overlay_restricted_settings_steps", "debugger_setup_pairing_steps")

		/** Built into the user's own apps, where the common module is not available. */
		val LOGSENDER_STRINGS = setOf("msg_bind_service_failed", "notification_text")

		/** The strings that name the app (ADFA-7237, ADFA-7246) and the position the name takes in each. */
		val NAME_POSITION =
			mapOf(
				"about_footer_alternate" to 2,
				"msg_plugin_install_still_loaded" to 2,
				"msg_install_conflict_message" to 2,
				"package_name_change_message" to 1,
				"about_footer" to 3,
				"msg_need_help" to 1,
				"msg_unsupported_device" to 3,
				"msg_first_build" to 1,
				"msg_deeplink_setup_incomplete" to 1,
				"msg_shortcut_setup_incomplete" to 1,
				"idepref_about_title" to 1,
				"msg_open_projects" to 1,
				"msg_confirm_project_open" to 1,
				"msg_ide_crashed" to 1,
				"msg_help_hint" to 1,
				"msg_long_press_help" to 1,
				"idepref_about_summary" to 1,
				"title_gradle_service_notification_channel" to 1,
				"idepref_general_themeSelector_summary" to 1,
				"privacy_disclosure_message" to 1,
				"idepref_devOptions_summary" to 1,
				"idepref_devOptions_dumpLogs_summary" to 1,
				"idepref_devOptions_enableLogsender_summary" to 1,
				"msg_experimental_flavor" to 3,
				"msg_experiments_saved" to 1,
				"msg_experiments_save_failed" to 1,
				"idepref_general_localeSelector_summary" to 1,
				"permission_desc_storage" to 1,
				"permission_desc_install_packages" to 1,
				"permission_desc_overlay_window" to 1,
				"permission_overlay_restricted_settings_hint" to 1,
				"permission_overlay_restricted_dialog_message" to 1,
				"permission_desc_notifications" to 1,
				"permission_desc_accessibility" to 1,
				"onboarding_subtitle_permissions" to 1,
				"setup_title" to 1,
				"ide_setup_complete" to 1,
				"debugger_error_errno_eperm" to 1,
				"debugger_error_errno_econnrefused" to 1,
				"debugger_error_debugger_startup_failure" to 1,
				"debugger_error_suggestion_network_restriction" to 1,
				"feedback_email_subject" to 1,
				"quick_build_switch_unknown_app_message" to 1,
				"quick_build_reload_crashed" to 1,
				"notification_adb_pairing_succeed_text" to 1,
				"adb_pairing_tutorial_content_notification" to 2,
				"err_foreground_service_denial" to 1,
				"debugger_setup_description_footer" to 1,
				"back_to_cogo" to 1,
				"url_consent_message" to 2,
				"quick_build_reinstall_return_to_cogo" to 1,
				"quick_build_reinstall_tap_again" to 1,
				"bootstrap_error_body" to 1,
				"bootstrap_error_not_primary_user_message" to 2,
				"bootstrap_error_installed_on_portable_sd" to 2,
				"error_display_over_other_apps_permission_not_granted_to_start_terminal" to 1,
				"msg_termux_app_required_by_app" to 2,
				"error_termux_app_package_context_not_accessible" to 1,
				"error_termux_prefix_dir_path_not_accessible" to 2,
				"idepref_security_builtApps_summary" to 1,
				"instant_wipe_arm_message" to 1,
				"idepref_security_pinnedShortcuts_summary[one]" to 2,
				"idepref_security_pinnedShortcuts_summary[other]" to 2,
				"msg_bind_service_failed" to 1,
				"notification_text" to 1,
			)
	}
}
