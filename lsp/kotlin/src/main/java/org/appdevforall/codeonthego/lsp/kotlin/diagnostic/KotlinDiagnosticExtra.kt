package org.appdevforall.codeonthego.lsp.kotlin.diagnostic

internal data class KotlinDiagnosticExtra<out ActionT : DiagnosticAction>(
	val env: Any,
	val action: ActionT,
)

@Suppress("UNCHECKED_CAST")
internal inline fun <reified T : DiagnosticAction> KotlinDiagnosticExtra<*>?.asAction(): KotlinDiagnosticExtra<T>? =
	if (this?.action is T) this as KotlinDiagnosticExtra<T> else null

internal sealed interface DiagnosticAction {
	data object None : DiagnosticAction

	data class ResolveReference(
		val referenceName: String,
	) : DiagnosticAction

	data object NullSafetyFix : DiagnosticAction
}
