package io.izzel.taboolib.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

class ContextFoldingTest {

    @Test
    fun testFoldsContextOfAndContextOfOrNullWhilePreservingOtherLookupCalls() {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "demo/Sample", null, "java/lang/Object", null)

        // method 1: TabooLib.contextOf(MethodHandles.lookup().lookupClass())
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "req", "()Ltaboolib/common/runtime/PluginContext;", null, null).apply {
            visitCode()
            visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles\$Lookup;", false)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles\$Lookup", "lookupClass", "()Ljava/lang/Class;", false)
            visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/TabooLib", "contextOf", "(Ljava/lang/Class;)Ltaboolib/common/runtime/PluginContext;", false)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        // method 2: TabooLib.contextOfOrNull(MethodHandles.lookup().lookupClass())
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "opt", "()Ltaboolib/common/runtime/PluginContext;", null, null).apply {
            visitCode()
            visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles\$Lookup;", false)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles\$Lookup", "lookupClass", "()Ljava/lang/Class;", false)
            visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/TabooLib", "contextOfOrNull", "(Ljava/lang/Class;)Ltaboolib/common/runtime/PluginContext;", false)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        // method 3: TabooLib.callerContext()
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "sentinelReq", "()Ltaboolib/common/runtime/PluginContext;", null, null).apply {
            visitCode()
            visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/TabooLib", "callerContext", "()Ltaboolib/common/runtime/PluginContext;", false)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        // method 4: TabooLib.callerContextOrNull()
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "sentinelOpt", "()Ltaboolib/common/runtime/PluginContext;", null, null).apply {
            visitCode()
            visitMethodInsn(Opcodes.INVOKESTATIC, "taboolib/common/TabooLib", "callerContextOrNull", "()Ltaboolib/common/runtime/PluginContext;", false)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        // method 5: plain MethodHandles.lookup().lookupClass() NOT passed to TabooLib.contextOf
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "plain", "()Ljava/lang/Class;", null, null).apply {
            visitCode()
            visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles\$Lookup;", false)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles\$Lookup", "lookupClass", "()Ljava/lang/Class;", false)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        cw.visitEnd()

        val outWriter = ClassWriter(0)
        ClassReader(cw.toByteArray()).accept(ContextLookupFolderVisitor(outWriter, "demo/boot/PluginContextHolder"), 0)
        val callsByMethod = mutableMapOf<String, MutableList<String>>()
        ClassReader(outWriter.toByteArray()).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                val calls = callsByMethod.computeIfAbsent(name) { mutableListOf() }
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(opcode: Int, owner: String?, methodName: String?, desc: String?, isInterface: Boolean) {
                        calls += "$owner#$methodName$desc"
                    }
                }
            }
        }, 0)

        assertEquals(
            listOf("demo/boot/PluginContextHolder#require()Ltaboolib/common/runtime/PluginContext;"),
            callsByMethod["req"],
        )
        assertEquals(
            listOf("demo/boot/PluginContextHolder#getOrNull()Ltaboolib/common/runtime/PluginContext;"),
            callsByMethod["opt"],
        )
        assertEquals(
            listOf("demo/boot/PluginContextHolder#require()Ltaboolib/common/runtime/PluginContext;"),
            callsByMethod["sentinelReq"],
        )
        assertEquals(
            listOf("demo/boot/PluginContextHolder#getOrNull()Ltaboolib/common/runtime/PluginContext;"),
            callsByMethod["sentinelOpt"],
        )
        assertEquals(
            listOf(
                "java/lang/invoke/MethodHandles#lookup()Ljava/lang/invoke/MethodHandles\$Lookup;",
                "java/lang/invoke/MethodHandles\$Lookup#lookupClass()Ljava/lang/Class;",
            ),
            callsByMethod["plain"],
        )
    }

    @Test
    fun testGeneratedContextHolderHasExpectedMethodsAndValidBytecode() {
        val bytes = generateContextHolderClass("demo/boot/PluginContextHolder")
        val methods = mutableSetOf<String>()
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                methods += "$name$descriptor"
                return null
            }
        }, 0)
        assertTrue("bind(Ltaboolib/common/runtime/PluginContext;)V" in methods)
        assertTrue("unbind(Ltaboolib/common/runtime/PluginContext;)V" in methods)
        assertTrue("getOrNull()Ltaboolib/common/runtime/PluginContext;" in methods)
        assertTrue("require()Ltaboolib/common/runtime/PluginContext;" in methods)
        assertFalse(methods.isEmpty())
    }
}
