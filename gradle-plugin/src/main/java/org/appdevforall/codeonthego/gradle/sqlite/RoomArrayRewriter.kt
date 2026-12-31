package org.appdevforall.codeonthego.gradle.sqlite

import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/** Has Room tell the debugger which array it stores; see [RoomArrayRewriter]. */
abstract class RoomArrayVisitorFactory : AsmClassVisitorFactory<InstrumentationParameters.None> {
	override fun createClassVisitor(
		classContext: ClassContext,
		nextClassVisitor: ClassVisitor,
	): ClassVisitor = RoomArrayRewriter.createVisitor(nextClassVisitor)

	override fun isInstrumentable(classData: ClassData): Boolean = RoomArrayRewriter.handles(classData.className.replace('.', '/'))
}

/**
 * Adds calls to the debugger's `RoomArrays` to the classes of Room that insert, update and delete the items of an array one by
 * one, so that a breakpoint can show the whole array and store it as the user edits it (ADFA-7872). Only for variants that
 * have the debugger's AAR.
 *
 * Each method clears what `RoomArrays` knows as it begins and returns, and before it binds an item, names the item, the
 * adapter and the array. One for an array also lets `RoomArrays` replace the statement it is about to run, and the number it
 * then asks SQLite for. No added code branches, so the frames stay valid.
 */
object RoomArrayRewriter {
	internal const val HELPER = "org/appdevforall/sqlitedebugger/engine/RoomArrays"

	/** Until Room 2.6, and for its older code generation since; then since 2.7. */
	private val ADAPTERS =
		setOf(
			"androidx/room/EntityInsertionAdapter",
			"androidx/room/EntityDeletionOrUpdateAdapter",
			"androidx/room/EntityInsertAdapter",
			"androidx/room/EntityDeleteOrUpdateAdapter",
		)
	private val UPSERT_ADAPTERS = setOf("androidx/room/EntityUpsertionAdapter", "androidx/room/EntityUpsertAdapter")
	private val ARRAY_TYPES = setOf("[Ljava/lang/Object;", "Ljava/lang/Iterable;", "Ljava/util/Collection;")
	private const val ANY = "Ljava/lang/Object;"

	/** What runs a statement: until Room 2.6, then since 2.7. */
	private val EXECUTES =
		setOf(
			"androidx/sqlite/db/SupportSQLiteStatement" to "executeInsert",
			"androidx/sqlite/db/SupportSQLiteStatement" to "executeUpdateDelete",
			"androidx/sqlite/SQLiteStatement" to "step",
		)

	/** Since Room 2.7, what a method calls after that for the number it returns, and what of `RoomArrays` corrects it. */
	private const val RESULTS = "androidx/room/util/SQLiteConnectionUtil"
	private val CORRECTIONS = mapOf("getLastInsertedRowId" to "rowId", "getTotalChangedRows" to "changes")
	private const val CONNECTION = "Landroidx/sqlite/SQLiteConnection;"

	fun handles(internalName: String) = internalName in ADAPTERS || internalName in UPSERT_ADAPTERS

	fun createVisitor(next: ClassVisitor): ClassVisitor =
		object : ClassNode(Opcodes.ASM9) {
			override fun visitEnd() {
				super.visitEnd()
				if (name in ADAPTERS) {
					methods.forEach { m ->
						if (rewrite(m, "clear", { isBind(name, it) }) { named(it, "binding", withAdapter = true) }) replaceStatement(m)
					}
				} else if (name in UPSERT_ADAPTERS) {
					methods.forEach { rewrite(it, "clearUpsert", ::isInsert) { m -> named(m, "upserting", withAdapter = false) } }
				}
				accept(next)
			}
		}

	/** Of [adapter] itself: `bind(statement, item)`. */
	private fun isBind(
		adapter: String,
		call: MethodInsnNode,
	) = call.owner == adapter && call.name == "bind" && endsWithItem(call)

	/** Of an insert adapter, `insert(item)` or `insertAndReturnId(item)`, since 2.7 with the connection first. */
	private fun isInsert(call: MethodInsnNode) = call.owner in ADAPTERS && call.name.startsWith("insert") && endsWithItem(call)

	private fun endsWithItem(call: MethodInsnNode) = Type.getArgumentTypes(call.desc).lastOrNull()?.descriptor == ANY

	private fun rewrite(
		method: MethodNode,
		clear: String,
		isStore: (MethodInsnNode) -> Boolean,
		announce: (MethodNode) -> InsnList,
	): Boolean {
		val stores = method.instructions.filterIsInstance<MethodInsnNode>().filter(isStore)
		if (stores.isEmpty()) return false
		stores.forEach { method.instructions.insertBefore(it, announce(method)) }
		method.instructions
			.filter { it.opcode in Opcodes.IRETURN..Opcodes.RETURN }
			.forEach { method.instructions.insertBefore(it, cleared(clear)) }
		method.instructions.insert(cleared(clear))
		method.maxStack += 3
		return true
	}

	private fun cleared(function: String) =
		InsnList().apply {
			val withAdapter = function == "clear"
			if (withAdapter) add(VarInsnNode(Opcodes.ALOAD, 0))
			add(helper(function, if (withAdapter) "($ANY)V" else "()V"))
		}

	/** In a method for an array: the statement is on top of the stack when it runs. */
	private fun replaceStatement(method: MethodNode) {
		if (arraySlot(method) == null) return
		val calls = method.instructions.filterIsInstance<MethodInsnNode>()
		val results = calls.filter { it.owner == RESULTS && it.name in CORRECTIONS }
		val hasConnection = Type.getArgumentTypes(method.desc).first().descriptor == CONNECTION
		if (results.isNotEmpty() && !hasConnection) return
		for (execute in calls.filter { (it.owner to it.name) in EXECUTES }) {
			val type = Type.getObjectType(execute.owner)
			val replace =
				InsnList().apply {
					add(LdcInsnNode(type))
					add(if (hasConnection) VarInsnNode(Opcodes.ALOAD, 1) else InsnNode(Opcodes.ACONST_NULL))
					add(results.firstOrNull()?.let { LdcInsnNode(it.name) } ?: InsnNode(Opcodes.ACONST_NULL))
					add(helper("statement", "(${ANY}Ljava/lang/Class;${ANY}Ljava/lang/String;)$ANY"))
					add(TypeInsnNode(Opcodes.CHECKCAST, execute.owner))
				}
			method.instructions.insertBefore(execute, replace)
		}
		for (result in results) {
			val number = Type.getReturnType(result.desc).descriptor
			method.instructions.insert(result, helper(CORRECTIONS.getValue(result.name), "($number)$number"))
		}
	}

	/** With the item on top of the stack, where it stays. A method for one item has no array and passes null. */
	private fun named(
		method: MethodNode,
		function: String,
		withAdapter: Boolean,
	) = InsnList().apply {
		add(InsnNode(Opcodes.DUP))
		if (withAdapter) add(VarInsnNode(Opcodes.ALOAD, 0))
		val array = arraySlot(method)
		add(if (array == null) InsnNode(Opcodes.ACONST_NULL) else VarInsnNode(Opcodes.ALOAD, array))
		add(helper(function, if (withAdapter) "($ANY$ANY$ANY)V" else "($ANY$ANY)V"))
	}

	/** Room's methods never store into it. One that did is treated as having none. */
	private fun arraySlot(method: MethodNode): Int? {
		var slot = 1
		for (type in Type.getArgumentTypes(method.desc)) {
			if (type.descriptor in ARRAY_TYPES) {
				return slot.takeIf { method.instructions.none { i -> i is VarInsnNode && i.opcode == Opcodes.ASTORE && i.`var` == slot } }
			}
			slot += type.size
		}
		return null
	}

	private fun helper(
		name: String,
		descriptor: String,
	) = MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, name, descriptor, false)
}
