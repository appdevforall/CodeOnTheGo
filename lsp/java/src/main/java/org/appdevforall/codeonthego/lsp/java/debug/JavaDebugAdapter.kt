package org.appdevforall.codeonthego.lsp.java.debug

import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import com.sun.jdi.Bootstrap
import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.Location
import com.sun.jdi.ObjectCollectedException
import com.sun.jdi.ThreadReference
import com.sun.jdi.VMDisconnectedException
import com.sun.jdi.VirtualMachine
import com.sun.jdi.connect.TransportTimeoutException
import com.sun.jdi.event.BreakpointEvent
import com.sun.jdi.event.StepEvent
import com.sun.jdi.event.VMDisconnectEvent
import com.sun.jdi.request.EventRequest
import com.sun.jdi.request.StepRequest
import com.sun.tools.jdi.SocketListeningConnector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.lsp.api.ILanguageServerRegistry
import org.appdevforall.codeonthego.lsp.debug.DebugClientConnectionResult
import org.appdevforall.codeonthego.lsp.debug.DebugStop
import org.appdevforall.codeonthego.lsp.debug.IDebugAdapter
import org.appdevforall.codeonthego.lsp.debug.IDebugClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClient
import org.appdevforall.codeonthego.lsp.debug.RemoteClientCapabilities
import org.appdevforall.codeonthego.lsp.debug.events.BreakpointHitEvent
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointRequest
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointResponse
import org.appdevforall.codeonthego.lsp.debug.model.BreakpointResult
import org.appdevforall.codeonthego.lsp.debug.model.MethodBreakpoint
import org.appdevforall.codeonthego.lsp.debug.model.PositionalBreakpoint
import org.appdevforall.codeonthego.lsp.debug.model.StepRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.StepResponse
import org.appdevforall.codeonthego.lsp.debug.model.StepResult
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfoRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfoResponse
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfoResult
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListRequestParams
import org.appdevforall.codeonthego.lsp.debug.model.ThreadListResponse
import org.appdevforall.codeonthego.lsp.java.JavaLanguageServer
import org.appdevforall.codeonthego.lsp.java.debug.spec.BreakpointSpec
import org.appdevforall.codeonthego.lsp.java.debug.utils.asDepthInt
import org.appdevforall.codeonthego.lsp.java.debug.utils.asJdiInt
import org.appdevforall.codeonthego.lsp.java.debug.utils.asLspLocation
import org.appdevforall.codeonthego.lsp.java.debug.utils.inlineCallSiteLineOrNull
import org.appdevforall.codeonthego.lsp.java.debug.utils.isKotlinSource
import org.appdevforall.codeonthego.lsp.java.debug.utils.kotlinBinaryNamesOf
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.projects.api.ModuleProject
import org.appdevforall.codeonthego.utils.withStopWatch
import org.slf4j.LoggerFactory
import java.net.SocketException
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.time.Duration.Companion.seconds
import org.appdevforall.codeonthego.lsp.debug.events.StepEvent as LspStepEvent

/**
 * @author Akash Yadav
 */
internal class JavaDebugAdapter :
	IDebugAdapter,
	EventConsumer,
	AutoCloseable {
	private val vmm by lazy { Bootstrap.virtualMachineManager() }

	@VisibleForTesting
	internal val vms = CopyOnWriteArraySet<VmConnection>()
	private val adapterScope = CoroutineScope(Dispatchers.Default)

	// Guards which client owns the VMs: a stop or disconnect that arrives while a recreated editor
	// takes over goes to exactly one side of it. An attach may reach both: the new client shows the
	// VM, and the old one still releases its start gate. Clients are not called back under this lock,
	// except by takeOver.
	private val ownerLock = Any()

	private var listenerThread: JDWPListenerThread? = null
	private var _listenerState: ListenerState? = null

	val listenerState: ListenerState
		get() =
			checkNotNull(_listenerState) {
				"Listener state is not initialized"
			}

	override val isReady: Boolean
		get() = _listenerState?.isListening == true && listenerThread?.run { isAlive && !isInterrupted } == true

	companion object {
		private val logger = LoggerFactory.getLogger(JavaDebugAdapter::class.java)

		private val DEFAULT_CLASS_EXCLUSION_FILTERS =
			arrayOf(
				"java.*",
				"javax.*",
				"jdk.*",
				"com.sun.*",
				"sun.*",
				"kotlin.*",
				"kotlinx.*",
			)

		/**
		 * The most silent steps taken to leave one inlined body, after which the thread stops where
		 * it is. A bound is needed because an inlined body's length is the callee's, not the
		 * caller's, and a pathological one would otherwise hold the UI.
		 */
		private const val MAX_INLINE_STEPS = 64

		/** How long a VM that has ended may take to leave the list; its event takes milliseconds. */
		private val UNLIST_TIMEOUT = 2.seconds

		/** Key for the silent-step budget carried on a continuation [StepRequest]. */
		private const val INLINE_STEP_BUDGET = "inlineStepBudget"

		/**
		 * Get the current instance of the [JavaDebugAdapter].
		 */
		fun currentInstance(): JavaDebugAdapter? {
			val lsp = ILanguageServerRegistry.default.getServer(JavaLanguageServer.SERVER_ID)
			return ((lsp as? JavaLanguageServer?)?.debugAdapter as? JavaDebugAdapter?)
		}

		/**
		 * Get the current instance of the [JavaDebugAdapter], or throw an [IllegalStateException] if
		 * the current instance is `null`.
		 */
		inline fun requireInstance(
			message: () -> String = {
				"Unable to get current instance of JavaDebugAdapter"
			},
		): JavaDebugAdapter = checkNotNull(currentInstance(), message)
	}

	private fun connVm(): VmConnection {
		checkIsConnected()
		return this.vms.first()
	}

	private fun connVmOrNull(): VmConnection? = this.vms.firstOrNull()

	/**
	 * Get the connected VM.
	 */
	fun vm() = connVm().vm

	fun evalContext() = connVm().evalContext

	override suspend fun connectDebugClient(client: IDebugClient): DebugClientConnectionResult {
		// A recreated editor connects a new client. A new listener would get a new port, and an app
		// already told the old one could not connect, so hand the open listener over instead.
		val open = _listenerState
		if (open != null && isReady) {
			logger.debug("Reusing the JDWP listener at {} for a new client", open.listenAddress)
			takeOver(open, client)
			return DebugClientConnectionResult.Success
		}

		val listeningConnectors = vmm.listeningConnectors()
		listeningConnectors.forEach { conn ->
			logger.info("Listening connector: {}", conn.javaClass.canonicalName)
		}

		val connector =
			vmm.listeningConnectors().filterIsInstance<SocketListeningConnector>().firstOrNull()
		if (connector == null) {
			logger.error("No listening connectors found, or the connector is not a SocketListeningConnector")
			return DebugClientConnectionResult.Failure()
		}

		val args = connector.defaultArguments()
		args[JdwpOptions.CONNECTOR_PORT]!!.setValue(JdwpOptions.DEFAULT_JDWP_PORT.toString())
		args[JdwpOptions.CONNECTOR_TIMEOUT]!!.setValue(JdwpOptions.DEFAULT_JDWP_TIMEOUT.inWholeMilliseconds.toString())
		try {
			JdwpOptions.listenOnLoopback(args)
		} catch (e: IllegalStateException) {
			logger.error("Refusing to listen for JDWP connections off loopback", e)
			return DebugClientConnectionResult.Failure(cause = e)
		}

		logger.debug(
			"Starting JDWP listener. Arguments: {}",
			args.map { (_, value) -> "$value" }.joinToString(),
		)

		_listenerState?.invalidate()
		listenerThread?.interrupt()

		_listenerState =
			ListenerState(
				client = client,
				connector = connector,
				args = args,
			)

		val failure =
			withContext(Dispatchers.IO) {
				try {
					logger.debug("startListening")
					listenerState.startListening()
					null
				} catch (e: Throwable) {
					if (e is CancellationException) {
						throw e
					}
					logger.error("Failed to listen for incoming JDWP connections", e)
					return@withContext DebugClientConnectionResult.Failure(cause = e)
				}
			}

		if (failure != null) {
			return failure
		}

		listenerThread =
			JDWPListenerThread(
				_listenerState!!,
				this::onConnectedToVm,
			).also { thread -> thread.start() }
		return DebugClientConnectionResult.Success
	}

	/** Makes [client] the owner of the listener and of the VM already attached, if any (ADFA-7758). */
	@VisibleForTesting
	internal fun takeOver(
		listener: ListenerState,
		client: IDebugClient,
	) = synchronized(ownerLock) {
		// The same editor connecting again, after a rotation, already knows its VM.
		if (listener.client === client) return@synchronized
		listener.client = client
		vms.forEach { vm -> client.onTakeOver(vm.client, vm.stop) }
	}

	/** Records that [vm] stopped at [stop], and returns the client to tell. */
	private fun stopped(
		vm: VmConnection,
		stop: DebugStop,
	): IDebugClient =
		synchronized(ownerLock) {
			vm.stop = stop
			listenerState.client
		}

	@WorkerThread
	@Synchronized
	@VisibleForTesting
	internal fun onConnectedToVm(vm: VirtualMachine) {
		if (vms.isNotEmpty()) {
			// Only one VM is debugged at a time.
			logger.warn("Rejecting VM '{}': another VM is already attached", vm)
			reject(vm)
			return
		}

		// Before the VM is listed: a stranger must not make the app's own VM be refused as a second one.
		if (!listenerState.client.expectsVm(StartGateRelease.codes(vm))) {
			logger.warn("Rejecting VM '{}': no launch waits for it", vm)
			reject(vm)
			return
		}

		val client =
			RemoteClient(
				adapter = this,
				name = vm.name(),
				version = vm.version(),
				capabilities =
					RemoteClientCapabilities(
						breakpointSupport = true,
						stepSupport = true,
						threadInfoSupport = true,
						threadListSupport = true,
						suspensionSupport = true,
						killSupport = true,
					),
			)

		logger.debug("Connected to VM: {}", client)

		val threadState = ThreadState(vm = vm)

		val eventHandler =
			if (vm.canBeModified()) {
				EventHandler(
					vm = vm,
					threadState = threadState,
					stopOnVmStart = false,
					consumer = this,
				)
			} else {
				logger.warn("Not reading events from VM '{}' because it is read-only", vm.name())
				null
			}

		val vmConnection =
			VmConnection(
				client = client,
				vm = vm,
				threadState = threadState,
				eventHandler = eventHandler,
			)

		// Only the client's onAttach releases the app's start gate, so a failure on the way there
		// releases it here, or the app waits out the gate's cap.
		var attached = false
		try {
			// Start listening for events
			vmConnection.startEventHandler()

			// get initial threads AFTER we start listening for events so that we always have references
			// to all available threads
			threadState.initThreads()

			val owner =
				synchronized(ownerLock) {
					this.vms.add(vmConnection)
					this._listenerState!!.client
				}
			owner.onAttach(client)
			attached = true
		} finally {
			if (!attached) {
				// Left listed, the VM would make every later one be refused as a second VM.
				vms.remove(vmConnection)
				StartGateRelease.release(vm)
				try {
					// Also stops its event handler, and the dispose resumes whatever is still suspended.
					vmConnection.close()
				} catch (err: Throwable) {
					if (err !is VMDisconnectedException) {
						logger.error("Failed to dispose of VM '{}' after a failed attach", client.name, err)
					}
				}
			}
		}
	}

	// Released first, so the app does not sit out the start gate's cap.
	private fun reject(vm: VirtualMachine) {
		try {
			StartGateRelease.release(vm)
			vm.dispose()
		} catch (e: VMDisconnectedException) {
			logger.debug("Rejected VM already disconnected", e)
		}
	}

	override fun releaseStart(client: RemoteClient) {
		vms.firstOrNull { it.client === client }?.let { StartGateRelease.release(it.vm) }
	}

	override fun wakeForMessages(client: RemoteClient) {
		val vm = vms.firstOrNull { it.client === client }?.vm ?: return
		try {
			// An event would stop the woken threads again.
			val requests = vm.eventRequestManager()
			(requests.breakpointRequests() + requests.stepRequests() + requests.classPrepareRequests()).forEach { it.disable() }
			val woken = vm.allThreads().count(::wakeIfReceiver)
			logger.debug("Woke {} thread(s) of VM '{}' for its messages", woken, client.name)
		} catch (e: VMDisconnectedException) {
			logger.debug("VM '{}' already disconnected", client.name, e)
		}
	}

	private fun wakeIfReceiver(thread: ThreadReference): Boolean =
		try {
			// Each stop adds one to the count, and the thread goes on at zero.
			val stops = thread.suspendCount()
			(stops > 0 && receivesMessages(thread)).also { if (it) repeat(stops) { thread.resume() } }
		} catch (e: ObjectCollectedException) {
			logger.debug("A thread ended before it could be woken", e)
			false
		} catch (e: IncompatibleThreadStateException) {
			logger.debug("A thread went on before it could be woken", e)
			false
		}

	// Android delivers a message on a Binder thread, which hands it to the target runtime's own thread
	// (the name is a contract with its TargetRuntimeInstaller). A Binder thread that has frames is in a
	// call, maybe one to the app's own service or provider, and that code must not go on.
	private fun receivesMessages(thread: ThreadReference): Boolean {
		val name = thread.name()
		return name == "cotg-debug" || (name.startsWith("binder:", ignoreCase = true) && thread.frameCount() == 0)
	}

	override fun endClient(client: RemoteClient) {
		val vm = vms.firstOrNull { it.client === client } ?: return
		try {
			vm.vm.exit(1)
		} catch (e: VMDisconnectedException) {
			logger.debug("VM '{}' already disconnected", client.name, e)
		}
		// Its disconnect event unlists it, and the next VM is refused until then.
		val deadline = System.nanoTime() + UNLIST_TIMEOUT.inWholeNanoseconds
		while (vms.any { it === vm } && System.nanoTime() < deadline) Thread.sleep(10)
		// No event comes for a VM that was gone before it was listed, and left there it blocks every later one.
		if (vms.remove(vm)) logger.warn("VM '{}' was still listed after its end", client.name)
	}

	override fun disposeClient(client: RemoteClient) {
		val vm = vms.firstOrNull { it.client === client } ?: return
		try {
			vm.vm.dispose()
		} catch (e: VMDisconnectedException) {
			logger.debug("VM '{}' already disconnected", client.name, e)
		}
	}

	override suspend fun connectedRemoteClients(): Set<RemoteClient> = vms.map(VmConnection::client).toSet()

	override suspend fun suspendClient(client: RemoteClient) =
		doSuspensionIfEnabled(client) { vm ->
			// Set first, so a client taking over during the call never shows a paused app as running.
			val stop = vm.stop
			vm.stop = DebugStop.ByUser
			try {
				vm.vm.suspend()
				true
			} catch (e: Throwable) {
				vm.stop = stop
				logger.error("Failed to suspend VM '{}'", vm.client.name, e)
				false
			}
		} ?: false

	override suspend fun resumeClient(client: RemoteClient) =
		doSuspensionIfEnabled(client) { vm ->
			// Cleared first: a breakpoint hit as soon as the VM resumes sets it again.
			val stop = vm.stop
			vm.stop = null
			try {
				logger.debug("resuming client: {}", client.name)
				vm.evalContext.cancelAllPending()
				vm.vm.resume()
				true
			} catch (e: Throwable) {
				vm.stop = stop
				logger.error("Failed to suspend VM '{}'", vm.client.name, e)
				false
			}
		} ?: false

	private suspend inline fun <T> doSuspensionIfEnabled(
		client: RemoteClient,
		crossinline action: (VmConnection) -> T,
	): T? =
		withContext(Dispatchers.IO) {
			val vm = connVm()

			check(vm.client == client) {
				"Received request to suspend client=$client, but the current client is ${vm.client}"
			}

			if (!vm.isHandlingEvents || !vm.client.capabilities.suspensionSupport) {
				logger.debug("Suspension support is not enabled, or the VM is not handling events")
				return@withContext null
			}

			action(vm)
		}

	override suspend fun killClient(client: RemoteClient) =
		withContext(Dispatchers.IO) {
			val vm = connVm()

			check(vm.client == client) {
				"Received request to kill client=$client, but the current client is ${vm.client}"
			}

			if (!vm.isHandlingEvents || !vm.client.capabilities.suspensionSupport) {
				logger.debug("Restart support is not enabled, or the VM is not handling events")
				return@withContext false
			}

			return@withContext try {
				vm.vm.exit(1)
				true
			} catch (e: Throwable) {
				logger.error("Failed to kill client: {}", client.name, e)
				false
			}
		}

	override suspend fun setBreakpoints(request: BreakpointRequest): BreakpointResponse =
		withContext(Dispatchers.IO) {
			val vm = connVm()

			check(vm.client == request.remoteClient) {
				"Received request to set breakpoints in client=${request.remoteClient}, but the current client is ${vm.client}"
			}

			if (!vm.isHandlingEvents || !vm.client.capabilities.breakpointSupport) {
				// we're not handling events from the VM, or the VM does not support adding breakpoints
				logger.warn("Breakpoint support is not enabled, or the VM is not handling events")
				return@withContext BreakpointResponse.EMPTY
			}

			val specList = vm.eventRequestSpecList!!
			val allSpecs =
				specList
					.eventRequestSpecs()
					.filterIsInstance<BreakpointSpec>()

			allSpecs.forEach { spec ->
				try {
					// delete() removes the spec from the list as well as retiring its requests;
					// remove() alone leaves it in requestSpecs, which only ever grew.
					specList.delete(spec)
				} catch (e: Throwable) {
					logger.error("failed to remove breakpoint {}", spec)
				}
			}

			return@withContext BreakpointResponse(
				request.breakpoints.map { breakpoint ->
					logger.debug("add breakpoint {}", breakpoint)

					val sourcePath = Paths.get(breakpoint.source.path)
					val qualifiedNames =
						if (isKotlinSource(breakpoint.source.path)) {
							kotlinBinaryNamesOf(sourcePath)
						} else {
							ProjectManagerImpl
								.getInstance()
								.workspace
								?.subProjects
								?.filterIsInstance<ModuleProject>()
								?.firstNotNullOfOrNull { module ->
									module.compileJavaSourceClasses
										.findSource(sourcePath)
										?.qualifiedName
								}?.let(::listOf) ?: emptyList()
						}

					logger.debug("qualified names: {}", qualifiedNames)

					val spec =
						when (breakpoint) {
							is PositionalBreakpoint -> {
								specList.createBreakpoint(
									source = breakpoint.source,
									// +1 because we receive 0-indexed line numbers from the IDE
									// while JDI expects 1-index line numbers
									lineNumber = breakpoint.line + 1,
									qualifiedNames = qualifiedNames,
									suspendPolicy = breakpoint.suspendPolicy.asJdiInt(),
								)
							}

							is MethodBreakpoint -> {
								specList.createBreakpoint(
									source = breakpoint.source,
									methodId = breakpoint.methodId,
									methodArgs = breakpoint.methodArgs,
									qualifiedNames = qualifiedNames,
									suspendPolicy = breakpoint.suspendPolicy.asJdiInt(),
								)
							}

							else -> {
								throw IllegalArgumentException("Unsupported breakpoint type: $breakpoint")
							}
						}

					val result =
						kotlin.runCatching {
							specList.addEagerlyResolve(spec, rethrow = true)
						}

					val failure = result.exceptionOrNull()
					val resolveSuccess = result.getOrDefault(false)

					when {
						resolveSuccess && spec.isResolved -> {
							BreakpointResult.Success(
								breakpoint,
								false,
							)
						}

						resolveSuccess && !spec.isResolved -> {
							BreakpointResult.Success(
								breakpoint,
								true,
							)
						}

						else -> {
							BreakpointResult.Failure(breakpoint, failure)
						}
					}
				},
			)
		}

	override suspend fun step(request: StepRequestParams): StepResponse =
		withContext(Dispatchers.IO) {
			logger.debug("step: {}", request)

			val vm = connVm()

			check(vm.client == request.remoteClient) {
				"Received request to step in client=${request.remoteClient}, but the current client is ${vm.client}"
			}

			if (!vm.isHandlingEvents || !vm.client.capabilities.stepSupport) {
				// we're not handling events from the VM, or the VM does not support adding breakpoints
				return@withContext StepResponse(StepResult.Failure("Step support is not enabled"))
			}

			val suspendedThread =
				vm.threadState.current
					?: return@withContext StepResponse(StepResult.Failure("No thread is currently suspended"))

			// Verify thread is actually suspended
			val suspendCount = suspendedThread.thread.suspendCount()
			logger.debug("Thread {} suspend count: {}", suspendedThread.thread.name(), suspendCount)

			if (suspendCount == 0) {
				return@withContext StepResponse(StepResult.Failure("Thread is not suspended"))
			}

			logger.debug("Step {} thread {}", request.type, suspendedThread.thread.name())

			val req =
				createStepRequest(
					vm = vm.vm,
					thread = suspendedThread.thread,
					depth = request.type.asDepthInt(),
					suspendPolicy = EventRequest.SUSPEND_ALL,
					countFilter = request.countFilter,
				)

			req.enable()
			vm.evalContext.cancelPendingForThread(suspendedThread.thread)
			// The stop and the step event both suspend every thread (SUSPEND_ALL). Resuming only
			// this thread left the others one count up per step, so the user's Resume never freed
			// them and the app hung (ADFA-7162 F13). Resume the VM, as jdb does.
			val stop = vm.stop
			vm.stop = null
			try {
				vm.vm.resume()
			} catch (e: Throwable) {
				vm.stop = stop
				throw e
			}
			vm.threadState.invalidateAll()

			return@withContext StepResponse(StepResult.Success)
		}

	override suspend fun threadInfo(request: ThreadInfoRequestParams): ThreadInfoResponse {
		val vm = connVm()

		check(vm.client == request.remoteClient) {
			"Received request for thread info from client=${request.remoteClient}, but the current client is ${vm.client}"
		}

		if (!vm.isHandlingEvents || !vm.client.capabilities.threadInfoSupport) {
			return ThreadInfoResponse(ThreadInfoResult.Failure("ThreadInfo support is not enabled"))
		}

		val threadInfo = vm.threadState.getThreadInfo(request.threadId)
		if (threadInfo != null) {
			return ThreadInfoResponse(ThreadInfoResult.Success(threadInfo.asLspModel()))
		}

		return ThreadInfoResponse(ThreadInfoResult.Failure())
	}

	override suspend fun allThreads(request: ThreadListRequestParams): ThreadListResponse =
		withContext(Dispatchers.IO) {
			val vm =
				connVmOrNull() ?: return@withContext ThreadListResponse(
					threads = emptyList(),
				)

			check(vm.client == request.remoteClient) {
				"Received request to list threads in client=${request.remoteClient}, but the current client is ${vm.client}"
			}

			if (!vm.isHandlingEvents || !vm.client.capabilities.threadListSupport) {
				return@withContext ThreadListResponse(emptyList())
			}

			return@withContext withStopWatch("create thread list") {
				ThreadListResponse(
					threads =
						vm.threadState.threads.map { thread ->
							LspThreadInfo(thread)
						},
				)
			}
		}

	private fun createStepRequest(
		vm: VirtualMachine,
		thread: ThreadReference,
		depth: Int,
		suspendPolicy: Int,
		countFilter: Int,
	): StepRequest {
		clearPreviousStep(vm, thread)

		val req =
			vm.eventRequestManager().createStepRequest(
				thread,
				StepRequest.STEP_LINE,
				depth,
			)

		for (pattern in DEFAULT_CLASS_EXCLUSION_FILTERS) {
			req.addClassExclusionFilter(pattern)
		}

		req.setSuspendPolicy(suspendPolicy)
		req.addCountFilter(countFilter)
		return req
	}

	private fun clearPreviousStep(
		vm: VirtualMachine,
		thread: ThreadReference,
	) {
		val reqMgr = vm.eventRequestManager()
		for (stepReq in reqMgr.stepRequests()) {
			if (stepReq.thread() == thread) {
				stepReq.disable()
				reqMgr.deleteEventRequest(stepReq)
			}
		}
	}

	override fun breakpointEvent(e: BreakpointEvent) {
		e.virtualMachine().checkIsCurrentVm()

		val vm = connVm()
		val location = e.location()
		val thread = e.thread()

		logger.debug(
			"breakpoint hit in thread {} at {} (suspendCount={})",
			thread.name(),
			location,
			thread.suspendCount(),
		)

		val stop = DebugStop.At(thread.uniqueID().toString(), location.asLspLocation())
		stopped(vm, stop).onBreakpointHit(
			event =
				BreakpointHitEvent(
					remoteClient = vm.client,
					location = stop.location,
					threadId = stop.threadId,
				),
		)
	}

	override fun stepEvent(e: StepEvent): Boolean {
		logger.debug("stepEvent: {}", e)
		e.virtualMachine().checkIsCurrentVm()

		val vm = connVm()
		val location = e.location()
		val thread = e.thread()

		if (stepOnThroughInlinedBody(vm.vm, e, location, thread)) {
			return false
		}

		val stop = DebugStop.At(thread.uniqueID().toString(), location.asLspLocation())
		stopped(vm, stop).onStep(
			event =
				LspStepEvent(
					remoteClient = vm.client,
					location = stop.location,
					threadId = stop.threadId,
				),
		)

		return true
	}

	/**
	 * Step on without reporting when a step lands inside a body inlined from elsewhere.
	 *
	 * An inline function's body compiles into its caller, so line stepping walks it one line at a
	 * time and every one of those lines is a position the user never wrote. Continuing until the
	 * thread leaves the inlined region is what makes Step Over cost one press per call rather than
	 * one per line of the callee.
	 *
	 * The continuation is always [StepRequest.STEP_OVER] whatever the user asked for, because an
	 * inlined body has no frame of its own and [StepRequest.STEP_OUT] would pop the caller's real
	 * frame on every iteration. Returning `false` leaves the resume to [EventHandler], so each silent
	 * iteration's suspend is matched by the resume of the same event set rather than accumulating a
	 * VM-wide count that only the user's Resume could pay off. The budget rides on the request rather
	 * than on the adapter, so two threads stepping at once cannot spend each other's.
	 *
	 * The policy stays [EventRequest.SUSPEND_ALL]: [EventHandler] records the suspended thread only
	 * for a set with that policy, so a continuation that suspended just the event thread would leave
	 * `threadState.current` null and every later [step] would fail with "No thread is currently
	 * suspended".
	 *
	 * A [StepRequest.STEP_INTO] is left alone: the user asked to enter the callee, and for an inline
	 * function the body is the callee. Skipping it would make an `inline fun` undebuggable, since a
	 * breakpoint on its body does not bind at the inlined call sites either.
	 *
	 * @return whether a continuation was issued, in which case nothing is reported to the client.
	 */
	private fun stepOnThroughInlinedBody(
		vm: VirtualMachine,
		e: StepEvent,
		location: Location,
		thread: ThreadReference,
	): Boolean {
		if ((e.request() as? StepRequest)?.depth() == StepRequest.STEP_INTO) {
			return false
		}

		if (location.inlineCallSiteLineOrNull() == null) {
			return false
		}

		val taken = (e.request().getProperty(INLINE_STEP_BUDGET) as? Int) ?: 0
		if (taken >= MAX_INLINE_STEPS) {
			logger.warn("Stopping in an inlined body after {} steps at {}", taken, location)
			return false
		}

		val req =
			createStepRequest(
				vm = vm,
				thread = thread,
				depth = StepRequest.STEP_OVER,
				suspendPolicy = EventRequest.SUSPEND_ALL,
				countFilter = 1,
			)

		req.putProperty(INLINE_STEP_BUDGET, taken + 1)
		req.enable()
		return true
	}

	override fun vmDisconnectEvent(e: VMDisconnectEvent) {
		logger.debug("vmDisconnectedEvent: {}", e)
		if (!isConnected()) {
			logger.warn("Got VM disconnect event when not connected")
			return
		}

		e.virtualMachine().checkIsCurrentVm()
		val vm = connVm()

		// Unlisted before the client hears of it: a Restart waits for the client to be detached and
		// starts the next VM at once, and that one is refused while this one is still listed.
		val owner =
			synchronized(ownerLock) {
				vms.remove(vm)
				_listenerState?.client
			}

		try {
			// notify client that the VM has disconnected
			owner?.onDisconnect(vm.client)
		} catch (err: Throwable) {
			logger.error("Failed to notify client of VM disconnect", err)
		}

		try {
			vm.close()
		} catch (err: Throwable) {
			if (err !is VMDisconnectedException) {
				logger.error("Failed to disconnect from VM '{}'", vm.client.name, err)
			}
		}
	}

	override fun close() {
		logger.debug("close")
		try {
			_listenerState?.invalidate()
			listenerThread?.interrupt()
		} catch (err: Throwable) {
			logger.error("Unable to stop VM connection listener", err)
		}

		adapterScope.launch(Dispatchers.IO) {
			while (vms.isNotEmpty()) {
				val vm = vms.first()
				try {
					vm.close()
				} catch (err: Throwable) {
					logger.error("Failed to disconnect from VM '{}'", vm.client.name, err)
				} finally {
					vms.remove(vm)
				}
			}
		}
	}

	private fun isConnected() = vms.isNotEmpty()

	private fun checkIsConnected() =
		check(isConnected()) {
			"No connected VMs"
		}

	private fun VirtualMachine.checkIsCurrentVm() {
		checkIsConnected()
		check(this == connVm().vm) {
			"Received event from VM that is not connected to this adapter"
		}
	}
}

internal class JDWPListenerThread(
	private val listenerState: ListenerState,
	private val onConnect: (VirtualMachine) -> Unit,
) : Thread("JDWPListenerThread") {
	companion object {
		private val logger = LoggerFactory.getLogger(JDWPListenerThread::class.java)
	}

	override fun run() {
		logger.debug("run::start")
		if (!listenerState.isListening && !listenerState.isInvalidated) {
			logger.warn(
				"Listener should've been listening at this point, but it's not. " +
					"Trying to start listening...",
			)
			listenerState.startListening()
		}

		while (isAlive && !isInterrupted) {
			try {
				logger.debug("Waiting for VM connection")
				val client = listenerState.accept()
				logger.debug("client: {}", client)

				onConnect(client)
			} catch (_: TransportTimeoutException) {
				logger.warn("Timeout waiting for VM connection")
			} catch (e: SocketException) {
				val cause = e.cause
				if (cause is ErrnoException && cause.errno == OsConstants.EINVAL) {
					logger.warn("JDWP socket closed. Aborting listener.")
					break
				} else {
					logger.error("An error occurred while listening for VM connections", e)
				}
			} catch (err: Throwable) {
				logger.error("An error occurred while listening for VM connections", err)
			}
		}

		logger.debug("run::end")
	}
}
