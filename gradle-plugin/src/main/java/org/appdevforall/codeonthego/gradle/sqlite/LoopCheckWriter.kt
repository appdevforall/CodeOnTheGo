package org.appdevforall.codeonthego.gradle.sqlite

import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.CodeSizeEvaluator
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TableSwitchInsnNode

/** Lets the debugger end the app's loops; see [LoopCheckWriter]. */
abstract class LoopCheckVisitorFactory : AsmClassVisitorFactory<InstrumentationParameters.None> {
	override fun createClassVisitor(
		classContext: ClassContext,
		nextClassVisitor: ClassVisitor,
	): ClassVisitor = LoopCheckWriter.createVisitor(nextClassVisitor)

	override fun isInstrumentable(classData: ClassData): Boolean = LoopCheckWriter.handles(classData.className)
}

/**
 * Adds a call of the debugger's `LoopChecks.check` to each turn of a loop, and to the start of each method that calls something, so
 * that the debugger can end a function that a breakpoint's condition called and that never returns (ADFA-7872). Only for variants
 * that have the debugger's AAR.
 *
 * The check throws where the app's own code could, so locks and `finally` blocks work as with any exception. Android's StopThread,
 * which throws anywhere, left locks held for good.
 */
object LoopCheckWriter {
	internal const val HELPER = "org/appdevforall/sqlitedebugger/engine/LoopChecks"

	/** The most bytes of code that the JVM and D8 accept in a method. */
	private const val MAX_CODE = 65_535
	private const val CALL_SIZE = 3

	/**
	 * Left alone: an error in the middle of their own work, as in a lock-free queue, could break them for the rest of the app. Their
	 * loops over the app's lambdas end all the same, as those are checked.
	 */
	private val EXCLUDED =
		listOf(
			"org.appdevforall.sqlitedebugger.",
			"org.appdevforall.sqliterewrite.",
			"io.requery.",
			"android.",
			"androidx.",
			"kotlin.",
			"kotlinx.",
		)

	/** The name as AGP gives it, with dots. */
	fun handles(className: String) = EXCLUDED.none(className::startsWith)

	fun createVisitor(next: ClassVisitor): ClassVisitor =
		object : ClassVisitor(Opcodes.ASM9, next) {
			override fun visitMethod(
				access: Int,
				name: String,
				descriptor: String,
				signature: String?,
				exceptions: Array<out String>?,
			): MethodVisitor {
				val written = super.visitMethod(access, name, descriptor, signature, exceptions)
				return object : MethodNode(Opcodes.ASM9, access, name, descriptor, signature, exceptions) {
					override fun visitEnd() {
						super.visitEnd()
						addChecks(this)
						accept(written)
					}
				}
			}
		}

	private fun addChecks(method: MethodNode) {
		val code = method.instructions
		// LoopChecks leaves a class's initializer alone: an error would make the class unusable.
		if (code.size() == 0 || method.name == "<clinit>") return
		val before = code.filter { insn -> targets(insn).any { code.indexOf(it) < code.indexOf(insn) } }
		// Loops of libraries end by it, and recursion that is wide rather than deep. Not in a constructor, before super().
		val atStart = method.name != "<init>" && code.any { it.opcode in Opcodes.INVOKEVIRTUAL..Opcodes.INVOKEDYNAMIC }
		val count = before.size + if (atStart) 1 else 0
		if (count == 0) return
		val size = CodeSizeEvaluator(null).also(method::accept).maxSize
		if (size + count * CALL_SIZE > MAX_CODE) return
		// It takes and returns nothing, so no stack map frame and no maximum changes.
		for (insn in before) code.insertBefore(insn, check())
		if (atStart) code.insert(startCheck(code))
	}

	private fun check() = MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "check", "()V", false)

	/**
	 * For before the first label: a stack map frame can name a NEW by the label in front of it, which must stay there. With the first line's
	 * number, or a step into the method would stop nowhere.
	 */
	private fun startCheck(code: InsnList): InsnList {
		val start = InsnList()
		val line = code.takeWhile { it.opcode < 0 }.filterIsInstance<LineNumberNode>().firstOrNull()
		if (line != null) {
			val label = LabelNode()
			start.add(label)
			start.add(LineNumberNode(line.line, label))
		}
		start.add(check())
		return start
	}

	private fun targets(insn: AbstractInsnNode): List<LabelNode> =
		when (insn) {
			is JumpInsnNode -> listOf(insn.label)
			is TableSwitchInsnNode -> insn.labels + insn.dflt
			is LookupSwitchInsnNode -> insn.labels + insn.dflt
			else -> emptyList()
		}
}
