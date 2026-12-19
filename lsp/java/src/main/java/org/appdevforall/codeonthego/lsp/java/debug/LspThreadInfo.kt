package org.appdevforall.codeonthego.lsp.java.debug

import com.sun.jdi.AbsentInformationException
import com.sun.jdi.IncompatibleThreadStateException
import com.sun.jdi.InvalidStackFrameException
import com.sun.jdi.Location
import com.sun.jdi.Method
import com.sun.jdi.ObjectCollectedException
import com.sun.jdi.StackFrame
import com.sun.jdi.ThreadReference
import com.sun.jdi.VMDisconnectedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.lsp.debug.model.PrimitiveKind
import org.appdevforall.codeonthego.lsp.debug.model.PrimitiveValue
import org.appdevforall.codeonthego.lsp.debug.model.StackFrameDescriptor
import org.appdevforall.codeonthego.lsp.debug.model.ThreadDescriptor
import org.appdevforall.codeonthego.lsp.debug.model.ThreadState
import org.appdevforall.codeonthego.lsp.debug.model.Value
import org.appdevforall.codeonthego.lsp.debug.model.Variable
import org.appdevforall.codeonthego.lsp.debug.model.VariableKind
import org.appdevforall.codeonthego.lsp.java.debug.utils.isOpaque
import org.appdevforall.codeonthego.lsp.java.debug.utils.isSyntheticKotlinLocal
import org.appdevforall.codeonthego.lsp.java.debug.utils.kotlinDisplayName
import org.appdevforall.codeonthego.lsp.java.debug.utils.kotlinLambdaScopes
import org.appdevforall.codeonthego.lsp.java.debug.utils.lineNumberInKotlin
import org.appdevforall.codeonthego.lsp.java.debug.utils.sourceNameInKotlinOrNull
import org.slf4j.LoggerFactory
import org.appdevforall.codeonthego.lsp.debug.model.StackFrame as LspStackFrame
import org.appdevforall.codeonthego.lsp.debug.model.ThreadInfo as LspThreadInfo
import org.appdevforall.codeonthego.lsp.debug.model.ThreadState as LspThreadState
import org.appdevforall.codeonthego.lsp.debug.model.Variable as LspVariable

class JavaStackFrame(
	val thread: ThreadReference,
	val frame: StackFrame,
	val location: Location = frame.location(),
	val method: Method? = location.method(),
	val sourceName: String = location.sourceNameInKotlinOrNull() ?: "<unknown>",
	val lineNumber: Long = location.lineNumberInKotlin().toLong(),
) : LspStackFrame {
	companion object {
		private val logger = LoggerFactory.getLogger(JavaStackFrame::class.java)
	}

	private lateinit var cachedVariables: List<AbstractJavaVariable<*>>

	override suspend fun descriptor() =
		withContext(Dispatchers.IO) {
			val method =
				checkNotNull(method) {
					"Method not found for location: $location"
				}

			StackFrameDescriptor(
				method = method.name(),
				methodSignature = method.signature(),
				sourceFile = sourceName,
				lineNumber = lineNumber,
			)
		}

	override suspend fun getVariables(): List<LspVariable<*>> {
		if (!::cachedVariables.isInitialized) {
			cachedVariables = JavaDebugAdapter.requireInstance().evalContext().evaluate(thread) {
				if (method?.isOpaque == true) {
					// non-concrete method
					// does not have any variables
					return@evaluate emptyList()
				}

				return@evaluate thread
					.frames()
					.firstOrNull { frame ->
						frame.location() == location
					}?.run {
						val variables = mutableListOf<AbstractJavaVariable<*>>()

						val thisObject =
							runCatching {
								this.thisObject()
							}.getOrElse { e ->
								when (e) {
									is VMDisconnectedException,
									is InvalidStackFrameException,
									is IncompatibleThreadStateException,
									-> {
										logger.warn("Frame or VM unavailable while fetching 'this' object: {}", e.message)
										return@evaluate emptyList()
									}

									is ObjectCollectedException -> {
										logger.warn("Object collected by GC during debug", e)
										null
									}

									else -> {
										logger.error("Unexpected error fetching thisObject", e)
										null
									}
								}
							}
						if (thisObject != null) {
							variables.add(
								ThisVariable<Value>(
									thread = thread,
									ref = thisObject,
									refType = thisObject.referenceType(),
								),
							)
						}

						try {
							val locals = visibleVariables()
							val lambdaScopes = kotlinLambdaScopes(locals?.map { it.name() }.orEmpty())
							locals
								?.mapNotNull { variable ->
									if (variable.name().isBlank()) {
										// some opaque frames in core Android classes have empty variable names (like in ZygoteInit)
										return@mapNotNull null
									}

									if (isSyntheticKotlinLocal(variable.name())) {
										return@mapNotNull null
									}

									try {
										JavaLocalVariable.forVariable(
											thread = thread,
											stackFrame = this@JavaStackFrame,
											variable = variable,
											value = getValue(variable),
											name = kotlinDisplayName(variable.name(), lambdaScopes),
										)
									} catch (e: VMDisconnectedException) {
										throw e
									} catch (e: InvalidStackFrameException) {
										throw e
									} catch (err: Throwable) {
										logger.error(
											"Failed to create variable wrapper for {}",
											variable.name(),
											err,
										)
										null
									}
								}?.also { localVariables ->
									variables.addAll(localVariables as List<AbstractJavaVariable<*>>)
								}
						} catch (e: VMDisconnectedException) {
							logger.warn("VM disconnected while reading local variables. Aborting.")
							return@evaluate emptyList()
						} catch (e: InvalidStackFrameException) {
							logger.warn("Frame invalidated while reading local variables: {}", e.message)
							return@evaluate emptyList()
						} catch (e: AbsentInformationException) {
							logger.debug("No local variable information available for {}", location)
						} catch (e: Throwable) {
							logger.error("Error reading local variables", e)
						}

						variables
					}
			} ?: emptyList()
		}

		return cachedVariables
	}

	override suspend fun <Val : Value> setValue(
		variable: Variable<Val>,
		value: Val,
	) = withContext(Dispatchers.IO) {
		variable as JavaLocalVariable
		when (variable.kind) {
			VariableKind.PRIMITIVE -> {
				check(value is PrimitiveValue) {
					"Value $value is not a primitive value"
				}

				variable as JavaPrimitiveVariable
				when (variable.primitiveKind) {
					PrimitiveKind.BOOLEAN -> variable.doSetValue(value.asBoolean())
					PrimitiveKind.BYTE -> variable.doSetValue(value.asByte())
					PrimitiveKind.CHAR -> variable.doSetValue(value.asChar())
					PrimitiveKind.SHORT -> variable.doSetValue(value.asShort())
					PrimitiveKind.INT -> variable.doSetValue(value.asInt())
					PrimitiveKind.LONG -> variable.doSetValue(value.asLong())
					PrimitiveKind.FLOAT -> variable.doSetValue(value.asFloat())
					PrimitiveKind.DOUBLE -> variable.doSetValue(value.asDouble())
				}
			}

			// TODO: Support other types of variable values
			else -> {
				throw IllegalStateException("Unsupported variable kind: ${variable.kind}")
			}
		}
	}
}

internal class LspThreadInfo(
	val thread: ThreadInfo,
) : LspThreadInfo {
	companion object {
		private val logger = LoggerFactory.getLogger(LspThreadInfo::class.java)
	}

	private lateinit var cachedFrames: List<JavaStackFrame>

	override suspend fun descriptor(): ThreadDescriptor =
		withContext(Dispatchers.IO) {
			val jdiThread = thread.thread
			val id = runCatching { jdiThread.uniqueID().toString() }.getOrDefault("<unknown>")
			val name = runCatching { jdiThread.name() }.getOrDefault("<collected>")
			val group = runCatching { jdiThread.threadGroup()?.name() }.getOrNull() ?: "<unknown>"
			val state =
				runCatching {
					threadStateOf(jdiThread.status(), jdiThread.isSuspended)
				}.getOrDefault(LspThreadState.UNKNOWN)

			ThreadDescriptor(
				id = id,
				name = name,
				group = group,
				state = state,
			)
		}

	override suspend fun getFrames(): List<JavaStackFrame> {
		if (!::cachedFrames.isInitialized) {
			cachedFrames =
				JavaDebugAdapter.requireInstance().evalContext().evaluate(thread.thread) {
					thread.frames().mapNotNull { frame ->
						try {
							JavaStackFrame(
								thread = thread.thread,
								frame = frame,
							)
						} catch (e: Exception) {
							when (e) {
								is InvalidStackFrameException,
								is IncompatibleThreadStateException,
								is VMDisconnectedException,
								-> {
									throw e
								}

								is ObjectCollectedException -> {
									logger.warn("Skipping collected stack frame in thread {}", thread.thread.name())
									null
								}

								else -> {
									logger.error("Failed to materialize stack frame", e)
									null
								}
							}
						}
					}
				} ?: emptyList()
		}

		return cachedFrames
	}
}

// JDI's status is the thread's own Java state: a thread stopped at a breakpoint still reads
// RUNNING. A live thread the debugger holds is shown as suspended instead.
internal fun threadStateOf(
	state: Int,
	isSuspended: Boolean,
) = when (state) {
	ThreadReference.THREAD_STATUS_UNKNOWN -> LspThreadState.UNKNOWN
	ThreadReference.THREAD_STATUS_ZOMBIE -> LspThreadState.ZOMBIE
	ThreadReference.THREAD_STATUS_NOT_STARTED -> LspThreadState.NOT_STARTED
	else -> if (isSuspended) LspThreadState.SUSPENDED else threadStateOf(state)
}

private fun threadStateOf(state: Int) =
	when (state) {
		ThreadReference.THREAD_STATUS_UNKNOWN -> LspThreadState.UNKNOWN
		ThreadReference.THREAD_STATUS_ZOMBIE -> LspThreadState.ZOMBIE
		ThreadReference.THREAD_STATUS_RUNNING -> LspThreadState.RUNNING
		ThreadReference.THREAD_STATUS_SLEEPING -> LspThreadState.SLEEPING
		ThreadReference.THREAD_STATUS_MONITOR -> LspThreadState.MONITOR
		ThreadReference.THREAD_STATUS_WAIT -> LspThreadState.WAITING
		ThreadReference.THREAD_STATUS_NOT_STARTED -> LspThreadState.NOT_STARTED
		else -> ThreadState.UNKNOWN
	}
