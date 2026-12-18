package io.github.hutchkintoot.basex;

import io.github.hutchkintoot.basex.lsp.XQueryLanguageServer;

import java.util.Arrays;
import java.util.List;

/** The commands, run once BaseX is on the class path (see {@link Main}). */
public final class Cli {
    /** From the jar manifest (set by Maven); "dev" when run from classes. */
    public static final String VERSION = java.util.Objects.requireNonNullElse(Cli.class.getPackage().getImplementationVersion(), "dev");

    private Cli() {
    }

    public static void main(String[] argv) throws Exception {
        List<String> args = Arrays.asList(argv);
        String cmd = args.isEmpty() ? "help" : args.get(0);
        int rc = switch (cmd) {
            case "lsp" -> {
                XQueryLanguageServer.launch(System.in, System.out);
                yield -1;
            }
            case "version", "--version" -> {
                System.out.println("basex-tools " + VERSION + " (BaseX " + org.basex.util.Prop.VERSION + ", " + basexHome() + ")");
                yield 0;
            }
            default -> {
                System.err.println("""
                        usage: basex-tools lsp        (language server on stdio)
                               basex-tools version

                        BaseX: $BASEX_HOME, else the installation of the basex command on the PATH.""");
                yield cmd.equals("help") ? 0 : 2;
            }
        };
        if (rc >= 0) System.exit(rc);
    }

    /** Where the BaseX classes in use come from. */
    static String basexHome() {
        try {
            return java.nio.file.Path.of(org.basex.util.Prop.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (Exception e) {
            return "?";
        }
    }
}
