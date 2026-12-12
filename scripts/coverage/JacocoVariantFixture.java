import java.nio.file.Files;
import java.nio.file.Path;
import org.jacoco.cli.internal.asm.ClassWriter;
import org.jacoco.cli.internal.asm.Opcodes;
import org.jacoco.cli.internal.core.data.ExecutionData;
import org.jacoco.cli.internal.core.internal.data.CRC64;
import org.jacoco.cli.internal.core.tools.ExecFileLoader;

class JacocoVariantFixture implements Opcodes {
    static void variant(ExecFileLoader loader, Path path, String name, boolean desktop, String... methods)
            throws Exception {
        var writer = new ClassWriter(0);
        writer.visit(V17, ACC_PUBLIC, name, null, "java/lang/Object", null);
        if (desktop) writer.visitField(ACC_STATIC, "$stable", "I", null, null).visitEnd();
        for (String method : methods) {
            var code = writer.visitMethod(ACC_STATIC, method, "()V", null, null);
            code.visitCode();
            if (method.equals("<clinit>")) {
                code.visitIntInsn(BIPUSH, 8);
                code.visitFieldInsn(PUTSTATIC, name, "$stable", "I");
            } else if (desktop && name.equals("Changed")) {
                code.visitInsn(NOP);
            }
            code.visitInsn(RETURN);
            code.visitMaxs(1, 0);
            code.visitEnd();
        }
        byte[] bytes = writer.toByteArray();
        Files.write(path, bytes);
        boolean[] probes = new boolean[methods.length];
        probes[desktop ? 1 : 0] = true;
        loader.getExecutionDataStore().put(new ExecutionData(CRC64.classId(bytes), name, probes));
    }

    public static void main(String[] args) throws Exception {
        var loader = new ExecFileLoader();
        Path root = Path.of(args[0]);
        for (String name : new String[]{"Equivalent", "Reordered", "Changed", "NonFinal"}) {
            variant(loader, root.resolve(name + ".android"), name, false, "left", "right");
            String[] methods = switch (name) {
                case "Reordered" -> new String[]{"right", "left", "<clinit>"};
                case "NonFinal" -> new String[]{"left", "<clinit>", "right"};
                default -> new String[]{"left", "right", "<clinit>"};
            };
            variant(loader, root.resolve(name + ".desktop"), name, true, methods);
        }
        loader.save(root.resolve("variants.exec").toFile(), false);
    }
}
