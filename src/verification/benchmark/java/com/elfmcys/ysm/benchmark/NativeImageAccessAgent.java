package com.elfmcys.ysm.benchmark;

import org.objectweb.asm.*;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Arrays;

/** Supplies production Mixin getters and optional probes in headless verification forks. */
public final class NativeImageAccessAgent {
    public static Instrumentation instrumentation;
    private static final String IMAGE = "com/mojang/blaze3d/platform/NativeImage";
    private static final String ACCESSOR = "com/elfmcys/ysm/mixin/client/NativeImageAccessor";

    public static void premain(String arguments, Instrumentation instrumentation) {
        NativeImageAccessAgent.instrumentation = instrumentation;
        var priorityProbe = "priority".equals(arguments);
        var physicsProbe = "physics-creation".equals(arguments);
        if (priorityProbe)
            System.setProperty("ysm.priority.probe", "true");
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefining, ProtectionDomain domain,
                byte[] bytes) {
                if (!IMAGE.equals(name)) {
                    if (priorityProbe)
                        return instrumentPriority(name, bytes);
                    return physicsProbe ? instrumentPhysicsCreation(name, bytes) : null;
                }
                var writer = new ClassWriter(0);
                var fields = new java.util.HashSet<String>();
                new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override
                    public void visit(int version, int access, String name, String signature, String parent,
                        String[] interfaces) {
                        if (Arrays.asList(interfaces).contains(ACCESSOR))
                            throw new IllegalStateException("NativeImage is already transformed");
                        var updated = Arrays.copyOf(interfaces, interfaces.length + 1);
                        updated[interfaces.length] = ACCESSOR;
                        super.visit(version, access, name, signature, parent, updated);
                    }

                    @Override
                    public FieldVisitor visitField(int access, String name, String descriptor, String signature,
                        Object value) {
                        if ((name.equals("pixels") || name.equals("size")) && descriptor.equals("J"))
                            fields.add(name);
                        return super.visitField(access, name, descriptor, signature, value);
                    }

                    @Override
                    public void visitEnd() {
                        if (!fields.equals(java.util.Set.of("pixels", "size")))
                            throw new IllegalStateException("NativeImage field layout changed");
                        for (var field : fields) {
                            var method = super.visitMethod(Opcodes.ACC_PUBLIC, "ysm$" + field, "()J", null, null);
                            method.visitCode();
                            method.visitVarInsn(Opcodes.ALOAD, 0);
                            method.visitFieldInsn(Opcodes.GETFIELD, IMAGE, field, "J");
                            method.visitInsn(Opcodes.LRETURN);
                            method.visitMaxs(2, 1);
                            method.visitEnd();
                        }
                        super.visitEnd();
                    }
                }, 0);
                return writer.toByteArray();
            }
        });
    }

    private static byte[] instrumentPhysicsCreation(String name, byte[] bytes) {
        var render = "com/elfmcys/ysm/natives/render/";
        var observer = "com/elfmcys/ysm/model/resource/client/render/PhysicsAngleIntegrationTest";
        boolean world = (render + "NativePhysicsWorld").equals(name);
        if (!world && !(render + "NativePhysicsBinding").equals(name))
            return null;
        var writer = new ClassWriter(0);
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String method, String descriptor, String signature,
                String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9,
                    super.visitMethod(access, method, descriptor, signature, exceptions)) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String called, String desc, boolean iface) {
                        if (name.equals(owner) && called.equals("nCreate")) {
                            if (world) {
                                super.visitMethodInsn(opcode, owner, "probeCreate", desc, false);
                                return;
                            }
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, observer, "assetCreation", "()V", false);
                        }
                        super.visitMethodInsn(opcode, owner, called, desc, iface);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (world) {
                    // A native creation failure returns zero. Inject it before JNI so no world handle is leaked.
                    var method = super.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "probeCreate", "(J)J",
                        null, null);
                    method.visitCode();
                    method.visitMethodInsn(Opcodes.INVOKESTATIC, observer, "worldCreation", "()Z", false);
                    var create = new Label();
                    method.visitJumpInsn(Opcodes.IFNE, create);
                    method.visitInsn(Opcodes.LCONST_0);
                    method.visitInsn(Opcodes.LRETURN);
                    method.visitLabel(create);
                    method.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                    method.visitVarInsn(Opcodes.LLOAD, 0);
                    method.visitMethodInsn(Opcodes.INVOKESTATIC, name, "nCreate", "(J)J", false);
                    method.visitInsn(Opcodes.LRETURN);
                    method.visitMaxs(2, 2);
                    method.visitEnd();
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] instrumentPriority(String name, byte[] bytes) {
        if (name == null)
            return null;
        var render = "com/elfmcys/ysm/model/resource/client/render/";
        String method;
        String enter;
        String exit;
        if (name.equals(render + "PreparedTargetCache$Production")) {
            method = "run";
            enter = "producerStarted";
            exit = "producerFinished";
        } else if (name.equals(render + "ModelRenderTargetLoader$DefaultBuildStage")) {
            method = "build";
            enter = "buildStarted";
            exit = "buildFinished";
        } else if (name.equals(render + "BakedModelCache")) {
            method = "bake";
            enter = "baked";
            exit = null;
        } else {
            return null;
        }
        var writer = new ClassWriter(0);
        var matches = new int[1];
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                String[] exceptions) {
                var delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals(method))
                    return delegate;
                matches[0]++;
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    private void probe(String callback) {
                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "com/elfmcys/ysm/model/resource/client/render/ResourcePriorityProbe", callback, "()V",
                            false);
                    }

                    @Override
                    public void visitCode() {
                        super.visitCode();
                        probe(enter);
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (exit != null
                            && (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN || opcode == Opcodes.ATHROW))
                            probe(exit);
                        super.visitInsn(opcode);
                    }
                };
            }
        }, 0);
        if (matches[0] != 1)
            throw new IllegalStateException("Priority probe method changed: " + name + "." + method);
        return writer.toByteArray();
    }
}
