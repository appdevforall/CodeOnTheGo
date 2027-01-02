package org.appdevforall.codeonthego.lsp.java.debug

import com.sun.jdi.ClassType
import com.sun.jdi.LongValue
import com.sun.jdi.ReferenceType
import com.sun.jdi.VirtualMachine
import org.slf4j.LoggerFactory

/**
 * Releases the target runtime's start gate (ADFA-7162). The runtime holds the app's main thread
 * after the debugger attaches, polling `StartGate.released`, so breakpoints can be set before
 * `Application.onCreate`. Setting the static field needs no suspended thread.
 */
internal object StartGateRelease {
	/** Contract with the target runtime's `StartGate`. */
	const val CLASS_NAME = "org.appdevforall.codeonthego.targetruntime.StartGate"
	const val FIELD_NAME = "released"
	const val CODE_FIELD_NAME = "code"

	private val logger = LoggerFactory.getLogger(StartGateRelease::class.java)

	/**
	 * The codes in every loaded copy of the gate that can be read, empty when the VM has none. The app
	 * got its code with the debugger's port (ADFA-7720). Never throws.
	 */
	fun codes(vm: VirtualMachine): Set<Long> =
		gates(vm)
			.mapNotNull { type ->
				try {
					type.fieldByName(CODE_FIELD_NAME)?.let { (type.getValue(it) as? LongValue)?.value() }
				} catch (e: Exception) {
					logger.warn("Could not read the start code in {}", type, e)
					null
				}
			}.toSet()

	/**
	 * Sets `released` on every loaded class named [CLASS_NAME]: Quick Build can load it in two
	 * class loaders. Never throws.
	 *
	 * @return how many gates were released.
	 */
	fun release(vm: VirtualMachine): Int {
		var released = 0
		for (type in gates(vm)) {
			try {
				if (type !is ClassType) continue
				val field = type.fieldByName(FIELD_NAME) ?: continue
				type.setValue(field, vm.mirrorOf(true))
				released++
			} catch (e: Exception) {
				logger.warn("Could not release the start gate in {}", type, e)
			}
		}
		logger.info("Released {} start gate(s)", released)
		return released
	}

	private fun gates(vm: VirtualMachine): List<ReferenceType> =
		try {
			vm.classesByName(CLASS_NAME)
		} catch (e: Exception) {
			logger.warn("Could not look up the start gate", e)
			emptyList()
		}
}
