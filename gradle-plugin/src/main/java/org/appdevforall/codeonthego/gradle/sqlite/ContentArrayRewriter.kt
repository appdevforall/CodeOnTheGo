package org.appdevforall.codeonthego.gradle.sqlite

import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TryCatchBlockNode
import org.objectweb.asm.tree.VarInsnNode

/** Has content providers tell the debugger which array they store; see [ContentArrayRewriter]. */
abstract class ContentArrayVisitorFactory : AsmClassVisitorFactory<InstrumentationParameters.None> {
	override fun createClassVisitor(
		classContext: ClassContext,
		nextClassVisitor: ClassVisitor,
	): ClassVisitor = ContentArrayRewriter.createVisitor(nextClassVisitor)

	override fun isInstrumentable(classData: ClassData): Boolean = ContentArrayRewriter.handles(classData.className, classData.superClasses)
}

/**
 * Adds calls to the debugger's `ContentArrays` to content providers, so that a breakpoint can show and edit the array that
 * `bulkInsert` or `applyBatch` is storing (ADFA-7872). Only for variants that have the debugger's AAR.
 *
 * Android's own versions of the two are loops in the framework, out of reach. A class directly below `ContentProvider`
 * gets overrides that run the debugger's copy of the loop, and calls of Android's own through `super` go there too. A
 * provider's own version keeps its code: it says when it begins and ends, which item it takes from the array, and which
 * operation it applies.
 */
object ContentArrayRewriter {
	internal const val HELPER = "org/appdevforall/sqlitedebugger/engine/ContentArrays"

	private const val PROVIDER = "android/content/ContentProvider"
	private const val OPERATION = "android/content/ContentProviderOperation"
	private const val VALUES = "[Landroid/content/ContentValues;"
	private const val RESULTS = "[Landroid/content/ContentProviderResult;"
	private const val LIST = "Ljava/util/ArrayList;"

	private const val BULK_INSERT = "(Landroid/net/Uri;$VALUES)I"
	private const val APPLY_BATCH = "($LIST)$RESULTS"

	/** Android's own two loops, and what of `ContentArrays` does the same. */
	private val OVERRIDES = mapOf("bulkInsert$BULK_INSERT" to "insertAll", "applyBatch$APPLY_BATCH" to "applyAll")

	/** Since Android 10. Android's own calls the other one. */
	private const val APPLY_BATCH_TO = "(Ljava/lang/String;$LIST)$RESULTS"
	private const val APPLY = "(L$PROVIDER;${RESULTS}I)Landroid/content/ContentProviderResult;"

	/** Both names as AGP gives them, with dots. Leaves out androidx's providers, which store no arrays, and the debugger's own. */
	fun handles(
		className: String,
		superClasses: List<String>,
	) = PROVIDER.replace('/', '.') in superClasses && !className.startsWith("androidx.") &&
		!className.startsWith("org.appdevforall.sqlitedebugger.")

	fun createVisitor(next: ClassVisitor): ClassVisitor =
		object : ClassNode(Opcodes.ASM9) {
			override fun visitEnd() {
				super.visitEnd()
				// Frames of one class must be of one kind. Only F_NEW can be alone in a class of any version.
				val compressed = methods.any { m -> m.instructions.any { it is FrameNode && it.type != Opcodes.F_NEW } }
				methods.forEach { rewrite(it, if (compressed) Opcodes.F_FULL else Opcodes.F_NEW) }
				if (superName == PROVIDER) {
					addOverride(this, "bulkInsert", BULK_INSERT, "insertAll", null)
					addOverride(this, "applyBatch", APPLY_BATCH, "applyAll", "android/content/OperationApplicationException")
				}
				accept(next)
			}
		}

	private fun rewrite(
		method: MethodNode,
		frameType: Int,
	) {
		if (method.instructions.size() == 0) return
		val takesValues = Type.getArgumentTypes(method.desc).any { it.descriptor == VALUES }
		for (insn in method.instructions.toArray()) {
			if (insn is MethodInsnNode) {
				if (insn.opcode == Opcodes.INVOKESPECIAL && insn.owner == PROVIDER) {
					OVERRIDES[insn.name + insn.desc]?.let { method.instructions.set(insn, inPlaceOf(insn, it, PROVIDER)) }
				} else if (insn.owner == OPERATION && insn.name == "apply" && insn.desc == APPLY) {
					method.instructions.set(insn, inPlaceOf(insn, "apply", OPERATION))
				}
			} else if (takesValues && insn.opcode == Opcodes.AALOAD) {
				method.instructions.insert(
					insn,
					listOf(InsnNode(Opcodes.DUP), helper("loaded", "(Ljava/lang/Object;)V")),
				)
			}
		}
		method.maxStack++
		if (method.access and Opcodes.ACC_STATIC != 0) return
		when (method.name + method.desc) {
			"bulkInsert$BULK_INSERT" -> {
				val given = listOf(VarInsnNode(Opcodes.ALOAD, 2), helper("inserting", "($VALUES)$VALUES"), VarInsnNode(Opcodes.ASTORE, 2))
				enclose(method, given, frameType)
			}

			"applyBatch$APPLY_BATCH", "applyBatch$APPLY_BATCH_TO" -> {
				val list = if (method.desc == APPLY_BATCH) 1 else 2
				enclose(method, listOf(VarInsnNode(Opcodes.ALOAD, list), helper("applying", "($LIST)V")), frameType)
			}
		}
	}

	/** Runs [begin] first, and `leave` however [method] ends. */
	private fun enclose(
		method: MethodNode,
		begin: List<AbstractInsnNode>,
		frameType: Int,
	) {
		val code = method.instructions
		code.filter { it.opcode in Opcodes.IRETURN..Opcodes.RETURN }.forEach { code.insertBefore(it, helper("leave", "()V")) }
		val (start, end) = LabelNode() to LabelNode()
		code.insert(start)
		begin.asReversed().forEach(code::insert)
		code.add(end)
		// It needs no local, so the frame can say that none is known.
		code.add(FrameNode(frameType, 0, emptyArray(), 1, arrayOf("java/lang/Throwable")))
		code.add(helper("leave", "()V"))
		code.add(InsnNode(Opcodes.ATHROW))
		// Last, so that the method's own handlers come first
		method.tryCatchBlocks.add(TryCatchBlockNode(start, end, end, null))
	}

	private fun addOverride(
		provider: ClassNode,
		name: String,
		descriptor: String,
		function: String,
		exception: String?,
	) {
		if (provider.methods.any { it.name == name && it.desc == descriptor }) return
		val method = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, name, descriptor, null, exception?.let { arrayOf(it) })
		val arguments = Type.getArgumentTypes(descriptor)
		for (slot in 0..arguments.size) method.instructions.add(VarInsnNode(Opcodes.ALOAD, slot))
		method.instructions.add(helper(function, "(L$PROVIDER;" + descriptor.drop(1)))
		method.instructions.add(InsnNode(Type.getReturnType(descriptor).getOpcode(Opcodes.IRETURN)))
		method.maxStack = arguments.size + 1
		method.maxLocals = arguments.size + 1
		provider.methods.add(method)
	}

	/** A static function that takes the object [call] is for as its first argument. */
	private fun inPlaceOf(
		call: MethodInsnNode,
		function: String,
		receiver: String,
	) = helper(function, "(L$receiver;" + call.desc.drop(1))

	private fun InsnList.insert(
		after: AbstractInsnNode,
		added: List<AbstractInsnNode>,
	) = insert(after, InsnList().apply { added.forEach(::add) })

	private fun helper(
		name: String,
		descriptor: String,
	) = MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, name, descriptor, false)
}
