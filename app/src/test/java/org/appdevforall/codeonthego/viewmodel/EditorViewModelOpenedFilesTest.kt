package org.appdevforall.codeonthego.viewmodel

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.io.File

/**
 * Background work and plugins loop over the opened files while the main thread opens and closes
 * them, which threw ConcurrentModificationException (ADFA-7813).
 */
class EditorViewModelOpenedFilesTest {
	@get:Rule
	val rule: TestRule = InstantTaskExecutorRule()

	private val a = File("/project/A.kt")
	private val b = File("/project/B.kt")
	private val c = File("/project/C.kt")
	private lateinit var viewModel: EditorViewModel

	@Before
	fun setUp() {
		viewModel = EditorViewModel().apply { listOf(a, b, c).forEach(::addFile) }
	}

	private fun readWhile(change: () -> Unit): List<File> {
		val files = viewModel.getOpenedFiles().iterator()
		val read = mutableListOf(files.next())
		change()
		files.forEach(read::add)
		return read
	}

	@Test
	fun openingAFileDoesNotChangeAListBeingRead() {
		assertThat(readWhile { viewModel.addFile(File("/project/D.kt")) }).containsExactly(a, b, c).inOrder()
	}

	@Test
	fun closingAFileDoesNotChangeAListBeingRead() {
		assertThat(readWhile { viewModel.removeFile(1) }).containsExactly(a, b, c).inOrder()
		assertThat(viewModel.getOpenedFiles()).containsExactly(a, c).inOrder()
	}

	@Test
	fun closingAllFilesDoesNotChangeAListBeingRead() {
		assertThat(readWhile { viewModel.removeAllFiles() }).containsExactly(a, b, c).inOrder()
		assertThat(viewModel.getOpenedFiles()).isEmpty()
	}

	@Test
	fun renamingAFileDoesNotChangeAListBeingRead() {
		val renamed = File("/project/Renamed.kt")

		assertThat(readWhile { viewModel.updateFile(1, renamed) }).containsExactly(a, b, c).inOrder()
		assertThat(viewModel.getOpenedFiles()).containsExactly(a, renamed, c).inOrder()
	}
}
