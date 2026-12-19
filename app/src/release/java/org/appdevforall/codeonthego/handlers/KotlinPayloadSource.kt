package org.appdevforall.codeonthego.handlers

import org.appdevforall.codeonthego.lsp.kotlin.KotlinPayload
import org.appdevforall.codeonthego.lsp.kotlin.KotlinPayloadImpl

/**
 * Release and profileable builds keep the Kotlin compiler in the APK (ADR 0020), so the payload is
 * linked directly. The debug twin loads it from files.
 */
internal object KotlinPayloadSource {
	fun payload(): KotlinPayload = KotlinPayloadImpl
}
