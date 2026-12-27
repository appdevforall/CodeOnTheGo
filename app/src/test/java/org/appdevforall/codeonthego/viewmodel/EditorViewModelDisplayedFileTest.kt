package org.appdevforall.codeonthego.viewmodel

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.io.File

/**
 * What plugins hear as the active file (ADFA-7141). EditorHandlerActivity reports
 * [EditorViewModel.displayedFile] each time the displayed index changes, and plugins may read the
 * current file in that callback; both used to name the tab being left.
 */
class EditorViewModelDisplayedFileTest {
	@get:Rule
	val rule: TestRule = InstantTaskExecutorRule()

	private val a = File("/project/A.kt")
	private val b = File("/project/B.kt")
	private lateinit var viewModel: EditorViewModel
	private val heard = mutableListOf<File?>()

	// What a plugin reads with IdeEditorService.getCurrentFile() inside its callback.
	private val currentInCallback = mutableListOf<File?>()

	@Before
	fun setUp() {
		viewModel = EditorViewModel()
		// The activity's observer, reduced to what it reports.
		viewModel._displayedFile.observeForever {
			heard += viewModel.displayedFile()
			currentInCallback += viewModel.getCurrentFile()
		}
		heard.clear()
		currentInCallback.clear()
	}

	private fun open(file: File) {
		viewModel.addFile(file)
		viewModel.setCurrentFile(viewModel.getOpenedFileCount() - 1, file)
	}

	@Test
	fun openingAFileReportsThatFile() {
		open(a)
		open(b)

		assertThat(heard).containsExactly(a, b).inOrder()
	}

	@Test
	fun switchingTabsReportsTheTabSwitchedTo() {
		open(a)
		open(b)
		heard.clear()

		currentInCallback.clear()

		// What BaseEditorActivity.onTabSelected does: select the index, then again with the editor's file.
		viewModel.selectFile(0)
		viewModel.selectFile(0, a)

		assertThat(heard).containsExactly(a, a)
		assertThat(currentInCallback).containsExactly(a, a)
	}

	@Test
	fun aTabWhoseEditorHasNotLoadedKeepsTheOpenedFileCurrent() {
		open(a)
		open(b)

		// A new editor knows its file only once its text has loaded.
		viewModel.selectFile(0)
		viewModel.selectFile(0, editorFile = null)

		assertThat(viewModel.getCurrentFile()).isEqualTo(a)
	}

	@Test
	fun aListenerReadingTheCurrentFileGetsTheShownFile() {
		open(a)
		open(b)
		currentInCallback.clear()

		viewModel.setCurrentFile(0, a)

		assertThat(currentInCallback).containsExactly(a)
	}

	@Test
	fun aPluginTabReportsNoFile() {
		open(a)
		heard.clear()

		viewModel.displayedFileIndex = -1

		assertThat(heard).containsExactly(null)
	}

	@Test
	fun renamingTheCurrentFileChangesTheCurrentFile() {
		open(a)
		open(b)
		val renamed = File(b.parentFile, "renamed.txt")

		viewModel.updateFile(1, renamed)

		assertThat(viewModel.getCurrentFile()).isEqualTo(renamed)
		assertThat(viewModel.getCurrentFileIndex()).isEqualTo(1)
	}

	@Test
	fun renamingAnotherFileKeepsTheCurrentFile() {
		open(a)
		open(b)

		viewModel.updateFile(0, File(a.parentFile, "renamed.txt"))

		assertThat(viewModel.getCurrentFile()).isEqualTo(b)
	}

	@Test
	fun closingAnotherFileBehindAPluginTabKeepsTheCurrentFile() {
		open(a)
		open(b)
		viewModel.displayedFileIndex = -1
		heard.clear()

		viewModel.removeFile(0)

		assertThat(viewModel.getCurrentFile()).isEqualTo(b)
		assertThat(viewModel.getCurrentFileIndex()).isEqualTo(0)
		assertThat(heard).isEmpty()
	}

	@Test
	fun closingTheCurrentFileBehindAPluginTabMakesItsNeighborCurrent() {
		open(a)
		open(b)
		viewModel.displayedFileIndex = -1
		heard.clear()

		viewModel.removeFile(1)

		assertThat(viewModel.getCurrentFile()).isEqualTo(a)
		assertThat(viewModel.getCurrentFileIndex()).isEqualTo(0)
		assertThat(heard).isEmpty()
	}

	@Test
	fun closingTheLastFileReportsNoFile() {
		open(a)
		heard.clear()

		viewModel.removeFile(0)

		assertThat(heard).containsExactly(null)
		assertThat(viewModel.getCurrentFile()).isNull()
	}

	@Test
	fun closingAllFilesReportsNoFile() {
		open(a)
		open(b)
		heard.clear()

		viewModel.removeAllFiles()

		assertThat(heard).containsExactly(null)
	}
}
