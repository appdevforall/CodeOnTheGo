package org.appdevforall.codeonthego.utils

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.appdevforall.codeonthego.quickbuild.ApkSigningCert
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The debugger's part of a Run or Debug build (ADFA-7720). */
class TargetRuntimeArgsTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private val before: File? = Environment.TARGET_RUNTIME_AAR

	@After
	fun tearDown() {
		Environment.TARGET_RUNTIME_AAR = before
		unmockkAll()
	}

	@Test
	fun `a build without the runtime on the phone goes on without it`() {
		mockkObject(ApkSigningCert)
		every { ApkSigningCert.ownSha256(any()) } returns "cert"
		val aar = File(tempFolder.root, "target-runtime.aar")
		Environment.TARGET_RUNTIME_AAR = aar

		assertThat(TargetRuntimeArgs.forRunAndDebug(mockk())).isEmpty()

		aar.writeText("runtime")
		assertThat(TargetRuntimeArgs.forRunAndDebug(mockk())).hasSize(3)
	}
}
