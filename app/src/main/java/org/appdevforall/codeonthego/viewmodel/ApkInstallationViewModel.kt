package org.appdevforall.codeonthego.viewmodel

import android.content.Context
import android.content.pm.PackageInstaller
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.appdevforall.codeonthego.utils.ApkInstaller
import org.appdevforall.codeonthego.utils.SingleSessionCallback
import org.slf4j.LoggerFactory
import java.io.File

/**
 * @author Akash Yadav
 */
class ApkInstallationViewModel : ViewModel() {
	companion object {
		private val logger = LoggerFactory.getLogger(ApkInstallationViewModel::class.java)
	}

	/**
	 * The current state of the APK installation.
	 */
	sealed class SessionState {
		/**
		 * The APK installation is idle.
		 */
		object Idle : SessionState()

		/**
		 * The APK installation session is in progress.
		 */
		data class InProgress(
			val sessionId: Int,
			val progress: Int,
		) : SessionState()

		/**
		 * The APK installation session is complete.
		 */
		data class Finished(
			val sessionId: Int,
			val isSuccess: Boolean,
		) : SessionState()

		/**
		 * The install never reached PackageInstaller (no APK, or staging or committing the
		 * session threw), so no status broadcast will report it.
		 */
		object FailedToStart : SessionState()
	}

	private lateinit var packageInstaller: PackageInstaller

	private val callback =
		object : SingleSessionCallback() {
			override fun onCreated(sessionId: Int) {
				logger.debug("onCreated: sessionId={}", sessionId)
				if (packageInstaller.mySessions.none { it.sessionId == sessionId }) {
					return
				}

				setSessionState(SessionState.InProgress(sessionId = sessionId, progress = 0))
			}

			override fun onProgressChanged(
				sessionId: Int,
				progress: Float,
			) {
				logger.debug("onProgressChanged: sessionId={}, progress={}", sessionId, progress)
				if (!isTrackedSession(sessionId)) {
					return
				}

				setSessionState(
					SessionState.InProgress(
						sessionId = sessionId,
						progress = (progress * 100).toInt(),
					),
				)
			}

			override fun onFinished(
				sessionId: Int,
				success: Boolean,
			) {
				logger.debug("onFinished: sessionId={}, success={}", sessionId, success)
				if (!isTrackedSession(sessionId)) {
					return
				}

				setSessionState(SessionState.Finished(sessionId = sessionId, isSuccess = success))
			}
		}

	private fun isTrackedSession(sessionId: Int): Boolean = (sessionState.value as? SessionState.InProgress)?.sessionId == sessionId

	private val _sessionState = MutableStateFlow<SessionState>(SessionState.Idle)

	/**
	 * The current state of the APK installation.
	 */
	val sessionState = _sessionState.asStateFlow()

	/**
	 * Sets the current state of the APK installation.
	 */
	fun setSessionState(newState: SessionState) {
		this._sessionState.update { newState }
	}

	/**
	 * Reset the state of the APK installation.
	 *
	 * Call this after handling [SessionState.Finished] state.
	 */
	fun resetState() {
		setSessionState(SessionState.Idle)
	}

	/**
	 * Installs the APK file.
	 *
	 * @param context The context.
	 * @param apk The APK file to install.
	 * @param beforeCommit see [ApkInstaller.installApk].
	 * @param onCommitFailed see [ApkInstaller.installApk].
	 */
	fun installApk(
		context: Context,
		apk: File,
		launchInDebugMode: Boolean,
		beforeCommit: ((sessionId: Int) -> Unit)? = null,
		onCommitFailed: ((sessionId: Int) -> Unit)? = null,
	) {
		packageInstaller = context.applicationContext.packageManager.packageInstaller
		packageInstaller.unregisterSessionCallback(callback)
		packageInstaller.registerSessionCallback(callback)

		viewModelScope.launch {
			val started =
				ApkInstaller.installApk(
					context,
					apk,
					launchInDebugMode,
					beforeCommit = beforeCommit,
					onCommitFailed = onCommitFailed,
				)
			if (!started) {
				setSessionState(SessionState.FailedToStart)
			}
		}
	}

	/**
	 * Reloads the installation status.
	 *
	 * @return The session ID if the installation is in progress, otherwise -1.
	 */
	fun reloadStatus(context: Context): Int {
		val state = sessionState.value
		val sessionId =
			when (state) {
				SessionState.Idle, SessionState.FailedToStart -> return -1
				is SessionState.InProgress -> state.sessionId
				is SessionState.Finished -> state.sessionId
			}

		if (sessionId == -1) {
			// we're in an invalid state here, fall back to idle state
			logger.debug(
				"Invalid package installer session ID: {}. Falling back to IDLE state.",
				sessionId,
			)
			setSessionState(SessionState.Idle)
			return -1
		}

		val packageInstaller = context.packageManager.packageInstaller
		val session = packageInstaller.mySessions.firstOrNull { it.sessionId == sessionId }
		if (session == null) {
			// our current session state refers to a non-existing session
			logger.debug(
				"PackageInstaller Session with ID {} not found. Falling back to IDLE state.",
				sessionId,
			)
			setSessionState(SessionState.Idle)
			return -1
		}

		if (!session.isActive) {
			// our current session state refers to a non-active session
			setSessionState(SessionState.Idle)
			logger.debug(
				"PackageInstaller Session with ID {} is not active. Falling back to IDLE state.",
				sessionId,
			)
			return -1
		}

		return sessionId
	}

	/**
	 * Destroys the APK installation session and drops the installer callback [installApk] registered.
	 */
	fun destroy(context: Context) {
		val packageInstaller = context.packageManager.packageInstaller
		// Before the session lookup: a finished or abandoned session leaves nothing to abandon,
		// but the callback is still registered with the installer, which outlives this view
		// model - it would keep firing into a dead one.
		try {
			packageInstaller.unregisterSessionCallback(callback)
		} catch (e: Exception) {
			logger.error("Failed to unregister the install session callback", e)
		}

		val sessionId = reloadStatus(context)
		if (sessionId == -1) {
			return
		}

		try {
			ApkInstaller.abandonSession(context, sessionId)
		} catch (e: Exception) {
			logger.error("Failed to abandon session with ID: {}", sessionId, e)
		} finally {
			setSessionState(SessionState.Idle)
		}
	}
}
