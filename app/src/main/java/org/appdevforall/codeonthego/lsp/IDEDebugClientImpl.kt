package org.appdevforall.codeonthego.lsp

import android.annotation.SuppressLint
import android.widget.RemoteViews.RemoteView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.debug.DebugLauncher
import org.appdevforall.codeonthego.debug.DebugSession
import org.appdevforall.codeonthego.debug.TargetRuntimeMessages
import org.appdevforall.codeonthego.eventbus.events.EventReceiver
import org.appdevforall.codeonthego.eventbus.events.editor.DocumentChangeEvent
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.debug.DebugStop
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import org.appdevforall.codeonthego.lsp.debug.IDebugEventHandler
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.events.BreakpointHitEvent
import org.appdevforall.codeonthego.lsp.debug.events.StepEvent
import org.appdevforall.codeonthego.lsp.debug.launchStartBreakpoints
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointRequest
import org.appdevforall.codeonthego.lsp.debug.model.LocatableEvent
import org.appdevforall.codeonthego.lsp.debug.model.Location
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.lsp.debug.model.StepType
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListRequestParams
import org.appdevforall.codeonthego.models.Position
import org.appdevforall.codeonthego.models.Range
import org.appdevforall.codeonthego.viewmodel.DebuggerConnectionState
import org.appdevforall.codeonthego.viewmodel.DebuggerViewModel
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * @author Akash Yadav
 */
class IDEDebugClientImpl(
	private val viewModel: DebuggerViewModel,
) : IDebugClient,
	IDebugEventHandler,
	EventReceiver {
	private val logger = LoggerFactory.getLogger(IDEDebugClientImpl::class.java)

	@OptIn(DelicateCoroutinesApi::class)
	private val clientContext = newFixedThreadPoolContext(4, "IDEDebugClient")
	private val clientScope = CoroutineScope(clientContext + SupervisorJob())
	private val clients = CopyOnWriteArraySet<RemoteClient>()

	/** The launch of the app debugged here. An app that hangs can go long after the next one was launched. */
	private var session: DebugSession? = null
	val breakpoints = BreakpointHandler()
	private val threadInfoJob = AtomicReference<Job?>(null)

	companion object {
		@JvmStatic
		fun getInstance() = Lookup.getDefault().lookup(IDEDebugClientImpl::class.java)

		@JvmStatic
		fun requireInstance() =
			checkNotNull(getInstance()) {
				"Cannot lookup IDEDebugClientImpl"
			}
	}

	val connectionStateFlow: StateFlow<DebuggerConnectionState>
		get() = viewModel.connectionState

	var connectionState: DebuggerConnectionState
		get() = viewModel.connectionState.value
		private set(value) {
			logger.debug("move to connection state: {}", value)
			viewModel.setConnectionState(value)
		}

	private val newStop = AtomicBoolean(false)

	/**
	 * True once for each breakpoint hit or step. A recreated editor sees the same stop again but gets
	 * false, so it is not brought to the front: that second resume lands while the project opens and
	 * can leave the editor showing a build that never ends (ADFA-7758).
	 */
	fun consumeNewStop() = newStop.getAndSet(false)

	// Before the state: the editor reads this when the state changes. A step that ends on a breakpoint
	// brings two events for one stop; marking the second would outlast the editor's one read.
	private fun markNewStop() {
		if (connectionState != DebuggerConnectionState.AWAITING_BREAKPOINT) newStop.set(true)
	}

	val debugeePackage: String
		get() = viewModel.debugeePackage

	internal val requireClient: RemoteClient
		get() = checkNotNull(clientOrNull)

	internal val clientOrNull: RemoteClient?
		get() = clients.firstOrNull()

	/**
	 * Returns true if the client is connected.
	 *
	 * @return `true` if the client is connected, `false` otherwise.
	 */
	fun isVmConnected() = connectionState >= DebuggerConnectionState.ATTACHED

	/**
	 * Returns true if the client is connected and suspended.
	 *
	 * The VM may or may not be able to view/alter its state. Check [connectionState]
	 * to get the actual state.
	 *
	 * @return `true` if the client is connected and suspended, `false` otherwise.
	 */
	fun isVmSuspended() = connectionState >= DebuggerConnectionState.SUSPENDED

	fun suspendVm() =
		withClient("suspend vm") { client ->
			if (!client.capabilities.suspensionSupport) {
				logger.error("Remote client does not support suspending")
				return@withClient
			}

			if (isVmSuspended()) {
				logger.warn("Ignoring attempt to suspend VM when it is already suspended")
				return@withClient
			}

			logger.debug("suspending client: {}", client.name)
			clientScope.launch {
				if (client.adapter.suspendClient(client)) {
					connectionState = DebuggerConnectionState.SUSPENDED
					launchUpdateThreadInfo(client)
				}
			}
		}

	fun resumeVm() =
		withClient("resume vm") { client ->
			if (!client.capabilities.suspensionSupport) {
				logger.error("Remote client does not support resuming")
				return@withClient
			}

			if (!isVmSuspended()) {
				logger.warn("Ignoring attempt to resume VM when it is not suspended")
				return@withClient
			}

			logger.debug("resuming client: {}", client.name)
			// Mark running before resuming: a breakpoint hit as soon as the VM resumes
			// must not be overwritten by this call completing afterwards.
			val previousState = connectionState
			connectionState = DebuggerConnectionState.ATTACHED
			breakpoints.unhighlightHighlightedLocation()
			launchUpdateThreadInfo(client)
			clientScope.launch {
				val resumed =
					try {
						client.adapter.resumeClient(client)
					} catch (e: CancellationException) {
						throw e
					} catch (e: Exception) {
						logger.error("Failed to resume client", e)
						false
					}
				if (!resumed && connectionState == DebuggerConnectionState.ATTACHED) {
					connectionState = previousState
					launchUpdateThreadInfo(client)
				}
			}
		}

	/**
	 * Lets a paused app receive CoGo's message to exit, while its own code stays where it stopped. Blocks
	 * on JDWP: call it off the main thread.
	 */
	fun wakeForMessages() {
		val client = clientOrNull ?: return
		client.adapter.wakeForMessages(client)
	}

	/** Ends the app's process, paused or not, and none of its code goes on. Blocks on JDWP: call it off the main thread. */
	fun endVm() {
		val client = clientOrNull ?: return
		client.adapter.endClient(client)
		// A no-op after the VM's disconnect event. Left attached, a client keeps the next one out.
		onDisconnect(client)
	}

	fun killVm() =
		withClient("kill vm") { client ->
			if (!client.capabilities.killSupport) {
				logger.error("Remote client does not support killing debug application")
				return@withClient
			}

			logger.debug("killing client: {}", client.name)
			clientScope.launch { client.adapter.killClient(client) }
		}

	fun stepOver() = doStep(type = StepType.Over)

	fun stepInto() = doStep(type = StepType.Into)

	fun stepOut() = doStep(type = StepType.Out)

	private inline fun withClient(
		action: String,
		block: (RemoteClient) -> Unit,
	) {
		clientOrNull?.also(block)
			?: logger.error("Cannot perform $action action. Not connected to a remote client.")
	}

	private fun doStep(
		type: StepType,
		countFilter: Int = 1,
	) = withClient("step $type") { client ->
		if (!client.capabilities.stepSupport) {
			logger.error("Remote client does not support stepping")
			return@withClient
		}

		cancelThreadInfoJob()
		val previousState = connectionState
		connectionState = DebuggerConnectionState.ATTACHED
		breakpoints.unhighlightHighlightedLocation()

		clientScope.launch {
			val params =
				StepRequestParams(
					remoteClient = client,
					type = type,
					countFilter = countFilter,
				)

			val result =
				try {
					client.adapter.step(params).result
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					logger.error("Failed to perform step action", e)
					null
				}
			if (result != StepResult.Success) {
				logger.error("Failed to perform step action, result={}", result)
				// VM did not move: undo the optimistic ATTACHED unless a stop event already replaced it.
				if (connectionState == DebuggerConnectionState.ATTACHED) {
					connectionState = previousState
					launchUpdateThreadInfo(client)
				}
			}
		}
	}

	// Its VM kept the breakpoints of the client before this one.
	@Volatile
	private var takenOver: RemoteClient? = null

	init {
		register()
		var areStored = true
		breakpoints.begin { breakpoints ->
			// The first call brings the stored breakpoints. Setting them replaces each one, and a running
			// app could pass a breakpoint meanwhile.
			val skip = areStored && takenOver != null && clientOrNull == takenOver
			areStored = false
			if (skip) return@begin

			// if we're already connected to a client, update the client as well
			clientOrNull?.also { client ->
				if (!client.capabilities.breakpointSupport) {
					logger.error("Remote client does not support breakpoints")
					return@also
				}

				clientScope.launch {
					clientOrNull?.also { client ->
						val response =
							client.adapter.setBreakpoints(
								BreakpointRequest(
									remoteClient = client,
									breakpoints = breakpoints,
								),
							)

						logger.debug("breakpoint result: {}", response.results)
					} ?: logger.info("client ${client.name} disconnected while updating breakpoints")
				}
			} ?: logger.info("deferring breakpoint update, no clients connected")
		}
	}

	@SuppressLint("ImplicitSamInstance")
	@Suppress("UNUSED")
	@Subscribe(threadMode = ThreadMode.ASYNC)
	fun onContentChange(event: DocumentChangeEvent) {
		clientScope.launch { breakpoints.change(event) }
	}

	fun toggleBreakpoint(
		file: File,
		line: Int,
	) {
		clientScope.launch { breakpoints.toggle(file, line) }
	}

	override fun onBreakpointHit(event: BreakpointHitEvent) {
		logger.debug("onBreakpointHit: {}", event)

		markNewStop()
		connectionState = DebuggerConnectionState.AWAITING_BREAKPOINT
		launchUpdateThreadInfo(event.remoteClient, event.threadId) { openLocation(event) }
	}

	override fun onStep(event: StepEvent) {
		logger.debug("onStep: {}", event)

		markNewStop()
		connectionState = DebuggerConnectionState.AWAITING_BREAKPOINT
		launchUpdateThreadInfo(event.remoteClient, event.threadId) { openLocation(event) }
	}

	// Attach and disconnect come on different threads; a disconnect while a VM is being accepted
	// must still end its session.
	private val attachLock = Any()

	override fun expectsVm(startCodes: Set<Long>) = DebugLauncher.current?.expects(startCodes) == true

	override fun onStrangerCutOff(port: Int) = DebugLauncher.onStrangerCutOff(port)

	// Only while the app is held: Android ends an app that it froze itself and that then gets a call.
	override fun onCommand() {
		if (DebugLauncher.current?.isHeld == true) TargetRuntimeMessages.wakeApp()
	}

	override fun onAttach(client: RemoteClient) = synchronized(attachLock) { attach(client) }

	private fun attach(client: RemoteClient) {
		logger.debug("onAttach: client={}", client)

		if (client in clients || DebugLauncher.current?.onVmAttached() == false) {
			// Not the VM that a launch waits for (it came too late, or is a second one): let it go on
			// and detach. Never leave an app waiting at the start gate.
			logger.info("Not debugging VM '{}'", client.name)
			client.adapter.releaseStart(client)
			clientScope.launch(Dispatchers.IO) { client.adapter.disposeClient(client) }
			return
		}

		session = DebugLauncher.current
		clients += client
		restoreDebugeePackage()
		connectionState = DebuggerConnectionState.ATTACHED
		breakpoints.unhighlightHighlightedLocation()
		launchUpdateThreadInfo(client)

		// The app waits at the target runtime's start gate until this releases it.
		clientScope.launchStartBreakpoints(client) { breakpoints.allBreakpoints }
	}

	override fun onTakeOver(
		client: RemoteClient,
		stop: DebugStop?,
	) = synchronized(attachLock) {
		logger.debug("onTakeOver: client={}, stop={}", client, stop)

		// Before the client: the stored breakpoints may load now, and the VM has them already.
		takenOver = client
		session = DebugLauncher.current
		clients += client
		restoreDebugeePackage()
		when (stop) {
			null -> {
				connectionState = DebuggerConnectionState.ATTACHED
				launchUpdateThreadInfo(client)
			}

			DebugStop.ByUser -> {
				connectionState = DebuggerConnectionState.SUSPENDED
				launchUpdateThreadInfo(client)
			}

			is DebugStop.At -> {
				connectionState = DebuggerConnectionState.AWAITING_BREAKPOINT
				launchUpdateThreadInfo(client, stop.threadId) { openLocation(stop.location) }
			}
		}
	}

	// The view model of a recreated editor starts without the package that Restart launches.
	private fun restoreDebugeePackage() {
		if (viewModel.debugeePackage.isEmpty()) {
			DebugLauncher.currentPackage?.let { viewModel.debugeePackage = it }
		}
	}

	override fun onDisconnect(client: RemoteClient) = synchronized(attachLock) { disconnect(client) }

	private fun disconnect(client: RemoteClient) {
		logger.debug("onDisconnect: client={}", client)
		if (client !in clients) {
			// The VM of an editor that Android has destroyed: its stops came to this one, so its end does too.
			if (clients.isEmpty() && connectionState != DebuggerConnectionState.DETACHED) {
				breakpoints.unhighlightHighlightedLocation()
				connectionState = DebuggerConnectionState.DETACHED
			}
			return
		}
		session?.onVmDisconnected()
		if (session === DebugLauncher.current) TargetRuntimeMessages.forgetApp()
		breakpoints.unhighlightHighlightedLocation()
		clients -= client
		connectionState = DebuggerConnectionState.DETACHED
		launchUpdateThreadInfo(client)
	}

	private fun launchUpdateThreadInfo(
		client: RemoteClient,
		selectedThreadId: String? = null,
		then: suspend () -> Unit = {},
	) {
		// Swap before starting so the previous job is cancelled before the new one runs.
		val job =
			clientScope.launch(start = CoroutineStart.LAZY) {
				updateThreadInfo(client, selectedThreadId)
				then()
			}
		threadInfoJob.getAndSet(job)?.cancel()
		job.start()
	}

	private fun cancelThreadInfoJob() {
		threadInfoJob.getAndSet(null)?.cancel()
	}

	suspend fun updateThreadInfo(
		client: RemoteClient,
		selectedThreadId: String? = null,
	) {
		val adapter = client.adapter
		var selectedThreadIndex = -1
		val threads =
			when (connectionState) {
				DebuggerConnectionState.DETACHED,
				DebuggerConnectionState.ATTACHED,
				-> {
					emptyList()
				}

				DebuggerConnectionState.SUSPENDED,
				DebuggerConnectionState.AWAITING_BREAKPOINT,
				-> {
					val threadResponse =
						adapter.allThreads(
							ThreadListRequestParams(
								remoteClient = client,
							),
						)

					val threads = threadResponse.threads
					if (threads.isEmpty()) {
						logger.error("Failed to get info about active threads in VM: {}", client.name)
					} else if (selectedThreadId != null) {
						selectedThreadIndex =
							threads.indexOfFirst {
								it.descriptor().id == selectedThreadId
							}
					}

					threads
				}
			}

		if (threads.isNotEmpty() && selectedThreadIndex < 0) {
			selectedThreadIndex = 0
		}

		viewModel.setThreads(threads, selectedThreadIndex)
	}

	private suspend fun openLocation(event: LocatableEvent) = openLocation(event.location)

	private suspend fun openLocation(location: Location) {
		val file = location.source.path
		val position = Position(location.line, 0)

		val targetFile = File(file)
		if (!targetFile.isFile) {
			logger.debug("Skipping openLocation for non-existent source file: {}", file)
			breakpoints.unhighlightHighlightedLocation()
			return
		}

		if (!IDELanguageClientImpl.isInitialized()) {
			logger.error("Cannot open {}:{} because language client is not initialized", file, position.line)
			return
		}

		val activity = IDELanguageClientImpl.getInstance().activity

		if (activity == null) {
			logger.error("Cannot open {}:{} because activity is null", file, position.line)
			return
		}

		breakpoints.highlightLocation(file, position.line)

		withContext(Dispatchers.Main.immediate) {
			// A recreated editor reopens its saved tabs, and would select one of them over this file.
			activity.awaitTabRestore()
			activity.openFileAndSelect(
				file = targetFile,
				selection =
					Range(
						start = position,
						end = position,
					),
			)
		}
	}
}
