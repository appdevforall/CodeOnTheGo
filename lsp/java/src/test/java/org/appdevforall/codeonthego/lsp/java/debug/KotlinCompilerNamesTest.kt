package org.appdevforall.codeonthego.lsp.java.debug

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.lsp.java.debug.utils.CONTINUATION_VARIABLE_NAME
import org.appdevforall.codeonthego.lsp.java.debug.utils.FAKE_FILE_NAME
import org.appdevforall.codeonthego.lsp.java.debug.utils.INLINE_DECLARATION_SITE_THIS
import org.appdevforall.codeonthego.lsp.java.debug.utils.INLINE_FUN_VAR_SUFFIX
import org.appdevforall.codeonthego.lsp.java.debug.utils.INLINE_SCOPE_NUMBER_SEPARATOR
import org.appdevforall.codeonthego.lsp.java.debug.utils.KOTLIN_DEBUG_STRATA_NAME
import org.appdevforall.codeonthego.lsp.java.debug.utils.KOTLIN_STRATA_NAME
import org.appdevforall.codeonthego.lsp.java.debug.utils.LOCAL_VARIABLE_NAME_PREFIX_INLINE_ARGUMENT
import org.appdevforall.codeonthego.lsp.java.debug.utils.SUSPEND_CALL_RESULT_NAME
import org.appdevforall.codeonthego.lsp.java.debug.utils.SUSPEND_FUNCTION_COMPLETION_PARAMETER_NAME
import org.appdevforall.codeonthego.lsp.java.debug.utils.THIS_IN_DEFAULT_IMPLS
import org.junit.Test

/**
 * The debugger's copies of the Kotlin compiler's names must match the compiler's own, so a Kotlin
 * upgrade that renames one fails here instead of silently breaking Kotlin locals or strata.
 */
class KotlinCompilerNamesTest {
	@Test
	fun `local variable names match the compiler`() {
		assertThat(INLINE_DECLARATION_SITE_THIS)
			.isEqualTo(org.jetbrains.kotlin.codegen.AsmUtil.INLINE_DECLARATION_SITE_THIS)
		assertThat(THIS_IN_DEFAULT_IMPLS).isEqualTo(org.jetbrains.kotlin.codegen.AsmUtil.THIS_IN_DEFAULT_IMPLS)
		assertThat(CONTINUATION_VARIABLE_NAME)
			.isEqualTo(org.jetbrains.kotlin.codegen.coroutines.CONTINUATION_VARIABLE_NAME)
		assertThat(SUSPEND_CALL_RESULT_NAME)
			.isEqualTo(org.jetbrains.kotlin.codegen.coroutines.SUSPEND_CALL_RESULT_NAME)
		assertThat(SUSPEND_FUNCTION_COMPLETION_PARAMETER_NAME)
			.isEqualTo(org.jetbrains.kotlin.codegen.coroutines.SUSPEND_FUNCTION_COMPLETION_PARAMETER_NAME)
		assertThat(INLINE_FUN_VAR_SUFFIX).isEqualTo(org.jetbrains.kotlin.codegen.inline.INLINE_FUN_VAR_SUFFIX)
		assertThat(INLINE_SCOPE_NUMBER_SEPARATOR)
			.isEqualTo(org.jetbrains.kotlin.codegen.inline.INLINE_SCOPE_NUMBER_SEPARATOR)
		assertThat(LOCAL_VARIABLE_NAME_PREFIX_INLINE_ARGUMENT)
			.isEqualTo(org.jetbrains.kotlin.load.java.JvmAbi.LOCAL_VARIABLE_NAME_PREFIX_INLINE_ARGUMENT)
	}

	@Test
	fun `strata and placeholder file match the compiler`() {
		assertThat(KOTLIN_STRATA_NAME).isEqualTo(org.jetbrains.kotlin.codegen.inline.KOTLIN_STRATA_NAME)
		assertThat(KOTLIN_DEBUG_STRATA_NAME).isEqualTo(org.jetbrains.kotlin.codegen.inline.KOTLIN_DEBUG_STRATA_NAME)
		assertThat(FAKE_FILE_NAME).isEqualTo(org.jetbrains.kotlin.codegen.inline.SourceMapper.FAKE_FILE_NAME)
	}
}
