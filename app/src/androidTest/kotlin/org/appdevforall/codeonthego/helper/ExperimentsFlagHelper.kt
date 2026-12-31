package org.appdevforall.codeonthego.helper

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.utils.Experiment
import org.appdevforall.codeonthego.utils.Experiments
import org.appdevforall.codeonthego.utils.FeatureFlags
import org.junit.Assert.assertEquals
import java.io.File

private const val EXPERIMENTS_FLAG_PATH = "/sdcard/Download/CodeOnTheGo.exp"

/**
 * The experiments file's contents, or null if it does not exist. Lets a test snapshot the
 * pre-test state and [writeExperimentsFile] it back, so a dev device keeps its own selection.
 */
fun readExperimentsFile(): String? = if (shell("ls $EXPERIMENTS_FLAG_PATH").isBlank()) null else shell("cat $EXPERIMENTS_FLAG_PATH")

/**
 * Replaces the experiments file, or deletes it when [contents] is null, then
 * [FeatureFlags.refresh]es, since the startup read is cached for the process. Writing needs
 * all-files access, as the app's own read does.
 */
fun writeExperimentsFile(contents: String?) {
	if (contents == null) {
		shell("rm -f $EXPERIMENTS_FLAG_PATH")
	} else {
		File(EXPERIMENTS_FLAG_PATH).writeText(contents)
	}
	runBlocking { FeatureFlags.refresh() }
}

/** Turns on exactly the experiments in [on]. With none, deletes the experiments file. */
fun setExperimentsForTest(vararg on: Experiment) {
	writeExperimentsFile(
		if (on.isEmpty()) {
			null
		} else {
			Experiment.entries.joinToString(prefix = "{", postfix = "}") { "\"${it.name}\": \"${if (it in on) "on" else "off"}\"" }
		},
	)

	assertEquals(
		"Experiments did not follow $EXPERIMENTS_FLAG_PATH (is all-files access granted?)",
		on.toSet(),
		Experiment.entries.filterTo(mutableSetOf()) { Experiments.isOn(it) },
	)
}

/** Runs [command] as the shell user, draining its output to EOF so it has finished on return. */
private fun shell(command: String): String {
	val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
	return ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().decodeToString() }
}
