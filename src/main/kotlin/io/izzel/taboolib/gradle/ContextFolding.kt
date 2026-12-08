package io.izzel.taboolib.gradle

import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

private const val PLUGIN_CONTEXT = "taboolib/common/runtime/PluginContext"
private const val PLUGIN_CONTEXT_DESC = "L$PLUGIN_CONTEXT;"
private const val TABOOLIB_OWNER = "taboolib/common/TabooLib"
private const val METHOD_HANDLES = "java/lang/invoke/MethodHandles"
private const val METHOD_HANDLES_LOOKUP = "java/lang/invoke/MethodHandles\$Lookup"

/**
 * Generates `<pluginPkg>/boot/PluginContextHolder.class`, which caches the plugin's
 * single [PluginContext] once at startup and serves folded call sites with a single
 * volatile field read instead of `MethodHandles.lookup().lookupClass() -> TabooLib.contextOf(...)`.
 */
internal fun generateContextHolderClass(internalName: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(
        Opcodes.V1_8,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER,
        internalName,
        null,
        "java/lang/Object",
        null,
    )
    cw.visitField(
        Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_VOLATILE,
        "context",
        PLUGIN_CONTEXT_DESC,
        null,
        null,
    ).visitEnd()

    // private PluginContextHolder() {}
    cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
    }

    // public static void bind(PluginContext ctx) { context = ctx; }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "bind", "($PLUGIN_CONTEXT_DESC)V", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitFieldInsn(Opcodes.PUTSTATIC, internalName, "context", PLUGIN_CONTEXT_DESC)
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
    }

    // public static void unbind(PluginContext ctx) { if (ctx == null || context == ctx) context = null; }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "unbind", "($PLUGIN_CONTEXT_DESC)V", null, null).apply {
        val clear = Label()
        val end = Label()
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitJumpInsn(Opcodes.IFNULL, clear)
        visitFieldInsn(Opcodes.GETSTATIC, internalName, "context", PLUGIN_CONTEXT_DESC)
        visitVarInsn(Opcodes.ALOAD, 0)
        visitJumpInsn(Opcodes.IF_ACMPNE, end)
        visitLabel(clear)
        visitFrame(Opcodes.F_SAME, 0, null, 0, null)
        visitInsn(Opcodes.ACONST_NULL)
        visitFieldInsn(Opcodes.PUTSTATIC, internalName, "context", PLUGIN_CONTEXT_DESC)
        visitLabel(end)
        visitFrame(Opcodes.F_SAME, 0, null, 0, null)
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
    }

    // public static PluginContext getOrNull() {
    //     PluginContext ctx = context;
    //     if (ctx != null && !ctx.isClosed()) return ctx;
    //     return TabooLib.activeContextOrNull();
    // }
    emitContextGetter(cw, internalName, "getOrNull", "activeContextOrNull")

    // public static PluginContext require() {
    //     PluginContext ctx = context;
    //     if (ctx != null && !ctx.isClosed()) return ctx;
    //     return TabooLib.activeContext();
    // }
    emitContextGetter(cw, internalName, "require", "activeContext")

    cw.visitEnd()
    return cw.toByteArray()
}

private fun emitContextGetter(cw: ClassWriter, internalName: String, methodName: String, fallbackMethod: String) {
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, methodName, "()$PLUGIN_CONTEXT_DESC", null, null).apply {
        val fallback = Label()
        visitCode()
        visitFieldInsn(Opcodes.GETSTATIC, internalName, "context", PLUGIN_CONTEXT_DESC)
        visitVarInsn(Opcodes.ASTORE, 0)
        visitVarInsn(Opcodes.ALOAD, 0)
        visitJumpInsn(Opcodes.IFNULL, fallback)
        visitVarInsn(Opcodes.ALOAD, 0)
        visitMethodInsn(Opcodes.INVOKEVIRTUAL, PLUGIN_CONTEXT, "isClosed", "()Z", false)
        visitJumpInsn(Opcodes.IFNE, fallback)
        visitVarInsn(Opcodes.ALOAD, 0)
        visitInsn(Opcodes.ARETURN)
        visitLabel(fallback)
        visitFrame(Opcodes.F_APPEND, 1, arrayOf<Any>(PLUGIN_CONTEXT), 0, null)
        visitMethodInsn(Opcodes.INVOKESTATIC, TABOOLIB_OWNER, fallbackMethod, "()$PLUGIN_CONTEXT_DESC", false)
        visitInsn(Opcodes.ARETURN)
        visitMaxs(0, 0)
        visitEnd()
    }
}

/**
 * Folds the 3-instruction inline context lookup sequence:
 * ```
 * INVOKESTATIC java/lang/invoke/MethodHandles.lookup ()Ljava/lang/invoke/MethodHandles$Lookup;
 * INVOKEVIRTUAL java/lang/invoke/MethodHandles$Lookup.lookupClass ()Ljava/lang/Class;
 * INVOKESTATIC taboolib/common/TabooLib.contextOf[OrNull] (Ljava/lang/Class;)Ltaboolib/common/runtime/PluginContext;
 * ```
 * into a single static call `INVOKESTATIC <holder>.require/getOrNull ()Ltaboolib/common/runtime/PluginContext;`.
 * Stack height and StackMapTable frames remain strictly identical.
 */
internal class ContextLookupFolderVisitor(
    delegate: ClassVisitor,
    private val holderInternalName: String,
) : ClassVisitor(Opcodes.ASM9, delegate) {

    override fun visitMethod(
        access: Int,
        name: String?,
        descriptor: String?,
        signature: String?,
        exceptions: Array<out String>?,
    ): MethodVisitor? {
        val downstream = super.visitMethod(access, name, descriptor, signature, exceptions) ?: return null
        return FoldingMethodVisitor(downstream, holderInternalName)
    }

    private class FoldingMethodVisitor(
        delegate: MethodVisitor,
        private val holderInternalName: String,
    ) : MethodVisitor(Opcodes.ASM9, delegate) {

        private var state = 0

        private fun flush() {
            if (state == 0) return
            if (state >= 1) {
                super.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    METHOD_HANDLES,
                    "lookup",
                    "()L$METHOD_HANDLES_LOOKUP;",
                    false,
                )
            }
            if (state >= 2) {
                super.visitMethodInsn(
                    Opcodes.INVOKEVIRTUAL,
                    METHOD_HANDLES_LOOKUP,
                    "lookupClass",
                    "()Ljava/lang/Class;",
                    false,
                )
            }
            state = 0
        }

        override fun visitMethodInsn(opcode: Int, owner: String?, name: String?, descriptor: String?, isInterface: Boolean) {
            // Fast 1-instruction sentinel folding: TabooLib.callerContext[OrNull]() -> Holder.require/getOrNull()
            if (state == 0 && opcode == Opcodes.INVOKESTATIC && !isInterface &&
                owner == TABOOLIB_OWNER && descriptor == "()$PLUGIN_CONTEXT_DESC" &&
                (name == "callerContext" || name == "callerContextOrNull")
            ) {
                super.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    holderInternalName,
                    if (name == "callerContext") "require" else "getOrNull",
                    "()$PLUGIN_CONTEXT_DESC",
                    false,
                )
                return
            }
            if (state == 0 && opcode == Opcodes.INVOKESTATIC && !isInterface &&
                owner == METHOD_HANDLES && name == "lookup" && descriptor == "()L$METHOD_HANDLES_LOOKUP;"
            ) {
                state = 1
                return
            }
            if (state == 1 && opcode == Opcodes.INVOKEVIRTUAL && !isInterface &&
                owner == METHOD_HANDLES_LOOKUP && name == "lookupClass" && descriptor == "()Ljava/lang/Class;"
            ) {
                state = 2
                return
            }
            if (state == 2 && opcode == Opcodes.INVOKESTATIC && !isInterface &&
                owner == TABOOLIB_OWNER && descriptor == "(Ljava/lang/Class;)$PLUGIN_CONTEXT_DESC" &&
                (name == "contextOf" || name == "contextOfOrNull")
            ) {
                state = 0
                super.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    holderInternalName,
                    if (name == "contextOf") "require" else "getOrNull",
                    "()$PLUGIN_CONTEXT_DESC",
                    false,
                )
                return
            }
            flush()
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
        }

        override fun visitInsn(opcode: Int) { flush(); super.visitInsn(opcode) }
        override fun visitIntInsn(opcode: Int, operand: Int) { flush(); super.visitIntInsn(opcode, operand) }
        override fun visitVarInsn(opcode: Int, varIndex: Int) { flush(); super.visitVarInsn(opcode, varIndex) }
        override fun visitTypeInsn(opcode: Int, type: String?) { flush(); super.visitTypeInsn(opcode, type) }
        override fun visitFieldInsn(opcode: Int, owner: String?, name: String?, descriptor: String?) { flush(); super.visitFieldInsn(opcode, owner, name, descriptor) }
        override fun visitInvokeDynamicInsn(name: String?, descriptor: String?, bootstrapMethodHandle: Handle?, vararg bootstrapMethodArguments: Any?) { flush(); super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle, *bootstrapMethodArguments) }
        override fun visitJumpInsn(opcode: Int, label: Label?) { flush(); super.visitJumpInsn(opcode, label) }
        override fun visitLabel(label: Label?) { flush(); super.visitLabel(label) }
        override fun visitLdcInsn(value: Any?) { flush(); super.visitLdcInsn(value) }
        override fun visitIincInsn(varIndex: Int, increment: Int) { flush(); super.visitIincInsn(varIndex, increment) }
        override fun visitTableSwitchInsn(min: Int, max: Int, dflt: Label?, vararg labels: Label?) { flush(); super.visitTableSwitchInsn(min, max, dflt, *labels) }
        override fun visitLookupSwitchInsn(dflt: Label?, keys: IntArray?, labels: Array<out Label>?) { flush(); super.visitLookupSwitchInsn(dflt, keys, labels) }
        override fun visitMultiANewArrayInsn(descriptor: String?, numDimensions: Int) { flush(); super.visitMultiANewArrayInsn(descriptor, numDimensions) }
        override fun visitFrame(type: Int, numLocal: Int, local: Array<out Any>?, numStack: Int, stack: Array<out Any>?) { flush(); super.visitFrame(type, numLocal, local, numStack, stack) }
        override fun visitTryCatchBlock(start: Label?, end: Label?, handler: Label?, type: String?) { flush(); super.visitTryCatchBlock(start, end, handler, type) }
        override fun visitMaxs(maxStack: Int, maxLocals: Int) { flush(); super.visitMaxs(maxStack, maxLocals) }
        override fun visitEnd() { flush(); super.visitEnd() }
    }
}
