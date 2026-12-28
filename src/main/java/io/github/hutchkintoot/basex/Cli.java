package io.github.hutchkintoot.basex;

import io.github.hutchkintoot.basex.core.Compat;
import io.github.hutchkintoot.basex.core.RunConfig;
import io.github.hutchkintoot.basex.core.Runner;
import io.github.hutchkintoot.basex.lsp.XQueryLanguageServer;

import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
            case "run" -> {
                if (Compat.status() == Compat.Status.TOO_OLD) System.err.println("basex-tools: warning: " + Compat.warning());
                yield run(args.subList(1, args.size()));
            }
            case "query" -> {
                if (Compat.status() == Compat.Status.TOO_OLD) System.err.println("basex-tools: warning: " + Compat.warning());
                yield QueryPrompt.main(args.subList(1, args.size()));
            }
            case "version", "--version" -> {
                System.out.println("basex-tools " + VERSION + " (BaseX " + Compat.basexVersion() + ", " + Compat.describe() + ", " + basexHome() + ")");
                yield 0;
            }
            default -> {
                System.err.println("""
                        usage: basex-tools lsp        (language server on stdio)
                               basex-tools run [FILE] [options]
                               basex-tools query FILE.xml   (prompt for queries on a document)
                               basex-tools version

                        BaseX: $BASEX_HOME, else the installation of the basex command on the PATH.""");
                yield cmd.equals("help") ? 0 : 2;
            }
        };
        if (rc >= 0) System.exit(rc);
    }

    static final String RUN_USAGE = """
            usage: basex-tools run [FILE] [options]
                   basex-tools run --query TEXT [options]

            Runs an XQuery file: on the BaseX server in .basex-tools/config.json if there is
            one, else in this process with your BaseX options and databases.

              -q, --query TEXT      run this query text instead of a file; it is taken to be
                                    selection.xq in the current folder (base URI, errors)
              -s, --scenario NAME   a scenario from .basex-tools/config.json (FILE may be left out)
              -b, --bind NAME=VALUE an external variable (repeatable; added to the scenario's)
              -c, --context FILE    the context document
              -o, --output FILE     write the result to FILE instead of stdout
              --local               run in this process even if a server is configured
              --config FILE         the configuration file (default: the nearest one above FILE)

            Errors are printed as FILE:LINE:COLUMN: error [CODE] message.
            Exit status: 0 done, 1 query error, 2 usage, configuration or connection error.""";

    /** The name a --query text goes by, in the current folder. */
    static final String SELECTION = "selection.xq";

    static int run(List<String> args) {
        Path file = null, context = null, output = null, configFile = null;
        String scenarioName = null, queryText = null;
        boolean local = false;
        Map<String, Object> bind = new LinkedHashMap<>();
        try {
            for (int i = 0; i < args.size(); i++) {
                String a = args.get(i);
                switch (a) {
                    case "-h", "--help" -> {
                        System.out.println(RUN_USAGE);
                        return 0;
                    }
                    case "-q", "--query" -> queryText = value(args, ++i, a);
                    case "-s", "--scenario" -> scenarioName = value(args, ++i, a);
                    case "-b", "--bind" -> {
                        var e = Runner.binding(value(args, ++i, a));
                        bind.put(e.getKey(), e.getValue());
                    }
                    case "-c", "--context" -> context = Path.of(value(args, ++i, a)).toAbsolutePath();
                    case "-o", "--output" -> output = Path.of(value(args, ++i, a)).toAbsolutePath();
                    case "--config" -> configFile = Path.of(value(args, ++i, a)).toAbsolutePath();
                    case "--local" -> local = true;
                    default -> {
                        if (a.startsWith("-") || file != null) throw new IllegalArgumentException("unexpected argument: " + a);
                        file = Path.of(a).toAbsolutePath().normalize();
                    }
                }
            }
            if (queryText != null) {
                if (file != null) throw new IllegalArgumentException("give a query FILE or --query, not both");
                file = Path.of(SELECTION).toAbsolutePath().normalize();
            }
            if (file == null && scenarioName == null) throw new IllegalArgumentException("give a query FILE or a --scenario");

            RunConfig config = configFile != null ? RunConfig.load(configFile)
                    : RunConfig.find(file != null ? file : Path.of("").toAbsolutePath());
            RunConfig.Scenario sc = null;
            if (config != null) sc = config.scenario(file, scenarioName);
            if (scenarioName != null && sc == null) {
                throw new IllegalArgumentException("no scenario '" + scenarioName + "'" + (config == null ? ": no " + RunConfig.DIR + "/" + RunConfig.FILE + " found" : " in " + config.file));
            }
            if (sc != null) {
                System.err.println("scenario " + sc.name() + " (" + config.file + ")");
                if (file == null) file = sc.query();
                Map<String, Object> merged = new LinkedHashMap<>(sc.bind());
                merged.putAll(bind);
                bind = merged;
                if (context == null) context = sc.context();
                if (output == null) output = sc.output();
            }
            if (queryText == null && !Files.isRegularFile(file)) throw new IllegalArgumentException("no such file: " + file);
            RunConfig.Server server = local || config == null ? null : config.server;

            org.basex.core.Context ctx = new org.basex.core.Context();
            OutputStream out = new BufferedOutputStream(System.out);
            try {
                new Runner(ctx, System.err).run(new Runner.Request(file, queryText, bind, context, output), server, out);
            } finally {
                out.flush();
                ctx.close();
            }
            if (output != null) System.err.println("wrote " + output);
            return 0;
        } catch (Runner.RunException e) {
            System.out.flush();
            System.err.println(e.getMessage());
            return 1;
        } catch (IllegalArgumentException | RunConfig.ConfigException e) {
            System.err.println("basex-tools run: " + e.getMessage());
            if (e instanceof IllegalArgumentException) System.err.println("(basex-tools run --help for usage)");
            return 2;
        } catch (java.io.IOException e) {
            System.err.println("basex-tools run: " + e.getMessage());
            return 2;
        }
    }

    private static String value(List<String> args, int i, String option) {
        if (i >= args.size()) throw new IllegalArgumentException(option + " needs a value");
        return args.get(i);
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
