import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.jacoco.cli.internal.asm.ClassReader;
import org.jacoco.cli.internal.asm.ClassVisitor;
import org.jacoco.cli.internal.asm.ClassWriter;
import org.jacoco.cli.internal.asm.MethodVisitor;
import org.jacoco.cli.internal.asm.Opcodes;
import org.jacoco.cli.internal.asm.tree.FieldInsnNode;
import org.jacoco.cli.internal.asm.tree.MethodNode;
import org.jacoco.cli.internal.core.internal.flow.ClassProbesAdapter;
import org.jacoco.cli.internal.core.internal.flow.ClassProbesVisitor;
import org.jacoco.cli.internal.core.internal.flow.MethodProbesVisitor;
import org.jacoco.cli.internal.core.internal.data.CRC64;
import org.jacoco.cli.internal.core.tools.ExecFileLoader;

class MergeJacocoVariants {
    private static String internalName(String owner, String name) {
        String module;
        if (owner.startsWith("ru/ozero/enginescore/")) module = "engines_core_debug";
        else if (owner.startsWith("ru/ozero/singboxconfig/")) module = "singbox_config_debug";
        else if (owner.startsWith("ru/ozero/singboxfmt/")) module = "singbox_fmt_debug";
        else if (owner.startsWith("ru/ozero/singboxsubscription/")) module = "singbox_subscription_debug";
        else return name;
        return name.replaceFirst("\\$" + module + "(?=\\$default$|$)",
                java.util.regex.Matcher.quoteReplacement("$Ozero_Desktop"));
    }

    static class Code extends ClassVisitor {
        final ClassWriter writer = new ClassWriter(0);
        final String owner;
        boolean extraProbe;
        boolean nonFinalInitializer;
        int initializerReturn = -1;
        int probeCount;

        Code(byte[] bytes) {
            super(Opcodes.ASM9);
            var reader = new ClassReader(bytes);
            owner = reader.getClassName();
            writer.visit(Opcodes.V17, 0, owner, null, reader.getSuperName(), reader.getInterfaces());
            reader.accept(this, ClassReader.SKIP_FRAMES);
            reader.accept(new ClassProbesAdapter(new ClassProbesVisitor() {
                @Override public MethodProbesVisitor visitMethod(int access, String name, String desc,
                                                                  String signature, String[] exceptions) {
                    return new MethodProbesVisitor() {
                        @Override public void visitInsnWithProbe(int opcode, int id) {
                            if (name.equals("<clinit>") && opcode == Opcodes.RETURN) initializerReturn = id;
                        }
                    };
                }

                @Override public void visitTotalProbeCount(int count) {
                    probeCount = count;
                }
            }, false), ClassReader.SKIP_FRAMES);
        }

        boolean matches(int length) {
            return length == probeCount && !nonFinalInitializer
                    && (!extraProbe || (probeCount > 0 && initializerReturn == probeCount - 1));
        }

        int sharedProbes() {
            return probeCount - (extraProbe ? 1 : 0);
        }

        @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
            if (extraProbe) nonFinalInitializer = true;
            return new MethodNode(Opcodes.ASM9, access, internalName(owner, name), desc, signature, exceptions) {
                @Override public void visitMethodInsn(int opcode, String owner, String method, String type, boolean itf) {
                    super.visitMethodInsn(opcode, owner, internalName(owner, method), type, itf);
                }

                @Override public void visitEnd() {
                    if (name.equals("<clinit>")) {
                        for (var instruction : instructions.toArray()) {
                            if (instruction instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTSTATIC
                                    && field.owner.equals(owner) && field.name.equals("$stable") && field.desc.equals("I")) {
                                var value = field.getPrevious();
                                if (value.getOpcode() >= Opcodes.ICONST_M1 && value.getOpcode() <= Opcodes.SIPUSH) {
                                    instructions.remove(value);
                                    instructions.remove(field);
                                }
                            }
                        }
                        if (instructions.size() == 1 && instructions.getFirst().getOpcode() == Opcodes.RETURN) {
                            extraProbe = true;
                            return;
                        }
                    }
                    maxStack = 0;
                    accept(writer);
                }
            };
        }
    }

    public static void main(String[] args) throws Exception {
        var loader = new ExecFileLoader();
        loader.load(Path.of(args[0]).toFile());
        var data = loader.getExecutionDataStore();
        for (String line : Files.readAllLines(Path.of(args[1]))) {
            var fields = line.split("\\t");
            if (fields.length != 3) throw new IllegalArgumentException("Invalid variant row");
            var first = Files.readAllBytes(Path.of(fields[1]));
            var second = Files.readAllBytes(Path.of(fields[2]));
            var a = data.get(CRC64.classId(first));
            var b = data.get(CRC64.classId(second));
            var x = new Code(first);
            var y = new Code(second);
            if (a == null || b == null || !fields[0].equals(x.owner) || !fields[0].equals(y.owner)
                    || !a.getName().equals(x.owner) || !b.getName().equals(y.owner)
                    || !Arrays.equals(x.writer.toByteArray(), y.writer.toByteArray())
                    || !x.matches(a.getProbes().length) || !y.matches(b.getProbes().length)
                    || x.sharedProbes() != y.sharedProbes()) {
                continue;
            }
            for (int i = 0; i < x.sharedProbes(); i++) {
                a.getProbes()[i] |= b.getProbes()[i];
            }
            System.out.println(fields[0]);
        }
        loader.save(Path.of(args[2]).toFile(), false);
    }
}
