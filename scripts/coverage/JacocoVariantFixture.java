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

    static void namedVariant(ExecFileLoader loader, Path root, String fixture, boolean desktop)
            throws Exception {
        String namespace = namespace(fixture);
        String module = switch (namespace) {
            case "singboxfmt" -> "singbox_fmt_debug";
            case "enginescore" -> "engines_core_debug";
            case "singboxsubscription/parser" -> "singbox_subscription_debug";
            default -> "singbox_config_debug";
        };
        String owner = "ru/ozero/" + namespace + "/" + fixture;
        String suffix = suffix(fixture, desktop, module);
        String targetSuffix = targetSuffix(fixture, desktop);
        String ending = fixture.endsWith("NoDefault") ? "" : "$default";
        String method = "entry" + suffix + ending;
        String target = (fixture.equals("DifferentCall") && desktop ? "other" : "call")
                + targetSuffix + ending;
        var writer = new ClassWriter(0);
        writer.visit(V17, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        var code = writer.visitMethod(ACC_STATIC, method, "()V", null, null);
        code.visitCode();
        String targetOwner = fixture.equals("WrongOwner") ? "unrelated/Target" : "ru/ozero/enginescore/Target";
        code.visitMethodInsn(INVOKESTATIC, targetOwner, target, "()V", false);
        code.visitInsn(RETURN);
        code.visitMaxs(0, 0);
        code.visitEnd();
        byte[] bytes = writer.toByteArray();
        Files.write(root.resolve(fixture + (desktop ? ".desktop" : ".android")), bytes);
        loader.getExecutionDataStore().put(new ExecutionData(CRC64.classId(bytes), owner, new boolean[]{true}));
    }

    private static String namespace(String fixture) {
        return switch (fixture) {
            case "NamedFmt" -> "singboxfmt";
            case "NamedCore" -> "enginescore";
            case "NamedSubscription" -> "singboxsubscription/parser";
            default -> "singboxconfig";
        };
    }

    private static String suffix(String fixture, boolean desktop, String module) {
        if (desktop) return "$Ozero_Desktop";
        if (fixture.startsWith("PlainName")) return "";
        return switch (fixture) {
            case "UnknownSuffix" -> "$other_debug";
            case "WrongModule" -> "$singbox_fmt_debug";
            default -> "$" + module;
        };
    }

    private static String targetSuffix(String fixture, boolean desktop) {
        if (desktop) return "$Ozero_Desktop";
        return fixture.startsWith("PlainCall") ? "" : "$engines_core_debug";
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
        for (String name : new String[]{"Named", "NamedFmt", "NamedCore", "NamedSubscription",
                "UnknownSuffix", "WrongModule", "PlainName", "PlainNameNoDefault",
                "PlainCall", "PlainCallNoDefault", "DifferentCall", "WrongOwner"}) {
            namedVariant(loader, root, name, false);
            namedVariant(loader, root, name, true);
        }
        loader.save(root.resolve("variants.exec").toFile(), false);
    }
}
