package org.appdevforall.codeonthego.lsp.java.debug.utils

/*
 * Names the Kotlin compiler writes into the class files it emits: local variable names, SMAP strata
 * and the placeholder source file. Copied from the compiler so the debugger does not depend on the
 * Kotlin Analysis API jar, which ADFA-5010 takes out of the main app. KotlinCompilerNamesTest pins
 * each value to the jar's own constant, so a Kotlin upgrade that renames one fails the build.
 */

/** `AsmUtil.INLINE_DECLARATION_SITE_THIS`. */
internal const val INLINE_DECLARATION_SITE_THIS = "this_"

/** `AsmUtil.THIS_IN_DEFAULT_IMPLS`. */
internal const val THIS_IN_DEFAULT_IMPLS = "\$this"

/** `org.jetbrains.kotlin.codegen.coroutines.CONTINUATION_VARIABLE_NAME`. */
internal const val CONTINUATION_VARIABLE_NAME = "\$continuation"

/** `org.jetbrains.kotlin.codegen.coroutines.SUSPEND_CALL_RESULT_NAME`. */
internal const val SUSPEND_CALL_RESULT_NAME = "\$result"

/** `org.jetbrains.kotlin.codegen.coroutines.SUSPEND_FUNCTION_COMPLETION_PARAMETER_NAME`. */
internal const val SUSPEND_FUNCTION_COMPLETION_PARAMETER_NAME = "\$completion"

/** `org.jetbrains.kotlin.codegen.inline.INLINE_FUN_VAR_SUFFIX`. */
internal const val INLINE_FUN_VAR_SUFFIX = "\$iv"

/** `org.jetbrains.kotlin.codegen.inline.INLINE_SCOPE_NUMBER_SEPARATOR`. */
internal const val INLINE_SCOPE_NUMBER_SEPARATOR = '\\'

/** `JvmAbi.LOCAL_VARIABLE_NAME_PREFIX_INLINE_ARGUMENT`. */
internal const val LOCAL_VARIABLE_NAME_PREFIX_INLINE_ARGUMENT = "\$i\$a\$"

/** `org.jetbrains.kotlin.codegen.inline.KOTLIN_STRATA_NAME`. */
internal const val KOTLIN_STRATA_NAME = "Kotlin"

/** `org.jetbrains.kotlin.codegen.inline.KOTLIN_DEBUG_STRATA_NAME`. */
internal const val KOTLIN_DEBUG_STRATA_NAME = "KotlinDebug"

/** `SourceMapper.FAKE_FILE_NAME`: the placeholder file for generated code. */
internal const val FAKE_FILE_NAME = "fake.kt"
