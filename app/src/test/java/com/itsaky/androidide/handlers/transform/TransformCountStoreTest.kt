package com.itsaky.androidide.handlers.transform

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TransformCountStoreTest {
	@TempDir
	lateinit var dir: File

	private val file: File get() = File(dir, ".cg/${TransformCountStore.FILE_NAME}")

	private fun store() = TransformCountStore(file)

	@Test
	fun `sync and build keep their own counts`() {
		assertThat(store().expectedTotal(TransformRunKind.BUILD)).isNull()
		assertThat(store().record(TransformRunKind.SYNC, 406)).isTrue()
		assertThat(store().record(TransformRunKind.BUILD, 871)).isTrue()
		assertThat(store().expectedTotal(TransformRunKind.SYNC)).isEqualTo(406)
		assertThat(store().expectedTotal(TransformRunKind.BUILD)).isEqualTo(871)
		assertThat(file.readText()).isEqualTo("""{"build":871,"sync":406}""")
	}

	@Test
	fun `a run under 20 transforms is not stored`() {
		assertThat(store().record(TransformRunKind.BUILD, 19)).isFalse()
		assertThat(file.exists()).isFalse()
		assertThat(store().record(TransformRunKind.BUILD, 20)).isTrue()
	}

	@Test
	fun `a run under half the stored count does not replace it`() {
		store().record(TransformRunKind.BUILD, 871)
		assertThat(store().record(TransformRunKind.BUILD, 435)).isFalse()
		assertThat(store().expectedTotal(TransformRunKind.BUILD)).isEqualTo(871)
		assertThat(store().record(TransformRunKind.BUILD, 436)).isTrue()
		assertThat(store().expectedTotal(TransformRunKind.BUILD)).isEqualTo(436)
	}

	@Test
	fun `a corrupt file or value is ignored, then replaced`() {
		file.parentFile!!.mkdirs()
		file.writeText("""{"build":"many","sync":-3}""")
		assertThat(store().expectedTotal(TransformRunKind.BUILD)).isNull()
		assertThat(store().expectedTotal(TransformRunKind.SYNC)).isNull()
		file.writeText("{not json")
		assertThat(store().expectedTotal(TransformRunKind.BUILD)).isNull()
		assertThat(store().record(TransformRunKind.BUILD, 25)).isTrue()
		assertThat(store().expectedTotal(TransformRunKind.BUILD)).isEqualTo(25)
	}
}
