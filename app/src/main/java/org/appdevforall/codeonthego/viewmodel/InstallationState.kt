
package org.appdevforall.codeonthego.viewmodel

sealed class InstallationState {
	object InstallationPending : InstallationState()

	object InstallationGranted : InstallationState()

	data class Installing(
		val progress: String = "",
	) : InstallationState()

	object InstallationComplete : InstallationState()

	/** Setup failed. The message is here, not in an event: an event is lost while the app is in the background. */
	data class InstallationError(
		val errorMessage: String,
	) : InstallationState()
}
